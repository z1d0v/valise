package dev.valise.android.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-Keystore-backed streaming AES-256-GCM at-rest encryption for Android's internal cache.
 *
 * File format ("VLS1"):
 *   - 4-byte magic: "VLS1"
 *   - Repeated encrypted 64 KiB frames:
 *       u32_be(ciphertext_with_tag_len) || 12-byte random IV || AES-256-GCM ciphertext+tag
 *   - Sentinel u32_be(0) at EOF.
 *
 * Plaintext files never touch Android disk (photos decode straight into RAM).
 * Legacy unencrypted files are still read seamlessly so upgrades never break existing caches.
 */
class EncryptedFileStore private constructor(
    private val secretKey: SecretKey,
    val hardwareBacked: Boolean
) {
    companion object {
        private val MAGIC = byteArrayOf('V'.code.toByte(), 'L'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte())
        private val MAGIC_BYTES = byteArrayOf('V'.code.toByte(), 'L'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte())
        private const val KEY_ALIAS = "valise_cache_aes256"
        private const val PLAIN_BLOCK_SIZE = 64 * 1024

        fun loadOrCreateHardwareBacked(fallbackDir: File): EncryptedFileStore {
            return runCatching {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val key = if (ks.containsAlias(KEY_ALIAS)) {
                    (ks.getEntry(KEY_ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
                } else {
                    val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                    val spec = KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                    kg.init(spec)
                    kg.generateKey()
                }
                EncryptedFileStore(key, hardwareBacked = true)
            }.getOrElse {
                loadOrCreateFileBacked(fallbackDir)
            }
        }

        fun loadOrCreateFileBacked(dir: File): EncryptedFileStore {
            dir.mkdirs()
            val kf = File(dir, "cache_master.key")
            val raw = if (kf.exists() && kf.length() == 32L) {
                kf.readBytes()
            } else {
                ByteArray(32).also { SecureRandom().nextBytes(it); kf.writeBytes(it) }
            }
            return EncryptedFileStore(SecretKeySpec(raw, "AES"), hardwareBacked = false)
        }
    }

    fun isEncryptedFile(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return file.inputStream().use { input ->
            val hdr = ByteArray(4)
            input.read(hdr) == 4 && hdr.contentEquals(MAGIC)
        }
    }

    /**
     * Streaming writer that encrypts chunks on the fly directly to disk.
     */
    fun openEncryptingOutputStream(dst: File): OutputStream {
        dst.parentFile?.mkdirs()
        val rawOut = DataOutputStream(dst.outputStream().buffered())
        rawOut.write(MAGIC)
        val buffer = ByteArray(PLAIN_BLOCK_SIZE)
        var filled = 0
        val rng = SecureRandom()

        fun flushBlock() {
            if (filled == 0) return
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            if (hardwareBacked) {
                // AndroidKeyStore requires keystore-generated IVs for GCM encryption
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            } else {
                val iv = ByteArray(12).also { rng.nextBytes(it) }
                cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            }
            val iv = cipher.iv
            val ct = cipher.doFinal(buffer, 0, filled)
            rawOut.writeInt(ct.size)
            rawOut.write(iv)
            rawOut.write(ct)
            filled = 0
        }

        return object : OutputStream() {
            override fun write(b: Int) {
                buffer[filled++] = b.toByte()
                if (filled == PLAIN_BLOCK_SIZE) flushBlock()
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                var pos = off
                var rem = len
                while (rem > 0) {
                    val space = PLAIN_BLOCK_SIZE - filled
                    val take = minOf(space, rem)
                    System.arraycopy(b, pos, buffer, filled, take)
                    filled += take
                    pos += take
                    rem -= take
                    if (filled == PLAIN_BLOCK_SIZE) flushBlock()
                }
            }

            override fun close() {
                flushBlock()
                rawOut.writeInt(0) // EOF sentinel
                rawOut.flush()
                rawOut.close()
            }
        }
    }

    fun writeEncryptedFromStream(input: InputStream, dst: File) {
        openEncryptingOutputStream(dst).use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        }
    }

    fun copyDecryptedTo(file: File, out: OutputStream) {
        if (!isEncryptedFile(file)) {
            file.inputStream().use { it.copyTo(out) }
            return
        }
        DataInputStream(file.inputStream().buffered()).use { input ->
            val magic = ByteArray(4)
            input.readFully(magic)
            while (true) {
                val ctLen = input.readInt()
                if (ctLen == 0) break
                require(ctLen in 16..(PLAIN_BLOCK_SIZE + 64)) { "Corrupt encrypted block length: $ctLen" }
                val iv = ByteArray(12)
                input.readFully(iv)
                val ct = ByteArray(ctLen)
                input.readFully(ct)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
                val plain = cipher.doFinal(ct)
                out.write(plain)
            }
        }
    }

    fun openDecryptedStream(file: File): InputStream {
        if (!isEncryptedFile(file)) return file.inputStream().buffered()
        val pipeIn = PipedInputStream(128 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        Thread {
            try {
                pipeOut.use { out -> copyDecryptedTo(file, out) }
            } catch (_: Exception) {
                runCatching { pipeOut.close() }
            }
        }.start()
        return pipeIn
    }

    /**
     * Decrypts a file purely into RAM (used by the in-app photo viewer so plaintext never touches disk).
     */
    fun readDecryptedBytes(file: File): ByteArray {
        val baos = ByteArrayOutputStream()
        copyDecryptedTo(file, baos)
        return baos.toByteArray()
    }

    fun readDecryptedSlice(file: File, offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        openDecryptedStream(file).use { input ->
            var skipped = 0L
            while (skipped < offset) {
                val n = input.skip(offset - skipped)
                if (n <= 0L) {
                    if (input.read() < 0) throw IllegalStateException("Unexpected EOF skipping encrypted file")
                    skipped++
                } else {
                    skipped += n
                }
            }
            var readTotal = 0
            while (readTotal < len) {
                val n = input.read(out, readTotal, len - readTotal)
                if (n <= 0) throw IllegalStateException("Unexpected EOF reading encrypted slice")
                readTotal += n
            }
        }
        return out
    }

    /**
     * Encrypts a small metadata/catalog payload ("VLS2" || 12B IV || AES-256-GCM ciphertext+tag).
     */
    fun encryptBytes(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (hardwareBacked) {
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        } else {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        }
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        val out = ByteArray(4 + iv.size + ct.size)
        System.arraycopy(MAGIC_BYTES, 0, out, 0, 4)
        System.arraycopy(iv, 0, out, 4, iv.size)
        System.arraycopy(ct, 0, out, 4 + iv.size, ct.size)
        return out
    }

    /**
     * Decrypts a "VLS2" encrypted metadata payload (falls back to raw bytes if legacy unencrypted).
     */
    fun decryptBytes(blob: ByteArray): ByteArray {
        if (blob.size < 4 + 12 + 16 ||
            blob[0] != MAGIC_BYTES[0] ||
            blob[1] != MAGIC_BYTES[1] ||
            blob[2] != MAGIC_BYTES[2] ||
            blob[3] != MAGIC_BYTES[3]
        ) {
            return blob
        }
        val iv = blob.copyOfRange(4, 16)
        val ct = blob.copyOfRange(16, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    fun encryptString(text: String): ByteArray = encryptBytes(text.toByteArray(Charsets.UTF_8))

    fun decryptString(blob: ByteArray): String = String(decryptBytes(blob), Charsets.UTF_8)
}
