package dev.valise.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.valise.android.crypto.EncryptedFileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

/**
 * RAM-only encrypted image thumbnail cache (zero plaintext ever written to disk).
 * Downsamples photos cleanly via inSampleSize + respects EXIF rotation.
 */
object ThumbnailCache {
    private val maxKb = (Runtime.getRuntime().maxMemory() / 1024L / 10L)
        .toInt()
        .coerceIn(8 * 1024, 32 * 1024)

    private val cache = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun clear() {
        cache.evictAll()
    }

    fun getOrDecode(file: File, fileCrypto: EncryptedFileStore?, targetPx: Int): Bitmap? {
        if (!file.isFile) return null
        val key = "${file.absolutePath}:${file.lastModified()}:$targetPx"
        cache.get(key)?.let { return it }

        val raw = runCatching {
            if (fileCrypto != null) fileCrypto.readDecryptedBytes(file) else file.readBytes()
        }.getOrNull() ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while ((bounds.outWidth / (sample * 2)) >= targetPx && (bounds.outHeight / (sample * 2)) >= targetPx) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOpts) ?: return null

        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(raw))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val rotated = applyExifRotation(decoded, orientation)
        if (rotated !== decoded) decoded.recycle()
        cache.put(key, rotated)
        return rotated
    }

    private fun applyExifRotation(bmp: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.preScale(1f, -1f)
            else -> return bmp
        }
        return runCatching {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }.getOrDefault(bmp)
    }
}

@Composable
fun rememberEncryptedThumbnail(
    file: File?,
    fileCrypto: EncryptedFileStore?,
    isCached: Boolean,
    targetPx: Int = 220
): Bitmap? {
    val pathKey = file?.absolutePath
    var bmp by remember(pathKey, isCached, targetPx) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(pathKey, isCached, targetPx) {
        if (!isCached || file == null || !file.isFile) {
            bmp = null
            return@LaunchedEffect
        }
        bmp = withContext(Dispatchers.IO) {
            ThumbnailCache.getOrDecode(file, fileCrypto, targetPx)
        }
    }
    return bmp
}
