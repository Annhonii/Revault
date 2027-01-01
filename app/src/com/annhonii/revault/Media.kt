package com.annhonii.revault

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.Files.FileColumns
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Photos, videos and audio as a stream of `true, path, name, mime, size, bytes` ending in `false`. */
class Media(context: Context) {
    private val resolver = context.contentResolver
    private val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    /** Returns saved and unreadable counts. */
    fun write(out: OutputStream): Pair<Int, Int> {
        val data = DataOutputStream(out)
        var count = 0
        var unreadable = 0
        val columns = arrayOf(FileColumns._ID, FileColumns.RELATIVE_PATH, FileColumns.DISPLAY_NAME,
            FileColumns.MIME_TYPE, FileColumns.SIZE, FileColumns.MEDIA_TYPE)
        val where = "${FileColumns.MEDIA_TYPE} IN (${FileColumns.MEDIA_TYPE_IMAGE}," +
            "${FileColumns.MEDIA_TYPE_VIDEO},${FileColumns.MEDIA_TYPE_AUDIO})"
        val cursor = resolver.query(files, columns, where, null, null) ?: error("Cannot read media")
        cursor.use { c ->
            while (c.moveToNext()) {
                val path = c.getString(1) ?: continue
                val name = c.getString(2) ?: continue
                val mime = c.getString(3) ?: continue
                val size = c.getLong(4)
                val base = when (c.getInt(5)) {
                    FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    else -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                }
                // "Original" keeps the location stored inside photos.
                val uri = MediaStore.setRequireOriginal(ContentUris.withAppendedId(base, c.getLong(0)))
                val input = runCatching { resolver.openInputStream(uri) }.getOrNull()
                if (input == null) {
                    unreadable++
                    continue
                }
                input.use {
                    data.writeBoolean(true)
                    data.writeUTF(path)
                    data.writeUTF(name)
                    data.writeUTF(mime)
                    data.writeLong(size)
                    check(copy(it, data, size) == size) { "$name changed during backup" }
                }
                count++
            }
        }
        data.writeBoolean(false)
        data.flush()
        return count to unreadable
    }

    /** Returns added and failed counts. Files already on the phone are skipped. */
    fun read(input: InputStream): Pair<Int, Int> {
        val data = DataInputStream(input)
        var added = 0
        var failed = 0
        while (data.readBoolean()) {
            val path = data.readUTF()
            val name = data.readUTF()
            val mime = data.readUTF()
            val size = data.readLong()
            var left = size
            var target: Uri? = null
            try {
                if (!exists(path, name, size)) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(collection(path, mime), values) ?: error("Cannot create $name")
                    target = uri
                    resolver.openOutputStream(uri)!!.use { out ->
                        left -= copy(data, out, size)
                    }
                    check(left == 0L) { "Backup ended early" }
                    resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null, null)
                    added++
                }
            } catch (e: Exception) {
                target?.let { resolver.delete(it, null, null) }
                failed++
            }
            skip(data, left)
        }
        return added to failed
    }

    private fun collection(path: String, mime: String): Uri = when {
        path.startsWith("Download") -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    }

    private fun exists(path: String, name: String, size: Long): Boolean {
        val where = "${FileColumns.RELATIVE_PATH}=? AND ${FileColumns.DISPLAY_NAME}=? AND ${FileColumns.SIZE}=?"
        return resolver.query(files, arrayOf(FileColumns._ID), where, arrayOf(path, name, size.toString()), null)
            ?.use { it.count > 0 } == true
    }

    private fun copy(from: InputStream, to: OutputStream, size: Long): Long {
        val buf = ByteArray(65536)
        var done = 0L
        while (done < size) {
            val n = from.read(buf, 0, minOf(size - done, buf.size.toLong()).toInt())
            if (n < 0) break
            to.write(buf, 0, n)
            done += n
        }
        return done
    }

    private fun skip(from: InputStream, count: Long) {
        val buf = ByteArray(65536)
        var left = count
        while (left > 0) {
            val n = from.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            check(n >= 0) { "Backup ended early" }
            left -= n
        }
    }
}
