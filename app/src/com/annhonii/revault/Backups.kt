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

/** Each one has its own screen and its own backup files, named after `id`. */
enum class Category(val id: String, val title: String, val icon: Int) {
    WIFI("wifi", "Wi-Fi passwords", R.drawable.ic_wifi),
    MESSAGES("messages", "Messages (SMS)", R.drawable.ic_message),
    CALLS("calls", "Call logs", R.drawable.ic_call),
    CONTACTS("contacts", "Contacts", R.drawable.ic_contact),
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
data class Backup(val name: String, val time: String, val uri: Uri)

class Backups(private val context: Context, private val tree: Uri) {
    private val resolver = context.contentResolver

    private fun children(): Map<String, Uri> {
        val query = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = HashMap<String, Uri>()
        resolver.query(query, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID),
            null, null, null)?.use {
            while (it.moveToNext()) {
                out[it.getString(0)] = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(1))
            }
        }
        return out
    }

    /** Newest first. */
    fun list(): List<Backup> = children().mapNotNull { (file, uri) ->
        val match = Regex("""(.+)@(\d{8}-\d{6})\.rv""").matchEntire(file) ?: return@mapNotNull null
        Backup(match.groupValues[1], match.groupValues[2], uri)
    }.sortedWith(compareBy<Backup> { it.name }.thenByDescending { it.time })

    /** Writes to a .part file first; old versions are pruned only after success. */
    fun save(name: String, options: Options, write: (OutputStream) -> Unit) {
        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = "$name@$time.rv"
        val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val part = DocumentsContract.createDocument(resolver, dir, "application/octet-stream", "$file.part")
            ?: error("Cannot create $file")
        try {
            Crypto.encrypt(resolver.openOutputStream(part)!!, options.passphrase.toCharArray()).use(write)
            DocumentsContract.renameDocument(resolver, part, file) ?: error("Cannot rename $file")
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, part) }
            throw e
        }
        if (options.keep > 0) {
            list().filter { it.name == name }.drop(options.keep)
                .forEach { DocumentsContract.deleteDocument(resolver, it.uri) }
        }
    }

    fun open(backup: Backup, passphrase: String): InputStream =
        Crypto.decrypt(resolver.openInputStream(backup.uri)!!.buffered(), passphrase.toCharArray())
}
