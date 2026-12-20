package dev.valise.android.sync

import com.google.gson.annotations.SerializedName
import java.security.MessageDigest

data class ChunkMeta(
    @SerializedName("offset") val offset: Long,
    @SerializedName("len") val len: Int,
    @SerializedName("hash") val hash: String
)

/**
 * Lightweight SHA-256 helper retained for TrustedWifiGuard and legacy SQLite migration.
 * All FastCDC content-defined chunking runs inside the shared native Rust core via UniFFI.
 */
object FastCdc {
    fun sha256Hex(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, offset, len)
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
