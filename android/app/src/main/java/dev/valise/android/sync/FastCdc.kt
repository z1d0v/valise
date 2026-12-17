package dev.valise.android.sync

import com.google.gson.annotations.SerializedName
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

data class ChunkMeta(
    @SerializedName("offset") val offset: Long,
    @SerializedName("len") val len: Int,
    @SerializedName("hash") val hash: String
)

data class ChunkedFile(
    val totalSize: Long,
    val fileHash: String,
    val chunks: List<ChunkMeta>
)

/**
 * FastCDC Gear-hash content-defined chunker.
 * Uses the exact same SplitMix64 table and masks as Rust `core/src/chunker.rs`.
 */
object FastCdc {
    const val MIN_CHUNK = 16 * 1024
    const val AVG_CHUNK = 64 * 1024
    const val MAX_CHUNK = 256 * 1024

    private const val MASK_S = 0x0000_d903_0353_0000L
    private const val MASK_L = 0x0000_d900_0353_0000L

    private val GEAR_TABLE: LongArray = LongArray(256).also { table ->
        var state = 0x4c41_4e56_4155_4c54L // "LANVAULT"
        for (i in 0 until 256) {
            state += -0x61c8_8646_80b5_83ebL // 0x9e3779b97f4a7c15 unsigned
            var z = state
            z = (z xor (z ushr 30)) * -0x40a7_b892_e31b_1a47L // 0xbf58476d1ce4e5b9
            z = (z xor (z ushr 27)) * -0x6b2f_b644_ecce_ee15L // 0x94d049bb133111eb
            table[i] = z xor (z ushr 31)
        }
    }

    private fun findCutpoint(data: ByteArray, start: Int, len: Int): Int {
        if (len <= MIN_CHUNK) return len
        val maxPos = minOf(len, MAX_CHUNK)
        val normalPos = minOf(len, AVG_CHUNK)
        var fp = 0L
        var i = MIN_CHUNK

        while (i < normalPos) {
            fp = (fp shl 1) + GEAR_TABLE[data[start + i].toInt() and 0xff]
            if ((fp and MASK_S) == 0L) return i + 1
            i++
        }
        while (i < maxPos) {
            fp = (fp shl 1) + GEAR_TABLE[data[start + i].toInt() and 0xff]
            if ((fp and MASK_L) == 0L) return i + 1
            i++
        }
        return maxPos
    }

    fun sha256Hex(bytes: ByteArray, offset: Int = 0, len: Int = bytes.size): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, offset, len)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun chunkFile(file: File): ChunkedFile = file.inputStream().use { chunkStream(it) }

    fun chunkStream(input: InputStream): ChunkedFile {
        val fullMd = MessageDigest.getInstance("SHA-256")
        val chunks = mutableListOf<ChunkMeta>()
        val buf = ByteArray(MAX_CHUNK * 2)
        var bufLen = 0
        var fileOffset = 0L

        while (true) {
            while (bufLen < MAX_CHUNK) {
                val n = input.read(buf, bufLen, minOf(64 * 1024, buf.size - bufLen))
                if (n <= 0) break
                fullMd.update(buf, bufLen, n)
                bufLen += n
            }
            if (bufLen == 0) break

            val cut = findCutpoint(buf, 0, bufLen)
            val hash = sha256Hex(buf, 0, cut)
            chunks.add(ChunkMeta(offset = fileOffset, len = cut, hash = hash))
            fileOffset += cut
            if (cut < bufLen) {
                System.arraycopy(buf, cut, buf, 0, bufLen - cut)
            }
            bufLen -= cut
        }

        val fileHash = fullMd.digest().joinToString("") { "%02x".format(it) }
        return ChunkedFile(totalSize = fileOffset, fileHash = fileHash, chunks = chunks)
    }

    fun readChunkSlice(file: File, offset: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(out)
        }
        return out
    }
}
