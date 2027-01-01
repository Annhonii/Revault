package com.annhonii.revault

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Process
import android.content.pm.PackageInstaller
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One app = its APKs followed by the daemon's data stream. */
class AppData(private val context: Context) {

    fun backup(pkg: String, out: OutputStream, options: Options) {
        val info = context.packageManager.getApplicationInfo(pkg, 0)
        val apks = if (!options.apk) emptyList()
            else listOf(info.sourceDir) + (info.splitSourceDirs?.toList() ?: emptyList())
        stop(pkg)
        val data = DataOutputStream(out)
        val granted = grantedPermissions(pkg)
        data.writeInt(granted.size)
        granted.forEach(data::writeUTF)
        data.writeInt(apks.size)
        for (path in apks) {
            val file = File(path)
            data.writeUTF(file.name)
            data.writeLong(file.length())
            file.inputStream().use { it.copyTo(data) }
        }
        request("BACKUP $pkg ${options.flags}") { socket ->
            copyWithoutTrailer(socket.inputStream, data)
        }
        data.flush()
    }

    fun restore(pkg: String, src: InputStream) {
        val data = DataInputStream(src)
        val granted = List(data.readInt()) { data.readUTF() }
        val apkCount = data.readInt()
        if (apkCount > 0) install(pkg, data, apkCount)
        // Fails here with a clear error if the APK was left out and the app is not installed.
        context.packageManager.getApplicationInfo(pkg, 0)
        stop(pkg)
        request("RESTORE $pkg") { socket ->
            data.copyTo(socket.outputStream)
            socket.outputStream.flush()
            val reply = readLine(socket.inputStream)
            check(reply == "OK") { reply }
        }
        // Permissions the target ROM no longer has are skipped.
        for (permission in granted) {
            runCatching {
                context.packageManager.grantRuntimePermission(pkg, permission, Process.myUserHandle())
            }
        }
    }

    private fun grantedPermissions(pkg: String): List<String> {
        val pm = context.packageManager
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val names = info.requestedPermissions ?: return emptyList()
        val flags = info.requestedPermissionsFlags ?: return emptyList()
        return names.filterIndexed { i, name ->
            flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 &&
                runCatching { pm.getPermissionInfo(name, 0).protection == PermissionInfo.PROTECTION_DANGEROUS }
                    .getOrDefault(false)
        }
    }

    fun readTileSizes(): String {
        val out = java.io.ByteArrayOutputStream()
        request("QSGET -") { copyWithoutTrailer(it.inputStream, out) }
        return out.toString("UTF-8")
    }

    fun writeTileSizes(xml: String) {
        request("QSSET -") { socket ->
            socket.outputStream.write(xml.toByteArray())
            socket.outputStream.flush()
            socket.shutdownOutput()
            val reply = readLine(socket.inputStream)
            check(reply == "OK") { reply }
        }
    }

    /** The daemon ends a complete archive with "OK\n"; keep that out of the file. */
    private fun copyWithoutTrailer(input: InputStream, out: OutputStream) {
        val buf = ByteArray(65536 + 3)
        var held = 0
        while (true) {
            val n = input.read(buf, held, buf.size - held)
            if (n < 0) break
            val total = held + n
            held = minOf(total, 3)
            out.write(buf, 0, total - held)
            System.arraycopy(buf, total - held, buf, 0, held)
        }
        check(held == 3 && String(buf, 0, 3) == "OK\n") { "App data backup was cut short" }
    }

    private fun stop(pkg: String) {
        context.getSystemService(ActivityManager::class.java)!!.forceStopPackage(pkg)
    }

    private fun request(command: String, body: (LocalSocket) -> Unit) {
        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress("revaultd", LocalSocketAddress.Namespace.ABSTRACT))
            socket.outputStream.write("$command\n".toByteArray())
            socket.outputStream.flush()
            val reply = readLine(socket.inputStream)
            check(reply == "OK") { "revaultd: $reply" }
            body(socket)
        }
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
    }

    private fun install(pkg: String, data: DataInputStream, apkCount: Int) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(pkg)
        val id = installer.createSession(params)
        val action = "com.annhonii.revault.INSTALLED.$id"
        val results = LinkedBlockingQueue<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { results.add(i) }
        }
        context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            installer.openSession(id).use { session ->
                repeat(apkCount) {
                    val name = data.readUTF()
                    var left = data.readLong()
                    session.openWrite(name, 0, left).use { out ->
                        val buf = ByteArray(65536)
                        while (left > 0) {
                            val n = data.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                            check(n > 0) { "Backup ended early" }
                            out.write(buf, 0, n)
                            left -= n
                        }
                        session.fsync(out)
                    }
                }
                val intent = Intent(action).setPackage(context.packageName)
                val pending = PendingIntent.getBroadcast(context, id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                session.commit(pending.intentSender)
            }
            val result = results.poll(5, TimeUnit.MINUTES) ?: error("Install timed out")
            val status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            check(status == PackageInstaller.STATUS_SUCCESS) {
                "Install failed: ${result.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }
}
