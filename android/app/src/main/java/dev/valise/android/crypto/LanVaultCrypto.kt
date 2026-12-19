package dev.valise.android.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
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
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

const val PROTOCOL_VERSION = 3
const val DEFAULT_SYNC_PORT = 47747
const val FRAME_TYPE_CONTROL: Byte = 0x01
const val FRAME_TYPE_BLOCK: Byte = 0x02
const val MAX_FRAME_BYTES = 8 * 1024 * 1024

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

private fun p256Spec(): ECParameterSpec {
    val params = AlgorithmParameters.getInstance("EC")
    params.init(ECGenParameterSpec("secp256r1"))
    return params.getParameterSpec(ECParameterSpec::class.java)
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

fun decodeUncompressedP256(bytes: ByteArray): ECPublicKey {
    require(bytes.size == 65 && bytes[0] == 0x04.toByte()) {
        "Invalid uncompressed P-256 point (len=${bytes.size})"
    }
    val x = BigInteger(1, bytes.copyOfRange(1, 33))
    val y = BigInteger(1, bytes.copyOfRange(33, 65))
    val spec = ECPublicKeySpec(ECPoint(x, y), p256Spec())
    return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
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

fun verifyP256SignatureP1363(uncompressedPub: ByteArray, message: ByteArray, sigP1363: ByteArray): Boolean {
    if (sigP1363.size != 64) return false
    val pubKey = decodeUncompressedP256(uncompressedPub)
    val der = p1363ToDer(sigP1363, 32)
    val sig = Signature.getInstance("SHA256withECDSA")
    sig.initVerify(pubKey)
    sig.update(message)
    return sig.verify(der)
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

internal fun p1363ToDer(raw: ByteArray, partLen: Int): ByteArray {
    val r = BigInteger(1, raw.copyOfRange(0, partLen)).toByteArray()
    val s = BigInteger(1, raw.copyOfRange(partLen, partLen * 2)).toByteArray()
    val seqLen = 2 + r.size + 2 + s.size
    val out = ByteArray(2 + seqLen)
    var p = 0
    out[p++] = 0x30
    out[p++] = seqLen.toByte()
    out[p++] = 0x02
    out[p++] = r.size.toByte()
    System.arraycopy(r, 0, out, p, r.size)
    p += r.size
    out[p++] = 0x02
    out[p++] = s.size.toByte()
    System.arraycopy(s, 0, out, p, s.size)
    return out
}

private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray = hmacSha256(salt, ikm)

private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
    val out = ByteArray(length)
    var prev = ByteArray(0)
    var offset = 0
    var counter: Byte = 1
    while (offset < length) {
        val input = ByteArray(prev.size + info.size + 1)
        System.arraycopy(prev, 0, input, 0, prev.size)
        System.arraycopy(info, 0, input, prev.size, info.size)
        input[prev.size + info.size] = counter
        prev = hmacSha256(prk, input)
        val take = minOf(prev.size, length - offset)
        System.arraycopy(prev, 0, out, offset, take)
        offset += take
        counter++
    }
    return out
}

private data class EphHelloPacket(
    @SerializedName("protocol_version") val protocolVersion: Int,
    @SerializedName("ephemeral_pub") val ephemeralPub: String,
    @SerializedName("nonce") val nonce: String
)

private data class IdentityAuthPacket(
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("device_name") val deviceName: String,
    @SerializedName("identity_pub") val identityPub: String,
    @SerializedName("signature") val signature: String
)

data class PeerHandshakeInfo(
    val deviceId: String,
    val deviceName: String,
    val identityPub: ByteArray,
    val sasCode: String
)

class EncryptedStream(
    private val socket: Socket,
    private val txKey: SecretKeySpec,
    private val rxKey: SecretKeySpec
) {
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())
    private var txSeq = 0L
    private var rxSeq = 0L

    private fun makeNonce(seq: Long): ByteArray {
        val bb = ByteBuffer.allocate(12)
        bb.putInt(0)
        bb.putLong(seq)
        return bb.array()
    }

    fun writeFrame(frameType: Byte, payload: ByteArray) {
        require(payload.size + 1 <= MAX_FRAME_BYTES) { "Frame too large" }
        val plain = ByteArray(1 + payload.size)
        plain[0] = frameType
        System.arraycopy(payload, 0, plain, 1, payload.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, txKey, GCMParameterSpec(128, makeNonce(txSeq++)))
        val ct = cipher.doFinal(plain)

        output.writeInt(ct.size)
        output.write(ct)
        output.flush()
    }

    fun readFrame(): Pair<Byte, ByteArray> {
        val len = input.readInt()
        require(len in 17..(MAX_FRAME_BYTES + 16)) { "Invalid frame length: $len" }
        val ct = ByteArray(len)
        input.readFully(ct)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, rxKey, GCMParameterSpec(128, makeNonce(rxSeq++)))
        val plain = cipher.doFinal(ct)
        require(plain.isNotEmpty()) { "Empty decrypted frame" }
        return Pair(plain[0], plain.copyOfRange(1, plain.size))
    }

    fun close() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

private val handshakeGson = Gson()

private fun writePlainJson(out: DataOutputStream, obj: Any) {
    val bytes = handshakeGson.toJson(obj).toByteArray(Charsets.UTF_8)
    out.writeInt(bytes.size)
    out.write(bytes)
    out.flush()
}

private fun <T> readPlainJson(input: DataInputStream, cls: Class<T>): T {
    val len = input.readInt()
    require(len in 1..65536) { "Invalid handshake length: $len" }
    val bytes = ByteArray(len)
    input.readFully(bytes)
    return handshakeGson.fromJson(String(bytes, Charsets.UTF_8), cls)
}

private fun computeEphemeralTranscript(
    cEphPub: ByteArray,
    cNonce: ByteArray,
    sEphPub: ByteArray,
    sNonce: ByteArray
): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("valise-v2".toByteArray(Charsets.UTF_8))
    val lenBuf = ByteBuffer.allocate(4)
    for (part in listOf(cEphPub, cNonce, sEphPub, sNonce)) {
        lenBuf.clear()
        lenBuf.putInt(part.size)
        md.update(lenBuf.array())
        md.update(part)
    }
    return md.digest()
}

