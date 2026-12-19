package dev.valise.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.sync.DriveBrowserItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File

private val Obsidian = Color(0xFF08080A)
private val Gold = Color(0xFFC5A164)
private val OkGreen = Color(0xFF46C985)
private val TextMain = Color(0xFFEEF1F6)
private val TextSub = Color(0xFF9EA4B2)

fun isImageFileName(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "bmp")
}

/**
 * Decodes an encrypted (or plain) cached photo strictly in RAM — zero plaintext image ever hits disk!
 */
private fun decodeRotatedBitmap(file: File, fileCrypto: EncryptedFileStore?, maxDim: Int = 2048): Bitmap? {
    if (!file.isFile) return null
    val bytes = if (fileCrypto != null) fileCrypto.readDecryptedBytes(file) else file.readBytes()
    if (bytes.isEmpty()) return null

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    while ((bounds.outWidth / sample) > maxDim || (bounds.outHeight / sample) > maxDim) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null

    val degrees = runCatching {
        val exif = ExifInterface(ByteArrayInputStream(bytes))
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }.getOrDefault(0f)

    if (degrees == 0f) return raw
    val matrix = Matrix().apply { postRotate(degrees) }
    val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    if (rotated != raw) raw.recycle()
    return rotated
}

@Composable
fun ImageViewerOverlay(
    images: List<DriveBrowserItem>,
    initialIndex: Int,
    resolveFile: (String) -> File?,
    fileCrypto: EncryptedFileStore?,
    onClose: () -> Unit,
    onRequestDownload: (DriveBrowserItem, () -> Unit) -> Unit,
    onToggleOffline: (DriveBrowserItem, Boolean) -> Unit,
    onStoreLocally: (DriveBrowserItem) -> Unit,
    onShare: (DriveBrowserItem) -> Unit
) {
    if (images.isEmpty()) {
        onClose()
        return
    }

    BackHandler { onClose() }

    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, images.lastIndex),
        pageCount = { images.size }
    )
    var chromeVisible by remember { mutableStateOf(true) }
    var reloadNonce by remember { mutableIntStateOf(0) }

    val currentItem = images[pagerState.currentPage]

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Obsidian)
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            val item = images[page]
            var bitmap by remember(item.relPath, reloadNonce) { mutableStateOf<Bitmap?>(null) }
            var loading by remember(item.relPath, reloadNonce) { mutableStateOf(true) }
            var scale by remember(page) { mutableFloatStateOf(1f) }
            var offset by remember(page) { mutableStateOf(Offset.Zero) }

            LaunchedEffect(item.relPath, reloadNonce) {
                loading = true
                val localFile = resolveFile(item.relPath)
                if (localFile != null && localFile.isFile) {
                    bitmap = withContext(Dispatchers.IO) { decodeRotatedBitmap(localFile, fileCrypto) }
                    loading = false
                } else {
                    onRequestDownload(item) {
                        reloadNonce++
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(page) {
                        detectTapGestures(
                            onTap = { chromeVisible = !chromeVisible },
                            onDoubleTap = {
                                if (scale > 1.1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(page, scale) {
                        if (scale > 1.02f) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextScale = (scale * zoom).coerceIn(1f, 5f)
                                scale = nextScale
                                offset = if (nextScale <= 1.02f) Offset.Zero else offset + pan
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                val bmp = bitmap
                when {
                    bmp != null -> {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y
                                }
                        )
                    }
                    loading -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(color = Gold, strokeWidth = 2.5.dp)
                            Text("Loading ${item.name}...", color = TextSub, fontSize = 13.sp)
                        }
                    }
                    else -> {
                        Text("Unable to preview image", color = TextSub, fontSize = 14.sp)
                    }
                }
            }
        }

        // Minimal floating top bar
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Obsidian.copy(alpha = 0.88f), Color.Transparent)
                        )
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextMain)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        currentItem.name,
                        color = TextMain,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (images.size > 1) {
                        Text(
                            "${pagerState.currentPage + 1} / ${images.size}",
                            color = TextSub,
                            fontSize = 11.sp
                        )
                    }
                }
                IconButton(onClick = { onToggleOffline(currentItem, !currentItem.isPinned) }) {
                    Icon(
                        Icons.Default.OfflinePin,
                        contentDescription = "Available offline",
                        tint = if (currentItem.isPinned) OkGreen else TextSub
                    )
                }
                IconButton(onClick = { onStoreLocally(currentItem) }) {
                    Icon(Icons.Default.Download, contentDescription = "Store locally", tint = Gold)
                }
                IconButton(onClick = { onShare(currentItem) }) {
                    Icon(Icons.Default.Share, contentDescription = "Share", tint = TextMain)
                }
            }
        }
    }
}
