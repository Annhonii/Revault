package com.annhonii.revault

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var password: EditText
    private lateinit var log: TextView
    private val buttons = mutableListOf<Button>()
    private var pending: ((Uri) -> Unit)? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            fitsSystemWindows = true
        }
        password = EditText(this).apply {
            hint = "Backup password (8+ characters)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(password)
        button(box, "Backup phone data") { folder -> backupPhone(folder) }
        button(box, "Restore phone data") { folder -> restorePhone(folder) }
        button(box, "Backup apps") { folder -> pickInstalled(folder) }
        button(box, "Restore apps") { folder -> pickBackedUp(folder) }
        log = TextView(this)
        box.addView(log)
        setContentView(ScrollView(this).apply { addView(box) })
    }

    private fun button(box: LinearLayout, label: String, action: (Uri) -> Unit) {
        val b = Button(this)
        b.text = label
        b.setOnClickListener {
            if (password.text.length < 8) return@setOnClickListener say("Password is too short")
            pending = action
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 1)
        }
        buttons.add(b)
        box.addView(b)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (result == RESULT_OK) pending?.invoke(uri)
    }

    private fun say(text: String) = runOnUiThread { log.append(text + "\n") }

    private fun work(job: () -> Unit) {
        buttons.forEach { it.isEnabled = false }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            try {
                job()
            } catch (e: Exception) {
                say("Failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                runOnUiThread {
                    buttons.forEach { it.isEnabled = true }
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    private fun pass() = password.text.toString().toCharArray()

    private fun files(tree: Uri): Map<String, Uri> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = sortedMapOf<String, Uri>()
        contentResolver.query(children, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID),
            null, null, null)?.use {
            while (it.moveToNext()) {
                out[it.getString(0)] = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(1))
            }
        }
        return out
    }

    /** Writes to a .part file first so a failed run never overwrites a good backup. */
    private fun save(tree: Uri, name: String, write: (java.io.OutputStream) -> Unit) {
        val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        files(tree)["$name.part"]?.let { DocumentsContract.deleteDocument(contentResolver, it) }
        val part = DocumentsContract.createDocument(contentResolver, dir, "application/octet-stream", "$name.part")
            ?: error("Cannot create $name")
        try {
            Crypto.encrypt(contentResolver.openOutputStream(part)!!, pass()).use(write)
        } catch (e: Exception) {
            DocumentsContract.deleteDocument(contentResolver, part)
            throw e
        }
        files(tree)[name]?.let { DocumentsContract.deleteDocument(contentResolver, it) }
        DocumentsContract.renameDocument(contentResolver, part, name)
    }

    private fun open(uri: Uri) = Crypto.decrypt(contentResolver.openInputStream(uri)!!.buffered(), pass())

    private fun backupPhone(tree: Uri) = work {
        val json = PhoneData(this).export()
        save(tree, "phone.rv") { it.write(json.toString().toByteArray()) }
        say("Saved: " + listOf("wifi", "sms", "calls", "contacts")
            .joinToString { "${json.getJSONArray(it).length()} $it" })
    }

    private fun restorePhone(tree: Uri) = work {
        val file = files(tree)["phone.rv"] ?: error("phone.rv not found in this folder")
        val json = JSONObject(open(file).use { it.readBytes().decodeToString() })
        say(PhoneData(this).restore(json))
    }

    private fun choose(title: String, names: List<String>, done: (List<String>) -> Unit) {
        if (names.isEmpty()) return say("Nothing to show")
        val checked = BooleanArray(names.size)
        AlertDialog.Builder(this).setTitle(title)
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Start") { _, _ -> done(names.filterIndexed { i, _ -> checked[i] }) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickInstalled(tree: Uri) {
        val names = packageManager.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != packageName }
            .map { it.packageName }.sorted()
        choose("Backup apps", names) { picked ->
            work {
                for (pkg in picked) {
                    runCatching { save(tree, "app-$pkg.rv") { AppData(this).backup(pkg, it) } }
                        .onSuccess { say("Saved $pkg") }
                        .onFailure { say("Failed $pkg: ${it.message}") }
                }
                say("Done")
            }
        }
    }

    private fun pickBackedUp(tree: Uri) {
        val found = files(tree).filterKeys { it.startsWith("app-") && it.endsWith(".rv") }
            .mapKeys { it.key.removePrefix("app-").removeSuffix(".rv") }
        choose("Restore apps", found.keys.toList()) { picked ->
            work {
                for (pkg in picked) {
                    runCatching { open(found.getValue(pkg)).use { AppData(this).restore(pkg, it) } }
                        .onSuccess { say("Restored $pkg") }
                        .onFailure { say("Failed $pkg: ${it.message}") }
                }
                say("Done")
            }
        }
    }
}