private fun computeSasCode(ephTranscript: ByteArray, cIdPub: ByteArray, sIdPub: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update("valise-v2-sas".toByteArray(Charsets.UTF_8))
    md.update(ephTranscript)
    val lenBuf = ByteBuffer.allocate(4)
    for (part in listOf(cIdPub, sIdPub)) {
        lenBuf.clear()
        lenBuf.putInt(part.size)
        md.update(lenBuf.array())
        md.update(part)
    }
    val digest = md.digest()
    val num = ByteBuffer.wrap(digest, 0, 4).int.toLong() and 0xFFFFFFFFL
    return "%06d".format(num % 1_000_000L)
}

private fun ecdhSharedSecret(myPriv: PrivateKey, peerPubBytes: ByteArray): ByteArray {
    val ka = KeyAgreement.getInstance("ECDH")
    ka.init(myPriv)
    ka.doPhase(decodeUncompressedP256(peerPubBytes), true)
    return ka.generateSecret()
}

private fun deriveKeys(sharedSecret: ByteArray, ephTranscript: ByteArray): Pair<SecretKeySpec, SecretKeySpec> {
    val prk = hkdfExtract(ephTranscript, sharedSecret)
    val c2s = hkdfExpand(prk, "valise-v2-c2s-key".toByteArray(Charsets.UTF_8), 32)
    val s2c = hkdfExpand(prk, "valise-v2-s2c-key".toByteArray(Charsets.UTF_8), 32)
    return Pair(SecretKeySpec(c2s, "AES"), SecretKeySpec(s2c, "AES"))
}

private fun authPayload(tag: String, ephTranscript: ByteArray): ByteArray {
    val tb = tag.toByteArray(Charsets.UTF_8)
    val out = ByteArray(tb.size + ephTranscript.size)
    System.arraycopy(tb, 0, out, 0, tb.size)
    System.arraycopy(ephTranscript, 0, out, tb.size, ephTranscript.size)
    return out
}

/**
 * Noise-style client handshake: ONLY ephemeral key + nonce in cleartext.
 * Device ID, device name, identity public key, and ECDSA signature are all sent encrypted.
 */
