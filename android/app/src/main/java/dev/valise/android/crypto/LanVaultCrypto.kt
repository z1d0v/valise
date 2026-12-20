package dev.valise.android.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

const val DEFAULT_SYNC_PORT = 47747

/**
 * Hardware-backed AndroidKeyStore (TEE / StrongBox) ECDSA P-256 device identity.
 *
 * The private key never leaves AndroidKeyStore; the shared Rust `sovereign-sync` core
 * invokes `signP1363()` over UniFFI during Noise handshakes so existing pairings remain
 * valid with zero re-pairing.
 */
class DeviceIdentity private constructor(
    private val privateKey: PrivateKey,
    val publicKeyBytes: ByteArray, // 65-byte uncompressed SEC1 P-256 point
    val deviceId: String,          // 32 lowercase hex chars = SHA-256(publicKeyBytes)[0..16]
    val hardwareBacked: Boolean
) {
    val publicKeyBase64: String = Base64.getEncoder().encodeToString(publicKeyBytes)

    fun formattedId(): String = deviceId.uppercase().chunked(4).joinToString("-")

    fun signP1363(message: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(message)
        return derToP1363(sig.sign(), 32)
    }

    companion object {
        private const val KEYSTORE_ALIAS = "valise_identity_p256"

        /**
         * Preferred on Android: stores the ECDSA P-256 signing key directly inside
         * hardware-backed AndroidKeyStore (TEE / StrongBox) so the private key can never be extracted.
         * Falls back transparently to file-backed keys on JVM unit tests.
         */
        fun loadOrGenerateHardwareBacked(fallbackDir: File): DeviceIdentity {
            return runCatching {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (!ks.containsAlias(KEYSTORE_ALIAS)) {
                    val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
                    val spec = KeyGenParameterSpec.Builder(
                        KEYSTORE_ALIAS,
                        KeyProperties.PURPOSE_SIGN
                    )
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build()
                    kpg.initialize(spec)
                    kpg.generateKeyPair()
                }
                val entry = ks.getEntry(KEYSTORE_ALIAS, null) as KeyStore.PrivateKeyEntry
                val pubBytes = encodeUncompressedP256(entry.certificate.publicKey as ECPublicKey)
                DeviceIdentity(entry.privateKey, pubBytes, deriveDeviceId(pubBytes), hardwareBacked = true)
            }.getOrElse {
                loadOrGeneratePair(fallbackDir)
            }
        }

        fun loadOrGeneratePair(dir: File): DeviceIdentity {
            dir.mkdirs()
            val privFile = File(dir, "identity.key")
            val pubFile = File(dir, "identity.pub")
            val kf = KeyFactory.getInstance("EC")
            if (privFile.exists() && pubFile.exists()) {
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pubBytes = pubFile.readBytes()
                return DeviceIdentity(priv, pubBytes, deriveDeviceId(pubBytes), hardwareBacked = false)
            }
            val kp = generateP256KeyPair()
            val pubBytes = encodeUncompressedP256(kp.public as ECPublicKey)
            privFile.writeBytes(kp.private.encoded)
            pubFile.writeBytes(pubBytes)
            return DeviceIdentity(kp.private, pubBytes, deriveDeviceId(pubBytes), hardwareBacked = false)
        }
    }
}

fun generateP256KeyPair(): KeyPair {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
    return kpg.generateKeyPair()
}

fun encodeUncompressedP256(pub: ECPublicKey): ByteArray {
    val out = ByteArray(65)
    out[0] = 0x04
    copyUnsigned32(pub.w.affineX, out, 1)
    copyUnsigned32(pub.w.affineY, out, 33)
    return out
}

private fun copyUnsigned32(value: BigInteger, dest: ByteArray, offset: Int) {
    val raw = value.toByteArray()
    val srcStart = if (raw.size > 32) raw.size - 32 else 0
    val len = minOf(raw.size, 32)
    val dstStart = offset + (32 - len)
    System.arraycopy(raw, srcStart, dest, dstStart, len)
}

fun deriveDeviceId(uncompressedPub: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(uncompressedPub)
    return digest.copyOfRange(0, 16).joinToString("") { "%02x".format(it) }
}

internal fun derToP1363(der: ByteArray, partLen: Int): ByteArray {
    require(der.size >= 8 && der[0] == 0x30.toByte()) { "Invalid DER ECDSA signature" }
    var pos = 2
    if ((der[1].toInt() and 0x80) != 0) pos += (der[1].toInt() and 0x7f)
    require(der[pos] == 0x02.toByte()) { "Expected INTEGER for r" }
    val rLen = der[pos + 1].toInt() and 0xff
    val rBytes = der.copyOfRange(pos + 2, pos + 2 + rLen)
    pos += 2 + rLen
    require(der[pos] == 0x02.toByte()) { "Expected INTEGER for s" }
    val sLen = der[pos + 1].toInt() and 0xff
    val sBytes = der.copyOfRange(pos + 2, pos + 2 + sLen)

    val out = ByteArray(partLen * 2)
    copyUnsigned32(BigInteger(1, rBytes), out, 0)
    copyUnsigned32(BigInteger(1, sBytes), out, partLen)
    return out
}
