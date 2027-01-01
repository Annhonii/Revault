package com.annhonii.revault

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.Deflater

/** Each one has its own screen and its own backup files, named after `id`. */
enum class Category(val id: String, val title: String, val subtitle: String, val icon: Int) {
    WIFI("wifi", "Wi-Fi", "Saved networks & passwords", R.drawable.ic_wifi),
    MESSAGES("messages", "Messages", "SMS", R.drawable.ic_message),
    CALLS("calls", "Call Logs", "Incoming, outgoing & missed", R.drawable.ic_call),
    CONTACTS("contacts", "Contacts", "Your contacts", R.drawable.ic_contact),
    SETTINGS("settings", "Settings", "System settings & preferences", R.drawable.ic_settings),
    QS_TILES("qstiles", "Quick Settings", "Tile layout", R.drawable.ic_tiles),
    MEDIA("media", "Media", "Photos, videos & audio", R.drawable.ic_media),
}

data class Options(
    val apk: Boolean = true,
    val data: Boolean = true,
    val protectedData: Boolean = true,
    val external: Boolean = true,
    val skipCache: Boolean = true,
    val passphrase: String = "",
    val keep: Int = 0,
) {
    /** Matches the flag bits understood by revaultd. */
    val flags get() = (if (data) 1 else 0) or (if (protectedData) 2 else 0) or
        (if (external) 4 else 0) or (if (skipCache) 8 else 0)
}

/** One file: `<name>@<yyyyMMdd-HHmmss>.rv`, where name is a category id or a package. */
data class Backup(val name: String, val time: String, val uri: Uri, val size: Long)

class Backups(private val context: Context, private val tree: Uri) {
    private val resolver = context.contentResolver

    /** Bytes written by this instance. */
    var written = 0L
        private set

    private class Child(val uri: Uri, val size: Long)

    private fun children(): Map<String, Child> {
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = HashMap<String, Child>()
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_SIZE)
        resolver.query(query, columns, null, null, null)?.use {
            while (it.moveToNext()) {
                out[it.getString(0)] =
                    Child(DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(1)), it.getLong(2))
            }
        }
        return out
    }

    /** Sorted by name, newest first. */
    fun list(): List<Backup> = children().mapNotNull { (file, child) ->
        val match = Regex("""(.+)@(\d{8}-\d{6})\.rv""").matchEntire(file) ?: return@mapNotNull null
        Backup(match.groupValues[1], match.groupValues[2], child.uri, child.size)
    }.sortedWith(compareBy<Backup> { it.name }.thenByDescending { it.time })

    fun delete(backup: Backup) {
        DocumentsContract.deleteDocument(resolver, backup.uri)
    }

    /** Writes to a .part file first; old versions are pruned only after success. */
    fun save(name: String, options: Options, level: Int = Deflater.BEST_SPEED, write: (OutputStream) -> Unit) {
        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = "$name@$time.rv"
        val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val part = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", "$file.part")
            ?: error("Cannot create $file")
        try {
            Crypto.pack(resolver.openOutputStream(part)!!, options.passphrase.toCharArray(), level).use(write)
            DocumentsContract.renameDocument(resolver, part, file) ?: error("Cannot rename $file")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, part) }
            throw e
        }
        written += children()[file]?.size ?: 0L
        if (options.keep > 0) {
            list().filter { it.name == name }.drop(options.keep)
                .forEach { DocumentsContract.deleteDocument(resolver, it.uri) }
        }
    }

    fun open(backup: Backup, passphrase: String): InputStream =
        Crypto.unpack(resolver.openInputStream(backup.uri)!!.buffered(), passphrase.toCharArray())
}
