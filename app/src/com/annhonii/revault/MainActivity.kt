package com.annhonii.revault

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONArray
import kotlin.concurrent.thread

data class AppEntry(val pkg: String, val label: String)

class MainActivity : ComponentActivity() {
    var folder by mutableStateOf<Uri?>(null)
        private set
    var apps by mutableStateOf(emptyList<AppEntry>())
        private set
    var backups by mutableStateOf(emptyList<Backup>())
        private set
    var busy by mutableStateOf(false)
        private set
    val log = mutableStateListOf<String>()

    private val prefs by lazy { getSharedPreferences("revault", Context.MODE_PRIVATE) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        folder = prefs.getString("folder", null)?.let(Uri::parse)
        setContent {
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) chooseFolder(uri)
            }
            ReVaultTheme { HomeScreen(this) { picker.launch(null) } }
        }
        refresh()
    }

    private fun chooseFolder(uri: Uri) {
        contentResolver.takePersistableUriPermission(uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs.edit().putString("folder", uri.toString()).apply()
        folder = uri
        refresh()
    }

    fun refresh() {
        thread {
            val pm = packageManager
            val installed = pm.getInstalledApplications(0)
                .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != packageName }
                .map { AppEntry(it.packageName, pm.getApplicationLabel(it).toString()) }
                .sortedBy { it.label.lowercase() }
            val found = folder?.let { runCatching { Backups(this, it).list() }.getOrNull() } ?: emptyList()
            runOnUiThread {
                apps = installed
                backups = found
            }
        }
    }

    private fun say(text: String) = runOnUiThread { log.add(text) }

    private fun work(job: (Backups) -> Unit) {
        val uri = folder ?: return
        if (busy) return
        busy = true
        log.clear()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            try {
                job(Backups(this, uri))
                say("Done")
            } catch (e: Exception) {
                say("Failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                runOnUiThread {
                    busy = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                }
            }
        }
    }

    /** Runs one item; a failure is logged and the rest continue. */
    private fun step(label: String, action: () -> String): Boolean {
        say("$label…")
        return runCatching(action).onSuccess(::say)
            .onFailure { say("Failed $label: ${it.message}") }.isSuccess
    }

    fun backup(category: Category, options: Options) = work { store ->
        step(category.title) { backupCategory(store, category, options) }
    }

    fun backupApps(packages: List<String>, options: Options) = work { store ->
        backupEach(store, packages, options)
    }

    /** Every category, then every installed app. One failure does not stop the rest. */
    fun backupAll(options: Options) = work { store ->
        val failed = mutableListOf<String>()
        for (category in Category.values()) {
            if (!step(category.title) { backupCategory(store, category, options) }) failed.add(category.title)
        }
        failed += backupEach(store, apps.map { it.pkg }, options)
        say(if (failed.isEmpty()) "Everything backed up"
            else "${failed.size} failed: ${failed.joinToString()}")
    }

    private fun backupCategory(store: Backups, category: Category, options: Options): String {
        val items = PhoneData(this).export(category)
        store.save(category.id, options) { it.write(items.toString().toByteArray()) }
        return "Saved ${items.length()} from ${category.title}"
    }

    /** Returns the packages that failed. */
    private fun backupEach(store: Backups, packages: List<String>, options: Options): List<String> =
        packages.filterIndexed { i, pkg ->
            !step("${i + 1}/${packages.size} $pkg") {
                store.save(pkg, options) { AppData(this).backup(pkg, it, options) }
                "Saved $pkg"
            }
        }

    fun restore(chosen: List<Backup>, passphrase: String) = work { store ->
        // Oldest first, so the newest version wins if two of one app are selected.
        for (item in chosen.sortedBy { it.time }) step(item.name) {
            store.open(item, passphrase).use { input ->
                val category = Category.values().find { it.id == item.name }
                if (category != null) {
                    val items = JSONArray(input.readBytes().decodeToString())
                    "Restored ${PhoneData(this).restore(category, items)} to ${category.title}"
                } else {
                    AppData(this).restore(item.name, input)
                    "Restored ${item.name}"
                }
            }
        }
    }
}
