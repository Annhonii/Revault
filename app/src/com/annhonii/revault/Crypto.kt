package com.annhonii.revault

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Optional AES-256-GCM in 64 KiB frames (empty passphrase = not encrypted), so large backups never sit fully in memory. */
object Crypto {
    private const val CHUNK = 64 * 1024
    private val MAGIC = "RVLT1".toByteArray()
    private val PLAIN = "RVLT0".toByteArray()
    private val SHARED = "RVLT2".toByteArray()

    // The slow password stretch runs once per session; each file gets its own key from it.
    private val sessionSalt = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private var cachedId = ByteArray(0)
    private var cachedMaster: SecretKeySpec? = null

    @Synchronized
    private fun master(pass: CharArray, salt: ByteArray): SecretKeySpec {
        val id = MessageDigest.getInstance("SHA-256").run {
            update(salt)
            digest(String(pass).toByteArray())
        }
        cachedMaster?.let { if (id.contentEquals(cachedId)) return it }
        return key(pass, salt).also {
            cachedMaster = it
            cachedId = id
        }
    }

    private fun fileKey(master: SecretKeySpec, salt: ByteArray) = SecretKeySpec(
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(master.encoded, "HmacSHA256"))
            doFinal(salt)
        }, "AES")

    /** Gzip first, then encrypt: encrypted bytes no longer compress. */
    fun pack(out: OutputStream, pass: CharArray, level: Int = Deflater.BEST_SPEED): OutputStream =
        object : GZIPOutputStream(encrypt(out, pass), CHUNK) {
            init { def.setLevel(level) }
        }

    /** Also reads backups made before compression was added. */
    fun unpack(src: InputStream, pass: CharArray): InputStream {
        val plain = BufferedInputStream(decrypt(src, pass), CHUNK)
        plain.mark(2)
        val gzip = plain.read() == 0x1f && plain.read() == 0x8b
        plain.reset()
        return if (gzip) GZIPInputStream(plain, CHUNK) else plain
    }

    private fun key(pass: CharArray, salt: ByteArray) = SecretKeySpec(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pass, salt, 310_000, 256)).encoded, "AES")

    private fun cipher(mode: Int, key: SecretKeySpec, n: Long, last: Boolean): Cipher {
        val iv = java.nio.ByteBuffer.allocate(12).putLong(n).putInt(if (last) 1 else 0).array()
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, key, GCMParameterSpec(128, iv)) }
    }

    fun encrypt(out: OutputStream, pass: CharArray): OutputStream {
        if (pass.isEmpty()) return out.also { it.write(PLAIN) }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val data = DataOutputStream(out)
        data.write(SHARED)
        data.write(sessionSalt)
        data.write(salt)
        val key = fileKey(master(pass, sessionSalt), salt)
        return object : OutputStream() {
            private val buf = ByteArray(CHUNK)
            private var len = 0
            private var n = 0L
            private var closed = false

            private fun frame(last: Boolean) {
                val enc = cipher(Cipher.ENCRYPT_MODE, key, n++, last).doFinal(buf, 0, len)
                data.writeBoolean(last)
                data.writeInt(enc.size)
                data.write(enc)
                len = 0
            }

            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, count: Int) {
                var done = 0
                while (done < count) {
                    if (len == CHUNK) frame(false)
                    val k = minOf(count - done, CHUNK - len)
                    System.arraycopy(b, off + done, buf, len, k)
                    len += k
                    done += k
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                frame(true)
                data.close()
            }
        }
    }

    /** Throws on a wrong password, tampering or a truncated file. */
    fun decrypt(src: InputStream, pass: CharArray): InputStream {
        val data = DataInputStream(src)
        val magic = ByteArray(MAGIC.size).also { data.readFully(it) }
        if (magic.contentEquals(PLAIN)) return data
        val shared = magic.contentEquals(SHARED)
        require(shared || magic.contentEquals(MAGIC)) { "Not a ReVault backup" }
        require(pass.isNotEmpty()) { "This backup needs its passphrase" }
        val salt = ByteArray(16).also { data.readFully(it) }
        // RVLT2 has a second salt for the per-file key; RVLT1 used the stretched key directly.
        val key = if (shared) {
            val fileSalt = ByteArray(16).also { data.readFully(it) }
            fileKey(master(pass, salt), fileSalt)
        } else key(pass, salt)
        return object : InputStream() {
            private var buf = ByteArray(0)
            private var pos = 0
            private var n = 0L
            private var last = false

            private fun fill(): Boolean {
                while (pos == buf.size) {
                    if (last) return false
                    last = data.readBoolean()
                    val size = data.readInt()
                    require(size in 16..CHUNK + 16) { "Corrupt backup" }
                    val enc = ByteArray(size).also { data.readFully(it) }
                    buf = cipher(Cipher.DECRYPT_MODE, key, n++, last).doFinal(enc)
                    pos = 0
                }
                return true
            }

            override fun read(): Int = if (fill()) buf[pos++].toInt() and 0xff else -1

            override fun read(b: ByteArray, off: Int, count: Int): Int {
                if (count == 0) return 0
                if (!fill()) return -1
                val k = minOf(count, buf.size - pos)
                System.arraycopy(buf, pos, b, off, k)
                pos += k
                return k
            }

            override fun close() = data.close()
        }
    }
}