fun handshakeClient(
    socket: Socket,
    identity: DeviceIdentity,
    deviceName: String
): Pair<EncryptedStream, PeerHandshakeInfo> {
    val input = DataInputStream(socket.getInputStream())
    val output = DataOutputStream(socket.getOutputStream())
    val b64Enc = Base64.getEncoder()
    val b64Dec = Base64.getDecoder()

    val ephKp = generateP256KeyPair()
    val ephPub = encodeUncompressedP256(ephKp.public as ECPublicKey)
    val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }

    // Flight 1 (cleartext: ephemeral only)
    writePlainJson(output, EphHelloPacket(PROTOCOL_VERSION, b64Enc.encodeToString(ephPub), b64Enc.encodeToString(nonce)))

    // Flight 2 (cleartext: server ephemeral only)
    val serverEph = readPlainJson(input, EphHelloPacket::class.java)
    require(serverEph.protocolVersion == PROTOCOL_VERSION) {
        "Unsupported server protocol version: ${serverEph.protocolVersion}"
    }
    val sEphPub = b64Dec.decode(serverEph.ephemeralPub)
    val sNonce = b64Dec.decode(serverEph.nonce)

    val ephTranscript = computeEphemeralTranscript(ephPub, nonce, sEphPub, sNonce)
    val shared = ecdhSharedSecret(ephKp.private, sEphPub)
    val (c2s, s2c) = deriveKeys(shared, ephTranscript)
    val enc = EncryptedStream(socket, txKey = c2s, rxKey = s2c)

    // Flight 3 (ENCRYPTED): Client identity + signature
    val cSig = identity.signP1363(authPayload("valise-v2-client-auth", ephTranscript))
    enc.writeFrame(
        FRAME_TYPE_CONTROL,
        handshakeGson.toJson(
            IdentityAuthPacket(
                deviceId = identity.deviceId,
                deviceName = deviceName,
                identityPub = b64Enc.encodeToString(identity.publicKeyBytes),
                signature = b64Enc.encodeToString(cSig)
            )
        ).toByteArray(Charsets.UTF_8)
    )

    // Flight 4 (ENCRYPTED): Server identity + signature
    val (ft, body) = enc.readFrame()
    require(ft == FRAME_TYPE_CONTROL) { "Expected control frame for ServerAuth" }
    val sAuth = handshakeGson.fromJson(String(body, Charsets.UTF_8), IdentityAuthPacket::class.java)
    val sIdPub = b64Dec.decode(sAuth.identityPub)
    require(deriveDeviceId(sIdPub) == sAuth.deviceId) { "Server device_id mismatch" }
    val sSig = b64Dec.decode(sAuth.signature)
    require(verifyP256SignatureP1363(sIdPub, authPayload("valise-v2-server-auth", ephTranscript), sSig)) {
        "Server ECDSA signature verification failed"
    }

    val sas = computeSasCode(ephTranscript, identity.publicKeyBytes, sIdPub)
    return Pair(enc, PeerHandshakeInfo(sAuth.deviceId, sAuth.deviceName, sIdPub, sas))
}

fun handshakeServer(
    socket: Socket,
    identity: DeviceIdentity,
    deviceName: String
): Pair<EncryptedStream, PeerHandshakeInfo> {
    val input = DataInputStream(socket.getInputStream())
    val output = DataOutputStream(socket.getOutputStream())
    val b64Enc = Base64.getEncoder()
    val b64Dec = Base64.getDecoder()

    // Flight 1 (cleartext: client ephemeral only)
    val clientEph = readPlainJson(input, EphHelloPacket::class.java)
    require(clientEph.protocolVersion == PROTOCOL_VERSION) {
        "Unsupported client protocol version: ${clientEph.protocolVersion}"
    }
    val cEphPub = b64Dec.decode(clientEph.ephemeralPub)
    val cNonce = b64Dec.decode(clientEph.nonce)

    val ephKp = generateP256KeyPair()
    val ephPub = encodeUncompressedP256(ephKp.public as ECPublicKey)
    val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }

    // Flight 2 (cleartext: server ephemeral only)
    writePlainJson(output, EphHelloPacket(PROTOCOL_VERSION, b64Enc.encodeToString(ephPub), b64Enc.encodeToString(nonce)))

    val ephTranscript = computeEphemeralTranscript(cEphPub, cNonce, ephPub, nonce)
    val shared = ecdhSharedSecret(ephKp.private, cEphPub)
    val (c2s, s2c) = deriveKeys(shared, ephTranscript)
    val enc = EncryptedStream(socket, txKey = s2c, rxKey = c2s)

    // Flight 3 (ENCRYPTED): Receive & verify Client identity + signature
    val (ft, body) = enc.readFrame()
    require(ft == FRAME_TYPE_CONTROL) { "Expected control frame for ClientAuth" }
    val cAuth = handshakeGson.fromJson(String(body, Charsets.UTF_8), IdentityAuthPacket::class.java)
    val cIdPub = b64Dec.decode(cAuth.identityPub)
    require(deriveDeviceId(cIdPub) == cAuth.deviceId) { "Client device_id mismatch" }
    val cSig = b64Dec.decode(cAuth.signature)
    require(verifyP256SignatureP1363(cIdPub, authPayload("valise-v2-client-auth", ephTranscript), cSig)) {
        "Client ECDSA signature verification failed"
    }

    // Flight 4 (ENCRYPTED): Send Server identity + signature
    val sSig = identity.signP1363(authPayload("valise-v2-server-auth", ephTranscript))
    enc.writeFrame(
        FRAME_TYPE_CONTROL,
        handshakeGson.toJson(
            IdentityAuthPacket(
                deviceId = identity.deviceId,
                deviceName = deviceName,
                identityPub = b64Enc.encodeToString(identity.publicKeyBytes),
                signature = b64Enc.encodeToString(sSig)
            )
        ).toByteArray(Charsets.UTF_8)
    )

    val sas = computeSasCode(ephTranscript, cIdPub, identity.publicKeyBytes)
    return Pair(enc, PeerHandshakeInfo(cAuth.deviceId, cAuth.deviceName, cIdPub, sas))
}
