package com.annhonii.revault

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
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
import java.util.zip.Deflater
import kotlin.concurrent.thread

data class AppEntry(val pkg: String, val label: String)
data class LastBackup(val time: Long, val bytes: Long, val failed: Int)

class MainActivity : ComponentActivity() {
    var folder by mutableStateOf<Uri?>(null)
        private set
    var apps by mutableStateOf(emptyList<AppEntry>())
        private set
    var backups by mutableStateOf(emptyList<Backup>())
        private set
    var busy by mutableStateOf(false)
        private set
    var last by mutableStateOf<LastBackup?>(null)
        private set
    var storage by mutableStateOf(0L to 0L)
        private set
    val log = mutableStateListOf<String>()
    private var failures = 0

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
        last = prefs.getLong("last_time", 0L).takeIf { it > 0 }
            ?.let { LastBackup(it, prefs.getLong("last_bytes", 0L), prefs.getInt("last_failed", 0)) }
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
            val disk = StatFs(Environment.getDataDirectory().path)
            val space = (disk.totalBytes - disk.availableBytes) to disk.totalBytes
            runOnUiThread {
                storage = space
                apps = installed
                backups = found
            }
        }
    }

    private fun say(text: String) = runOnUiThread { log.add(text) }

    private fun work(isBackup: Boolean = true, job: (Backups) -> Unit) {
        val uri = folder ?: return
        if (busy) return
        busy = true
        failures = 0
        log.clear()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            val store = Backups(this, uri)
            try {
                job(store)
                say(if (failures == 0) "Done" else "Finished with $failures failed")
            } catch (e: Exception) {
                failures++
                say("Failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                runOnUiThread {
                    if (isBackup) record(LastBackup(System.currentTimeMillis(), store.written, failures))
                    busy = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                }
            }
        }
    }

    private fun record(result: LastBackup) {
        last = result
        prefs.edit().putLong("last_time", result.time).putLong("last_bytes", result.bytes)
            .putInt("last_failed", result.failed).apply()
    }

    fun delete(backup: Backup) = work(isBackup = false) { it.delete(backup) }

    /** Runs one item; a failure is logged and the rest continue. */
    private fun step(label: String, action: () -> String): Boolean {
        say("$label…")
        return runCatching(action).onSuccess(::say)
            .onFailure {
                failures++
                say("Failed $label: ${it.message}")
            }.isSuccess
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
        var line = ""
        // Photos and videos are already compressed; squeezing them again only costs time.
        val level = if (category == Category.MEDIA) Deflater.NO_COMPRESSION else Deflater.BEST_SPEED
        store.save(category.id, options, level) { line = PhoneData(this).write(category, it) }
        return line
    }

    /** Returns the packages that failed. */
    private fun backupEach(store: Backups, packages: List<String>, options: Options): List<String> =
        packages.filterIndexed { i, pkg ->
            !step("${i + 1}/${packages.size} $pkg") {
                store.save(pkg, options) { AppData(this).backup(pkg, it, options) }
                "Saved $pkg"
            }
        }

    fun restore(chosen: List<Backup>, passphrase: String) = work(isBackup = false) { store ->
        // Oldest first, so the newest version wins if two of one app are selected.
        for (item in chosen.sortedBy { it.time }) step(item.name) {
            store.open(item, passphrase).use { input ->
                val category = Category.values().find { it.id == item.name }
                if (category != null) {
                    PhoneData(this).read(category, input)
                } else {
                    AppData(this).restore(item.name, input)
                    "Restored ${item.name}"
                }
            }
        }
    }
}
