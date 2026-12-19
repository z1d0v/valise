package dev.valise.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.sync.DriveBrowserItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

private val TEXT_PREVIEW_EXTS = setOf(
    "txt", "md", "markdown", "json", "toml", "yaml", "yml",
    "csv", "log", "xml", "ini", "conf", "cfg", "env",
    "sh", "bash", "zsh", "py", "rs", "kt", "kts", "java",
    "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp", "go",
    "html", "css", "sql", "gradle"
)

private val CODE_MONO_EXTS = setOf(
    "json", "toml", "yaml", "yml", "csv", "log", "xml", "ini", "conf", "cfg",
    "sh", "bash", "zsh", "py", "rs", "kt", "kts", "java", "js", "ts", "tsx", "jsx",
    "c", "h", "cpp", "hpp", "go", "html", "css", "sql", "gradle"
)

fun isPdfFileName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() == "pdf"

fun isTextFileName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in TEXT_PREVIEW_EXTS

/**
 * In-app fullscreen PDF (Android PdfRenderer) and Text/Markdown reader.
 * Keeps decryption private inside Valise (temp PDF file unlinked immediately on close).
 */
@Composable
fun DocumentViewerOverlay(
    item: DriveBrowserItem,
    resolveFile: (String) -> File?,
    fileCrypto: EncryptedFileStore?,
    onClose: () -> Unit,
    onRequestDownload: (DriveBrowserItem, onReady: () -> Unit) -> Unit,
    onToggleOffline: (DriveBrowserItem, Boolean) -> Unit,
    onStoreLocally: (DriveBrowserItem) -> Unit,
    onShare: (DriveBrowserItem) -> Unit,
    onToast: (String) -> Unit
) {
    BackHandler { onClose() }

    val ctx = LocalContext.current
    var localFile by remember(item.relPath) { mutableStateOf(resolveFile(item.relPath)) }
    val fileReady = localFile?.isFile == true
    var downloadRequested by remember(item.relPath) { mutableStateOf(false) }

    LaunchedEffect(item.relPath, fileReady) {
        if (!fileReady && !downloadRequested) {
            downloadRequested = true
            onRequestDownload(item) {
                localFile = resolveFile(item.relPath)
            }
        }
    }

    val isPdf = remember(item.name) { isPdfFileName(item.name) }
    val isCode = remember(item.name) { item.name.substringAfterLast('.', "").lowercase() in CODE_MONO_EXTS }

    // Text state
    var textContent by remember(item.relPath) { mutableStateOf<String?>(null) }
    var textTruncated by remember(item.relPath) { mutableStateOf(false) }
    var textError by remember(item.relPath) { mutableStateOf<String?>(null) }

    // PDF state
    var pdfPageCount by remember(item.relPath) { mutableIntStateOf(0) }
    var pdfError by remember(item.relPath) { mutableStateOf<String?>(null) }
    var pdfZoom by remember(item.relPath) { mutableFloatStateOf(1f) }
    var pdfOffset by remember(item.relPath) { mutableStateOf(Offset.Zero) }
    var pdfTempFile by remember(item.relPath) { mutableStateOf<File?>(null) }
    var pdfDescriptor by remember(item.relPath) { mutableStateOf<ParcelFileDescriptor?>(null) }
    var pdfRenderer by remember(item.relPath) { mutableStateOf<PdfRenderer?>(null) }
    val renderMutex = remember(item.relPath) { Any() }

    // Load text into RAM
    LaunchedEffect(item.relPath, localFile, isPdf) {
        val f = localFile ?: return@LaunchedEffect
        if (!f.isFile || isPdf) return@LaunchedEffect
        val res = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = if (fileCrypto != null) fileCrypto.readDecryptedBytes(f) else f.readBytes()
                val maxChars = 256 * 1024
                if (bytes.size > maxChars) {
                    Pair(String(bytes, 0, maxChars, Charsets.UTF_8), true)
                } else {
                    Pair(String(bytes, Charsets.UTF_8), false)
                }
            }
        }
        res.onSuccess { (txt, trunc) ->
            textContent = txt
            textTruncated = trunc
        }.onFailure { err ->
            textError = err.message ?: "Unable to read document"
        }
    }

    // Open PDF renderer via short-lived private temp file (deleted immediately on dispose)
    DisposableEffect(item.relPath, localFile, isPdf) {
        val f = localFile
        if (f != null && f.isFile && isPdf) {
            runCatching {
                val tmpDir = File(ctx.cacheDir, "pdf_tmp").apply { mkdirs() }
                val tmp = File(tmpDir, "${UUID.randomUUID()}.pdf")
                tmp.outputStream().use { out ->
                    if (fileCrypto != null) fileCrypto.copyDecryptedTo(f, out)
                    else f.inputStream().use { it.copyTo(out) }
                }
                val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = PdfRenderer(pfd)
                pdfTempFile = tmp
                pdfDescriptor = pfd
                pdfRenderer = renderer
                pdfPageCount = renderer.pageCount
            }.onFailure { err ->
                pdfError = err.message ?: "Unable to open PDF"
            }
        }
        onDispose {
            synchronized(renderMutex) {
                runCatching { pdfRenderer?.close() }
                runCatching { pdfDescriptor?.close() }
                pdfRenderer = null
                pdfDescriptor = null
                pdfTempFile?.let { f ->
                    runCatching { f.delete() }
                }
                pdfTempFile = null
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ValiseColors.Bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Clean Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ValiseColors.Surface)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = ValiseColors.Ink)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    item.name,
                    color = ValiseColors.Ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isPdf && pdfPageCount > 0) {
                    Text(
                        "$pdfPageCount ${if (pdfPageCount == 1) "page" else "pages"}  •  Encrypted preview",
                        color = ValiseColors.Muted,
                        fontSize = 11.5.sp
                    )
                } else if (!isPdf && textContent != null) {
                    Text(
                        if (textTruncated) "Previewing first 256 KB" else "Encrypted preview",
                        color = ValiseColors.Muted,
                        fontSize = 11.5.sp
                    )
                }
            }
            if (!isPdf && !textContent.isNullOrEmpty()) {
                IconButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText(item.name, textContent))
                    onToast("Copied text")
                }) {
                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy", tint = ValiseColors.Muted)
                }
            }
            IconButton(onClick = { onToggleOffline(item, !item.isPinned) }) {
                Icon(
                    Icons.Default.OfflinePin,
                    contentDescription = "Available offline",
                    tint = if (item.isPinned) ValiseColors.Green else ValiseColors.Muted
                )
            }
            IconButton(onClick = { onStoreLocally(item) }) {
                Icon(Icons.Default.Download, contentDescription = "Store locally", tint = ValiseColors.Gold)
            }
            IconButton(onClick = { onShare(item) }) {
                Icon(Icons.Default.Share, contentDescription = "Share", tint = ValiseColors.Muted)
            }
        }

        HorizontalDivider(color = ValiseColors.Border, thickness = 0.75.dp)

        // Document Body
        Box(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f)
        ) {
            if (!fileReady) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = ValiseColors.Gold)
                    Text("Fetching from your vault...", color = ValiseColors.Muted, fontSize = 13.sp)
                }
            } else if (isPdf) {
                if (pdfError != null) {
                    Text(
                        pdfError!!,
                        color = ValiseColors.Danger,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp)
                    )
                } else if (pdfRenderer != null && pdfPageCount > 0) {
                    val transformState = rememberTransformableState { zoomChange, panChange, _ ->
                        val next = (pdfZoom * zoomChange).coerceIn(1f, 3.5f)
                        pdfZoom = next
                        pdfOffset = if (next > 1f) pdfOffset + panChange else Offset.Zero
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(Unit) {
                                detectTapGestures(onDoubleTap = {
                                    if (pdfZoom > 1.05f) {
                                        pdfZoom = 1f
                                        pdfOffset = Offset.Zero
                                    } else {
                                        pdfZoom = 2f
                                    }
                                })
                            }
                            .transformable(state = transformState, enabled = pdfZoom > 1.01f)
                            .graphicsLayer(
                                scaleX = pdfZoom,
                                scaleY = pdfZoom,
                                translationX = pdfOffset.x,
                                translationY = pdfOffset.y
                            ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(pdfPageCount) { pageIdx ->
                            PdfPageCard(
                                renderer = pdfRenderer!!,
                                mutex = renderMutex,
                                pageIndex = pageIdx,
                                totalPages = pdfPageCount
                            )
                        }
                    }
                }
            } else {
                if (textError != null) {
                    Text(
                        textError!!,
                        color = ValiseColors.Danger,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp)
                    )
                } else if (textContent == null) {
                    CircularProgressIndicator(
                        color = ValiseColors.Gold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                } else {
                    SelectionContainer {
                        Text(
                            text = textContent!!,
                            color = ValiseColors.Ink,
                            fontFamily = if (isCode) FontFamily.Monospace else FontFamily.Default,
                            fontSize = if (isCode) 12.5.sp else 15.sp,
                            lineHeight = if (isCode) 19.sp else 23.sp,
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 18.dp, vertical = 16.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfPageCard(
    renderer: PdfRenderer,
    mutex: Any,
    pageIndex: Int,
    totalPages: Int
) {
    var bitmap by remember(renderer, pageIndex) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(renderer, pageIndex) {
        bitmap = withContext(Dispatchers.IO) {
            synchronized(mutex) {
                runCatching {
                    renderer.openPage(pageIndex).use { page ->
                        val scale = 2.0f
                        val w = (page.width * scale).toInt().coerceIn(400, 1800)
                        val h = (page.height * scale).toInt().coerceIn(400, 2600)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(AndroidColor.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }.getOrNull()
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White)
                .border(1.dp, ValiseColors.Border, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = "Page ${pageIndex + 1}",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxWidth().height(360.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = ValiseColors.Gold, strokeWidth = 2.dp)
                }
            }
        }
        Text(
            "${pageIndex + 1} / $totalPages",
            color = ValiseColors.Muted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}
