package com.annhonii.revault

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

    fun backup(pkg: String, out: OutputStream) {
        val info = context.packageManager.getApplicationInfo(pkg, 0)
        val apks = listOf(info.sourceDir) + (info.splitSourceDirs?.toList() ?: emptyList())
        stop(pkg)
        val data = DataOutputStream(out)
        data.writeInt(apks.size)
        for (path in apks) {
            val file = File(path)
            data.writeUTF(file.name)
            data.writeLong(file.length())
            file.inputStream().use { it.copyTo(data) }
        }
        request("BACKUP", pkg) { socket ->
            copyWithoutTrailer(socket.inputStream, data)
        }
        data.flush()
    }

    fun restore(pkg: String, src: InputStream) {
        val data = DataInputStream(src)
        install(pkg, data)
        stop(pkg)
        request("RESTORE", pkg) { socket ->
            data.copyTo(socket.outputStream)
            socket.outputStream.flush()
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

    private fun request(command: String, pkg: String, body: (LocalSocket) -> Unit) {
        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress("revaultd", LocalSocketAddress.Namespace.ABSTRACT))
            socket.outputStream.write("$command $pkg\n".toByteArray())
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

    private fun install(pkg: String, data: DataInputStream) {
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
                repeat(data.readInt()) {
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
