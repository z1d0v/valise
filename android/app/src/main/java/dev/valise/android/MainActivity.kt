package dev.valise.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.DriveFolderUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import dev.valise.android.crypto.DEFAULT_SYNC_PORT
import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.network.DiscoveredLanPeer
import dev.valise.android.network.InboundSyncServer
import dev.valise.android.network.LanDiscoveryManager
import dev.valise.android.network.TrustedWifiGuard
import dev.valise.android.network.WifiDirectController
import dev.valise.android.service.SilentSyncJobService
import dev.valise.android.sync.DEFAULT_VAULT_ID
import dev.valise.android.sync.DriveBrowserItem
import dev.valise.android.sync.FolderConfig
import dev.valise.android.sync.LocalStorageExporter
import dev.valise.android.sync.PendingPair
import dev.valise.android.sync.SqliteVaultStore
import dev.valise.android.sync.SyncEngine
import dev.valise.android.sync.SyncEventRecord
import dev.valise.android.sync.SyncResult
import dev.valise.android.sync.TransferProgress
import dev.valise.android.sync.TrustedPeer
import dev.valise.android.sync.VaultStoreApi
import dev.valise.android.ui.BiometricLockScreen
import dev.valise.android.ui.DarkValisePalette
import dev.valise.android.ui.DocumentViewerOverlay
import dev.valise.android.ui.ImageViewerOverlay
import dev.valise.android.ui.LightValisePalette
import dev.valise.android.ui.ThemeMode
import dev.valise.android.ui.ThumbnailCache
import dev.valise.android.ui.ValiseColors
import dev.valise.android.ui.ValiseSettingsSheet
import dev.valise.android.ui.ValiseTheme
import dev.valise.android.ui.isImageFileName
import dev.valise.android.ui.isPdfFileName
import dev.valise.android.ui.isTextFileName
import dev.valise.android.ui.rememberEncryptedThumbnail
import dev.valise.android.ui.resolveIsDark
import dev.valise.android.ui.triggerBiometricUnlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgDark: Color @Composable get() = ValiseColors.Bg
private val SurfaceDark: Color @Composable get() = if (ValiseColors.IsDark) ValiseColors.Surface else ValiseColors.SurfaceElev
private val SurfaceAlt: Color @Composable get() = ValiseColors.SurfaceElev
private val Hairline: Color @Composable get() = ValiseColors.Border
private val Accent: Color @Composable get() = ValiseColors.Gold
private val AccentHi: Color @Composable get() = ValiseColors.GoldBright
private val OkGreen: Color @Composable get() = ValiseColors.Green
private val WarnAmber: Color @Composable get() = ValiseColors.GoldBright
private val DangerRed: Color @Composable get() = ValiseColors.Danger
private val TextMain: Color @Composable get() = ValiseColors.Ink
private val TextSub: Color @Composable get() = ValiseColors.Muted

class MainActivity : ComponentActivity() {
    private lateinit var identity: DeviceIdentity
    private lateinit var fileCrypto: EncryptedFileStore
    private lateinit var store: VaultStoreApi
    private lateinit var syncEngine: SyncEngine
    private lateinit var discovery: LanDiscoveryManager
    private lateinit var wifiDirect: WifiDirectController
    private lateinit var vaultDir: File

    private val lockedState = mutableStateOf(false)
    private val incomingShareUris = mutableStateOf<List<Uri>>(emptyList())
    private val incomingShareText = mutableStateOf<String?>(null)

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        LocalStorageExporter.clearOpenTempCache(this)
        handleIncomingShareIntent(intent)
        val dataDir = File(filesDir, "valise")
        vaultDir = File(filesDir, "vault").apply { mkdirs() }
        identity = DeviceIdentity.loadOrGenerateHardwareBacked(dataDir)
        fileCrypto = EncryptedFileStore.loadOrCreateHardwareBacked(dataDir)
        store = SqliteVaultStore.getInstance(applicationContext, fileCrypto)

        val prefs = getSharedPreferences("valise_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("app_lock_enabled", false)) {
            lockedState.value = true
        }

        // Always enforce the unified self-contained private Drive ("vault") path — never external storage
        val existingVault = store.listFolders().firstOrNull { it.folderId == DEFAULT_VAULT_ID }
        if (existingVault == null || existingVault.localPath != vaultDir.absolutePath) {
            store.upsertFolder(
                FolderConfig(
                    folderId = DEFAULT_VAULT_ID,
                    label = existingVault?.label ?: "My Files",
                    localPath = vaultDir.absolutePath,
                    enabled = existingVault?.enabled ?: true,
                    syncMode = existingVault?.syncMode ?: "send_receive"
                )
            )
        }

        val devName = Build.MODEL?.ifBlank { "Android" } ?: "Android"
        syncEngine = SyncEngine(identity, devName, store, fileCrypto, opaqueBlobMode = true)
        discovery = LanDiscoveryManager(this, identity.deviceId)
        wifiDirect = WifiDirectController(this)

        requestRuntimePermissions()

        setContent {
            var themeMode by remember {
                mutableStateOf(ThemeMode.fromKey(prefs.getString("theme_mode", "system")))
            }
            val isDark = resolveIsDark(themeMode)

            LaunchedEffect(isDark) {
                if (isDark) {
                    val darkBg = DarkValisePalette.bg.toArgb()
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(darkBg),
                        navigationBarStyle = SystemBarStyle.dark(darkBg),
                    )
                } else {
                    val lightBg = LightValisePalette.bg.toArgb()
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(lightBg, lightBg),
                        navigationBarStyle = SystemBarStyle.light(lightBg, lightBg),
                    )
                }
            }

            ValiseTheme(themeMode = themeMode) {
                if (lockedState.value) {
                    BiometricLockScreen(
                        onRequestUnlock = {
                            triggerBiometricUnlock(
                                context = this@MainActivity,
                                onSuccess = { lockedState.value = false },
                                onFailure = { }
                            )
                        }
                    )
                } else {
                    ValiseApp(
                        identity = identity,
                        fileCrypto = fileCrypto,
                        store = store,
                        syncEngine = syncEngine,
                        discovery = discovery,
                        wifiDirect = wifiDirect,
                        themeMode = themeMode,
                        onThemeModeChange = { next ->
                            themeMode = next
                            prefs.edit().putString("theme_mode", next.key).apply()
                        },
                        sharedUris = incomingShareUris.value,
                        sharedText = incomingShareText.value,
                        onClearShared = {
                            incomingShareUris.value = emptyList()
                            incomingShareText.value = null
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) {
                    incomingShareUris.value = listOf(uri)
                    incomingShareText.value = null
                } else {
                    val txt = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                    if (!txt.isNullOrEmpty()) {
                        incomingShareText.value = txt
                        incomingShareUris.value = emptyList()
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris: List<Uri> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
                }
                if (uris.isNotEmpty()) {
                    incomingShareUris.value = uris
                    incomingShareText.value = null
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        LocalStorageExporter.clearOpenTempCache(this)
        val prefs = getSharedPreferences("valise_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("app_lock_enabled", false)) {
            ThumbnailCache.clear()
            lockedState.value = true
        }
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        permLauncher.launch(perms.toTypedArray())
    }

    override fun onResume() {
        super.onResume()
        discovery.startDiscovery()
        wifiDirect.register()
    }

    override fun onPause() {
        super.onPause()
        discovery.stopDiscovery()
        wifiDirect.unregister()
    }
}

private fun fmtBytes(bytes: Long): String = when {
    bytes <= 0L -> "0 B"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

private fun fmtDate(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(ms))
}

@Composable
private fun iconForItem(item: DriveBrowserItem): Pair<ImageVector, Color> {
    if (item.isDir) return Pair(Icons.Default.Folder, Accent)
    val ext = item.name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "png", "jpg", "jpeg", "webp", "gif", "heic" -> Pair(Icons.Default.Image, OkGreen)
        "mp4", "mkv", "mov", "webm" -> Pair(Icons.Default.VideoFile, WarnAmber)
        "mp3", "flac", "wav", "ogg", "m4a" -> Pair(Icons.Default.AudioFile, WarnAmber)
        "pdf" -> Pair(Icons.Default.PictureAsPdf, DangerRed)
        else -> Pair(Icons.Default.Description, TextSub)
    }
}

private enum class DriveSortField(val key: String, val label: String) {
    NAME("name", "Name"),
    MODIFIED("modified", "Modified"),
    SIZE("size", "Size");

    companion object {
        fun fromKey(k: String?): DriveSortField = entries.firstOrNull { it.key == k } ?: NAME
    }
}

/**
 * Adds FLAG_ACTIVITY_NO_HISTORY so if the user switches away from the system document picker
 * without backing out, tapping the Valise launcher icon later always returns to Valise's Files screen.
 */
private class NoHistoryOpenMultipleDocuments : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
}

private class NoHistoryOpenDocumentTree : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?): Intent =
        super.createIntent(context, input).addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ValiseApp(
    identity: DeviceIdentity,
    fileCrypto: EncryptedFileStore,
    store: VaultStoreApi,
    syncEngine: SyncEngine,
    discovery: LanDiscoveryManager,
    wifiDirect: WifiDirectController,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    sharedUris: List<Uri>,
    sharedText: String?,
    onClearShared: () -> Unit
) {
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val uiPrefs = remember { ctx.getSharedPreferences("valise_prefs", android.content.Context.MODE_PRIVATE) }

    val discoveredPeers by discovery.peers.collectAsState()
    val wfdState by wifiDirect.state.collectAsState()

    // 0 = Files, 1 = Pairing (Settings lives in the top-right sheet)
    var selectedTab by remember { mutableIntStateOf(0) }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var appLockEnabled by remember { mutableStateOf(uiPrefs.getBoolean("app_lock_enabled", false)) }
    var silentWifiSync by remember {
        mutableStateOf(uiPrefs.getBoolean(SilentSyncJobService.PREF_SILENT_WIFI_SYNC, true))
    }
    var trustedWifiCount by remember { mutableIntStateOf(TrustedWifiGuard.trustedNetworkCount(ctx)) }
    var currentPath by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var gridMode by remember { mutableStateOf(uiPrefs.getBoolean("files_grid_mode", false)) }
    var sortField by remember { mutableStateOf(DriveSortField.fromKey(uiPrefs.getString("files_sort_field", "name"))) }
    var sortAsc by remember { mutableStateOf(uiPrefs.getBoolean("files_sort_asc", true)) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var offlineOnly by remember { mutableStateOf(false) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    var driveItems by remember { mutableStateOf<List<DriveBrowserItem>>(emptyList()) }
    var trustedPeers by remember { mutableStateOf<List<TrustedPeer>>(emptyList()) }
    var pendingPairs by remember { mutableStateOf<List<PendingPair>>(emptyList()) }
    var events by remember { mutableStateOf<List<SyncEventRecord>>(emptyList()) }
    var cachedDirPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var totalCatalogFiles by remember { mutableIntStateOf(0) }
    var cachedCount by remember { mutableIntStateOf(0) }
    var cachedBytes by remember { mutableLongStateOf(0L) }
    var pinnedCount by remember { mutableIntStateOf(0) }
    var initialLoaded by remember { mutableStateOf(false) }
    var refreshSeq by remember { mutableIntStateOf(0) }
    var syncing by remember { mutableStateOf(false) }
    var importingLabel by remember { mutableStateOf<String?>(null) }
    var activeTransferJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var progress by remember { mutableStateOf(TransferProgress()) }

    // Sync revision tracking for truthful Green / Orange / Muted header status dot:
    // Orange ONLY when actively syncing OR local files changed since syncing with a paired device.
    var localStateRev by remember { mutableLongStateOf(uiPrefs.getLong("sync_local_rev", 0L)) }
    var lastSyncedAnyPeerRev by remember {
        mutableLongStateOf(
            uiPrefs.getLong("sync_last_any_peer_rev", uiPrefs.getLong("sync_local_rev", 0L))
        )
    }
    var syncStateTick by remember { mutableIntStateOf(0) }
    var lastConnectedAtMs by remember { mutableLongStateOf(uiPrefs.getLong("sync_last_connected_ms", 0L)) }

    fun getPeerSyncedRev(deviceId: String): Long =
        uiPrefs.getLong("sync_peer_rev_$deviceId", -1L)

    fun markLocalMutation() {
        // Only mark pending changes when paired with at least one device
        if (store.listTrustedPeers().isEmpty()) return
        val next = localStateRev + 1L
        localStateRev = next
        uiPrefs.edit().putLong("sync_local_rev", next).apply()
        syncStateTick++
    }

    fun recordTrustedSession(res: SyncResult) {
        if (!res.trusted) return
        val peers = store.listTrustedPeers()
        var targetRev = localStateRev
        // If another peer delivered new data in a 3+ device mesh, bump rev so remaining peers can catch up
        if ((res.filesPulled > 0 || res.filesDeleted > 0) && peers.size > 1) {
            targetRev = localStateRev + 1L
            localStateRev = targetRev
            uiPrefs.edit().putLong("sync_local_rev", targetRev).apply()
        }
        val nowMs = System.currentTimeMillis()
        lastSyncedAnyPeerRev = targetRev
        uiPrefs.edit()
            .putLong("sync_peer_rev_${res.peerId}", targetRev)
            .putLong("sync_last_any_peer_rev", targetRev)
            .putLong("sync_last_connected_ms", nowMs)
            .apply()
        lastConnectedAtMs = nowMs
        if (TrustedWifiGuard.recordCurrentWifiTrusted(ctx)) {
            trustedWifiCount = TrustedWifiGuard.trustedNetworkCount(ctx)
        }
        syncStateTick++
    }

    var activeItemSheet by remember { mutableStateOf<DriveBrowserItem?>(null) }
    var viewingImageIndex by remember { mutableStateOf<Int?>(null) }
    var viewingDocItem by remember { mutableStateOf<DriveBrowserItem?>(null) }
    var pendingDeleteItems by remember { mutableStateOf<List<DriveBrowserItem>>(emptyList()) }
    var renamingItem by remember { mutableStateOf<DriveBrowserItem?>(null) }
    var movingItems by remember { mutableStateOf<List<DriveBrowserItem>>(emptyList()) }
    var showAddSheet by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showManualIp by remember { mutableStateOf(false) }

    // Clear selection when leaving folder or tab
    LaunchedEffect(currentPath, selectedTab) {
        selectedPaths = emptySet()
    }

    // Back gesture clears multi-select first, then navigates up folders naturally
    BackHandler(enabled = selectedTab == 0 && selectedPaths.isNotEmpty()) {
        selectedPaths = emptySet()
    }
    BackHandler(enabled = selectedTab == 0 && selectedPaths.isEmpty() && currentPath.isNotEmpty()) {
        currentPath = currentPath.substringBeforeLast('/', "")
    }

    // Stealth by default! Discoverable broadcasts _valise._tcp + listens on :47747 for 3 minutes.
    var discoverable by remember { mutableStateOf(false) }
    var discoverableSecsLeft by remember { mutableIntStateOf(0) }

    val devModelName = remember { Build.MODEL?.ifBlank { "Android" } ?: "Android" }

    fun refreshUi() {
        val seq = ++refreshSeq
        val pathSnap = currentPath
        val querySnap = if (searchOpen) searchQuery else ""
        scope.launch {
            val snap = withContext(Dispatchers.IO) {
                val items = syncEngine.browseDrive(pathSnap, querySnap)
                val peers = store.listTrustedPeers()
                val pending = store.listPendingPairs()
                val evs = store.listEvents()
                val activeFiles = store.listFiles(DEFAULT_VAULT_ID).filter { !it.deleted && !it.isDirEntry() }
                val dirsWithCached = hashSetOf<String>()
                for (rec in activeFiles) {
                    if (syncEngine.resolveCachedFile(rec.relPath) != null) {
                        var p = rec.relPath.substringBeforeLast('/', "")
                        while (p.isNotEmpty()) {
                            dirsWithCached.add(p)
                            p = p.substringBeforeLast('/', "")
                        }
                    }
                }
                val (cCount, cBytes) = syncEngine.cachedStorageSummary()
                val pCount = store.listPinnedPaths().size
                listOf(items, peers, pending, evs, dirsWithCached, activeFiles.size, cCount, cBytes, pCount)
            }
            if (seq == refreshSeq) {
                @Suppress("UNCHECKED_CAST")
                driveItems = snap[0] as List<DriveBrowserItem>
                @Suppress("UNCHECKED_CAST")
                trustedPeers = snap[1] as List<TrustedPeer>
                @Suppress("UNCHECKED_CAST")
                pendingPairs = snap[2] as List<PendingPair>
                @Suppress("UNCHECKED_CAST")
                events = snap[3] as List<SyncEventRecord>
                @Suppress("UNCHECKED_CAST")
                cachedDirPaths = snap[4] as Set<String>
                totalCatalogFiles = snap[5] as Int
                cachedCount = snap[6] as Int
                cachedBytes = snap[7] as Long
                pinnedCount = snap[8] as Int
                initialLoaded = true
            }
        }
    }

    // Keep TCP :47747 listener active while Valise is open in the foreground
    // so already-paired devices can sync even when Stealth Mode (no mDNS broadcast) is active.
    DisposableEffect(Unit) {
        InboundSyncServer.setForegroundActive(ctx, true) { res ->
            scope.launch(Dispatchers.Main) {
                if (res != null && res.trusted) {
                    recordTrustedSession(res)
                }
                refreshUi()
            }
        }
        onDispose {
            InboundSyncServer.setForegroundActive(ctx, false)
        }
    }

    // Discoverable on Wi-Fi controls ONLY mDNS advertisement (Stealth by default!) + 3-minute auto-expiry.
    DisposableEffect(discoverable) {
        val job = if (discoverable) {
            discoverableSecsLeft = 180
            discovery.registerService(devModelName, DEFAULT_SYNC_PORT)
            scope.launch {
                val deadlineMs = System.currentTimeMillis() + 180_000L
                while (isActive) {
                    val rem = ((deadlineMs - System.currentTimeMillis() + 999L) / 1000L).toInt().coerceAtLeast(0)
                    discoverableSecsLeft = rem
                    if (rem <= 0) break
                    delay(1000)
                }
                if (isActive) discoverable = false
            }
        } else {
            discoverableSecsLeft = 0
            discovery.unregisterService()
            null
        }
        onDispose {
            discovery.unregisterService()
            job?.cancel()
        }
    }

    fun showToast(msg: String) {
        scope.launch { snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short) }
    }

    fun cancelActiveTransfer() {
        activeTransferJob?.cancel()
        activeTransferJob = null
        SyncEngine.cancelActiveTransfer()
        syncing = false
        importingLabel = null
        progress = TransferProgress()
        refreshUi()
        showToast("Transfer cancelled")
    }

    // Collect ALL reachable trusted endpoints (deduplicated: live LAN mDNS -> Wi-Fi Direct -> saved lastAddr)
    fun collectReachableTrustedEndpoints(peers: List<TrustedPeer> = trustedPeers): List<Triple<String?, String, Int>> {
        val trustedIds = peers.map { it.deviceId }.toSet()
        val seenIds = linkedSetOf<String>()
        val seenHosts = linkedSetOf<String>()
        val out = mutableListOf<Triple<String?, String, Int>>()

        for (d in discoveredPeers) {
            if (d.deviceId in trustedIds && seenIds.add(d.deviceId)) {
                seenHosts.add("${d.host}:${d.port}")
                out.add(Triple(d.deviceId, d.host, d.port))
            }
        }
        if (wfdState.connected && !wfdState.groupOwnerIp.isNullOrBlank()) {
            val h = wfdState.groupOwnerIp!!
            if (seenHosts.add("$h:$DEFAULT_SYNC_PORT")) {
                out.add(Triple(null, h, DEFAULT_SYNC_PORT))
            }
        }
        for (tp in peers) {
            if (tp.deviceId in seenIds) continue
            val host = tp.lastAddr?.substringBefore(":")?.removePrefix("/")?.trim().orEmpty()
            if (host.isNotBlank() && host != "unknown" && seenHosts.add("$host:$DEFAULT_SYNC_PORT")) {
                seenIds.add(tp.deviceId)
                out.add(Triple(tp.deviceId, host, DEFAULT_SYNC_PORT))
            }
        }
        return out
    }

    fun isNetworkUnreachableError(err: Throwable?): Boolean {
        if (err == null) return true
        if (err is java.net.ConnectException ||
            err is java.net.NoRouteToHostException ||
            err is java.net.UnknownHostException
        ) return true
        val msg = err.message?.lowercase().orEmpty()
        return msg.contains("failed to connect") ||
            msg.contains("connect timed out") ||
            msg.contains("connection refused") ||
            msg.contains("network is unreachable") ||
            msg.contains("host is unreachable")
    }

    fun syncAllReachable(silent: Boolean = false) {
        val endpoints = collectReachableTrustedEndpoints()
        if (endpoints.isEmpty()) {
            if (!silent) showToast("No paired device reachable on Wi-Fi")
            return
        }
        if (syncing) return
        syncing = true
        activeTransferJob = scope.launch {
            var totalPulled = 0
            var totalPushed = 0
            var syncedDevices = 0
            var failedDevices = 0
            var lastPeerName = ""
            var lastError: Throwable? = null
            var fanOutNeeded = false
            val reachedEndpoints = mutableListOf<Triple<String?, String, Int>>()

            for (ep in endpoints) {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        syncEngine.syncWithPeer(
                            host = ep.second,
                            port = ep.third,
                            trustPeerNow = false,
                            selectiveCatalogOnly = true
                        ) { p -> progress = p }
                    }
                }
                res.onSuccess { r ->
                    if (r.trusted) {
                        syncedDevices++
                        lastPeerName = r.peerName
                        totalPulled += r.filesPulled
                        totalPushed += r.filesPushed
                        if ((r.filesPulled > 0 || r.filesDeleted > 0) && reachedEndpoints.isNotEmpty()) {
                            fanOutNeeded = true
                        }
                        reachedEndpoints.add(Triple(r.peerId, ep.second, ep.third))
                        recordTrustedSession(r)
                    }
                }.onFailure { err ->
                    failedDevices++
                    lastError = err
                }
            }

            // 3-device mesh convergence: if a later peer delivered new files, propagate back to earlier reachable peers in one pull
            if (fanOutNeeded && reachedEndpoints.size > 1) {
                for (ep in reachedEndpoints.dropLast(1)) {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            syncEngine.syncWithPeer(
                                host = ep.second,
                                port = ep.third,
                                trustPeerNow = false,
                                selectiveCatalogOnly = true
                            ) { p -> progress = p }
                        }
                    }
                    res.onSuccess { r ->
                        if (r.trusted) {
                            totalPushed += r.filesPushed
                            lastSyncedAnyPeerRev = localStateRev
                            uiPrefs.edit()
                                .putLong("sync_peer_rev_${r.peerId}", localStateRev)
                                .putLong("sync_last_any_peer_rev", localStateRev)
                                .apply()
                            lastConnectedAtMs = System.currentTimeMillis()
                            syncStateTick++
                        }
                    }
                }
            }

            progress = TransferProgress()
            syncing = false
            refreshUi()

            if (!silent) {
                when {
                    syncedDevices == 0 -> {
                        val err = lastError
                        if (isNetworkUnreachableError(err)) {
                            showToast("Couldn't reach paired devices on Wi-Fi")
                        } else {
                            val detail = err?.message?.takeIf { it.isNotBlank() } ?: err?.javaClass?.simpleName ?: "Unknown error"
                            showToast("Sync error: $detail")
                        }
                    }
                    failedDevices > 0 -> showToast("Synced $syncedDevices/${endpoints.size} devices ($failedDevices unreachable)")
                    totalPulled > 0 || totalPushed > 0 -> {
                        val target = if (syncedDevices == 1) lastPeerName else "$syncedDevices devices"
                        showToast("Synced with $target ($totalPulled received, $totalPushed sent)")
                    }
                    else -> {
                        val target = if (syncedDevices == 1) lastPeerName else "all $syncedDevices devices"
                        showToast("Up to date with $target")
                    }
                }
            }
        }
    }

    fun runCatalogSync(host: String, port: Int, trustNow: Boolean = false, silent: Boolean = false) {
        if (syncing) return
        syncing = true
        activeTransferJob = scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    syncEngine.syncWithPeer(
                        host = host,
                        port = port,
                        trustPeerNow = trustNow,
                        selectiveCatalogOnly = true
                    ) { p -> progress = p }
                }
            }
            progress = TransferProgress()
            syncing = false
            var shouldFanOut = false
            res.onSuccess { r ->
                if (r.trusted) {
                    recordTrustedSession(r)
                    if ((r.filesPulled > 0 || r.filesDeleted > 0) && store.listTrustedPeers().size > 1) {
                        shouldFanOut = true
                    }
                }
            }
            refreshUi()
            res.onSuccess { r ->
                if (!r.trusted) {
                    showToast("Confirm code ${r.sasCode} on ${r.peerName}")
                } else if (!silent) {
                    val verb = if (trustNow) "Paired & synced" else "Synced"
                    val summary = when {
                        r.filesPulled > 0 || r.filesPushed > 0 ->
                            "$verb with ${r.peerName} (${r.filesPulled} received, ${r.filesPushed} sent)"
                        else -> if (trustNow) "Paired & up to date with ${r.peerName}" else "Up to date with ${r.peerName}"
                    }
                    showToast(summary)
                }
            }.onFailure { err ->
                if (!silent) {
                    if (isNetworkUnreachableError(err)) {
                        showToast("Couldn't reach device on Wi-Fi")
                    } else {
                        showToast("Sync error: ${err.message ?: err.javaClass.simpleName}")
                    }
                }
            }
            if (shouldFanOut) {
                syncAllReachable(silent = true)
            }
        }
    }

    // Non-blocking startup: migrate legacy mirrored files off Main thread, load catalog, then auto-sync
    LaunchedEffect(Unit) {
        val hasPeers = withContext(Dispatchers.IO) {
            syncEngine.migrateLegacyMirroredFilesToBlobs()
            store.listTrustedPeers().isNotEmpty()
        }
        refreshUi()
        if (hasPeers) {
            val peers = withContext(Dispatchers.IO) { store.listTrustedPeers() }
            trustedPeers = peers
            syncAllReachable(silent = true)
        }
    }

    // Reconcile native silent periodic Wi-Fi JobScheduler whenever pairing or setting changes
    LaunchedEffect(silentWifiSync, trustedPeers) {
        SilentSyncJobService.reconcileSchedule(ctx, silentWifiSync, trustedPeers.isNotEmpty())
        trustedWifiCount = TrustedWifiGuard.trustedNetworkCount(ctx)
    }

    // Automatically refresh catalog when any trusted peer appears on LAN and hasn't caught up yet
    LaunchedEffect(discoveredPeers, trustedPeers) {
        val trustedIds = trustedPeers.map { it.deviceId }.toSet()
        val needsSync = discoveredPeers.any { peer ->
            peer.deviceId in trustedIds && getPeerSyncedRev(peer.deviceId) < localStateRev
        }
        if (needsSync && !syncing) {
            syncAllReachable(silent = true)
        }
    }

    fun ensureFileCachedThen(item: DriveBrowserItem, action: (File) -> Unit) {
        val localFile = syncEngine.resolveCachedFile(item.relPath)
        if (localFile != null && localFile.isFile) {
            action(localFile)
            return
        }
        val endpoints = collectReachableTrustedEndpoints()
        if (endpoints.isEmpty()) {
            showToast("Connect to home Wi-Fi or Direct Connect to download ${item.name}")
            return
        }
        if (syncing) return
        syncing = true
        activeTransferJob = scope.launch {
            var lastErr: String? = null
            var downloaded: File? = null
            for (ep in endpoints) {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        syncEngine.syncWithPeer(
                            host = ep.second,
                            port = ep.third,
                            trustPeerNow = false,
                            selectiveCatalogOnly = true,
                            onlyRelPath = item.relPath
                        ) { p -> progress = p }
                    }
                }
                res.onSuccess { r ->
                    if (r.trusted) lastConnectedAtMs = System.currentTimeMillis()
                    val candidate = syncEngine.resolveCachedFile(item.relPath)
                    if (candidate != null && candidate.isFile) {
                        downloaded = candidate
                    }
                }.onFailure { err ->
                    lastErr = err.message
                }
                if (downloaded != null) break
            }
            progress = TransferProgress()
            syncing = false
            refreshUi()
            val ready = downloaded
            if (ready != null) action(ready)
            else showToast(if (lastErr != null) "Download failed: $lastErr" else "File unavailable on reachable devices")
        }
    }

    // Native Android multi-file picker for "+ Add files" (auto-dismissed if user switches apps)
    val filePicker = rememberLauncherForActivityResult(
        NoHistoryOpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        activeTransferJob = scope.launch {
            val destRel = currentPath
            importingLabel = if (uris.size == 1) "Adding file…" else "Adding 1 / ${uris.size} files…"
            val count = try {
                withContext(Dispatchers.IO) {
                    var added = 0
                    for ((idx, uri) in uris.withIndex()) {
                        if (!isActive) break
                        withContext(Dispatchers.Main) {
                            importingLabel = if (uris.size == 1) "Adding file…" else "Adding ${idx + 1} / ${uris.size} files…"
                        }
                        runCatching {
                            LocalStorageExporter.importContentUri(ctx, uri, destRel, syncEngine)
                            added++
                        }
                    }
                    added
                }
            } finally {
                importingLabel = null
            }
            refreshUi()
            if (count > 0 && isActive) {
                markLocalMutation()
                showToast("Added $count ${if (count == 1) "file" else "files"}")
                syncAllReachable(silent = true)
            }
        }
    }

    // Native Android folder picker for "+ Add folder" (auto-dismissed if user switches apps)
    val folderPicker = rememberLauncherForActivityResult(
        NoHistoryOpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        activeTransferJob = scope.launch {
            val destRel = currentPath
            importingLabel = "Adding folder…"
            val res = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        LocalStorageExporter.importFolderTreeUri(ctx, treeUri, destRel, syncEngine)
                    }
                }
            } finally {
                importingLabel = null
            }
            refreshUi()
            if (!isActive) return@launch
            res.onSuccess { (name, count) ->
                markLocalMutation()
                val summary = if (count > 0) {
                    "Added folder $name ($count ${if (count == 1) "file" else "files"})"
                } else {
                    "Added folder $name"
                }
                showToast(summary)
                syncAllReachable(silent = true)
            }.onFailure { err ->
                showToast("Couldn't add folder: ${err.message}")
            }
        }
    }

    LaunchedEffect(currentPath, searchQuery, searchOpen) {
        refreshUi()
    }

    Scaffold(
        containerColor = BgDark,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (selectedTab == 0 && selectedPaths.isEmpty()) {
                FloatingActionButton(
                    onClick = { showAddSheet = true },
                    containerColor = Accent,
                    contentColor = ValiseColors.OnGold,
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add")
                }
            }
        },
        bottomBar = {
            ValiseBottomDock(
                selectedTab = selectedTab,
                hasPendingPairs = pendingPairs.isNotEmpty(),
                onSelect = { tab ->
                    selectedTab = tab
                    refreshUi()
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Live transfer / upload strip with 1-tap Cancel (never blocks UI)
            val activeLabel = importingLabel ?: if (progress.active) progress.currentFile.ifBlank { "Syncing…" } else null
            if (activeLabel != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SurfaceAlt)
                        .padding(horizontal = 16.dp, vertical = 7.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            activeLabel,
                            fontSize = 12.sp,
                            color = TextMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        if (importingLabel == null && progress.speedBps > 0L) {
                            Text(
                                "${fmtBytes(progress.speedBps)}/s",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Accent
                            )
                        }
                        Text(
                            text = "Cancel",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { cancelActiveTransfer() }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    if (importingLabel == null && progress.bytesTotal > 0L) {
                        val frac = (progress.bytesDone.toFloat() / progress.bytesTotal.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                            color = Accent,
                            trackColor = BgDark
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(2.5.dp).clip(RoundedCornerShape(2.dp)),
                            color = Accent,
                            trackColor = Accent.copy(alpha = 0.16f)
                        )
                    }
                }
            } else if (syncing) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.5.dp),
                    color = Accent,
                    trackColor = Accent.copy(alpha = 0.16f)
                )
            }

            when (selectedTab) {
                // =============================================================
                // TAB 0: FILES (PROTON DRIVE × VALISE BROWSER)
                // =============================================================
                0 -> {
                    val displayedItems = remember(driveItems, offlineOnly, cachedDirPaths, sortField, sortAsc) {
                        val filtered = if (offlineOnly) {
                            driveItems.filter { item ->
                                if (item.isDir) {
                                    item.isPinned || item.isCached || item.relPath in cachedDirPaths
                                } else {
                                    item.isCached || item.isPinned
                                }
                            }
                        } else {
                            driveItems
                        }
                        val baseComp: Comparator<DriveBrowserItem> = when (sortField) {
                            DriveSortField.NAME -> compareBy { it.name.lowercase() }
                            DriveSortField.MODIFIED -> compareBy { it.mtimeMs }
                            DriveSortField.SIZE -> compareBy { it.size }
                        }
                        val orderedComp = if (sortAsc) baseComp else baseComp.reversed()
                        filtered.sortedWith(compareByDescending<DriveBrowserItem> { it.isDir }.then(orderedComp))
                    }

                    fun openDriveItem(item: DriveBrowserItem) {
                        if (item.isDir) {
                            currentPath = item.relPath
                            searchOpen = false
                            searchQuery = ""
                        } else if (isImageFileName(item.name)) {
                            val imgs = displayedItems.filter { !it.isDir && isImageFileName(it.name) }
                            val idx = imgs.indexOfFirst { it.relPath == item.relPath }.coerceAtLeast(0)
                            viewingImageIndex = idx
                        } else if (isPdfFileName(item.name) || isTextFileName(item.name)) {
                            viewingDocItem = item
                        } else {
                            ensureFileCachedThen(item) { file ->
                                runCatching { LocalStorageExporter.openCachedFile(ctx, file, item.name, fileCrypto) }
                                    .onFailure { showToast("No app found to open ${item.name}") }
                            }
                        }
                    }

                    fun toggleSelect(relPath: String) {
                        selectedPaths = if (relPath in selectedPaths) selectedPaths - relPath else selectedPaths + relPath
                    }

                    // Top Bar: Contextual Multi-Select Bar OR Clean Editorial Files Header
                    if (selectedPaths.isNotEmpty()) {
                        val selectedItems = displayedItems.filter { it.relPath in selectedPaths }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(ValiseColors.GoldWash)
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = { selectedPaths = emptySet() }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear selection", tint = TextMain)
                            }
                            Text(
                                "${selectedPaths.size} selected",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = TextMain,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = {
                                selectedPaths = if (selectedPaths.size == displayedItems.size) {
                                    emptySet()
                                } else {
                                    displayedItems.map { it.relPath }.toSet()
                                }
                            }) {
                                Icon(Icons.Default.SelectAll, contentDescription = "Select all", tint = Accent)
                            }
                            IconButton(onClick = {
                                selectedItems.forEach { store.setPinned(it.relPath, true) }
                                selectedPaths = emptySet()
                                refreshUi()
                                showToast("Keeping ${selectedItems.size} on this device")
                                syncAllReachable(silent = true)
                            }) {
                                Icon(Icons.Default.OfflinePin, contentDescription = "Keep on device", tint = OkGreen)
                            }
                            IconButton(onClick = {
                                movingItems = selectedItems
                                selectedPaths = emptySet()
                            }) {
                                Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = "Move", tint = TextMain)
                            }
                            if (selectedItems.any { !it.isDir }) {
                                IconButton(onClick = {
                                    val filesToExport = selectedItems
                                        .filter { !it.isDir }
                                        .mapNotNull { item -> syncEngine.resolveCachedFile(item.relPath)?.let { item to it } }
                                    selectedPaths = emptySet()
                                    if (filesToExport.isEmpty()) {
                                        showToast("Open or pin files first to cache before storing locally")
                                    } else {
                                        scope.launch {
                                            val exported = withContext(Dispatchers.IO) {
                                                var n = 0
                                                for ((it, blob) in filesToExport) {
                                                    runCatching {
                                                        LocalStorageExporter.storeLocally(ctx, blob, it.relPath, fileCrypto)
                                                        n++
                                                    }
                                                }
                                                n
                                            }
                                            showToast("Saved $exported ${if (exported == 1) "file" else "files"} to Downloads/Valise")
                                        }
                                    }
                                }) {
                                    Icon(Icons.Default.Download, contentDescription = "Store locally", tint = Accent)
                                }
                            }
                            IconButton(onClick = {
                                pendingDeleteItems = selectedItems
                                selectedPaths = emptySet()
                            }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = DangerRed)
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (currentPath.isNotEmpty()) {
                                IconButton(
                                    onClick = {
                                        currentPath = currentPath.substringBeforeLast('/', "")
                                    }
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextMain)
                                }
                            }
                            if (searchOpen) {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    placeholder = { Text("Search files", fontSize = 14.sp) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp)
                                )
                                IconButton(onClick = { searchOpen = false; searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Close search", tint = TextSub)
                                }
                            } else {
                                // Live 3-state connection & sync health dot (Green / Orange / Muted):
                                // - No paired devices: always calm muted grey (never orange)
                                // - Paired & not connected: muted grey unless local files changed since last sync
                                // - Orange ONLY when actively syncing or local files changed & haven't synced yet
                                // - Green when connected / recently synced and up to date
                                val trustedIdSet = remember(trustedPeers) { trustedPeers.map { it.deviceId }.toSet() }
                                val anyPeerLive = discoveredPeers.any { it.deviceId in trustedIdSet } ||
                                    (wfdState.connected && !wfdState.groupOwnerIp.isNullOrBlank())
                                val recentlySynced = lastConnectedAtMs > 0L &&
                                    (System.currentTimeMillis() - lastConnectedAtMs) < 15 * 60_000L
                                val hasUnsyncedLocalChanges = remember(trustedPeers, localStateRev, lastSyncedAnyPeerRev, syncStateTick) {
                                    trustedPeers.isNotEmpty() && localStateRev > lastSyncedAnyPeerRev
                                }
                                val dotIsOrange = syncing || hasUnsyncedLocalChanges
                                val dotIsGreen = !dotIsOrange && trustedPeers.isNotEmpty() && (anyPeerLive || recentlySynced)
                                val dotColor = when {
                                    dotIsOrange -> ValiseColors.Amber
                                    dotIsGreen -> OkGreen
                                    else -> TextSub.copy(alpha = 0.45f)
                                }
                                val pulseAlpha = if (syncing) {
                                    val inf = rememberInfiniteTransition(label = "SyncDotPulse")
                                    inf.animateFloat(
                                        initialValue = 0.35f,
                                        targetValue = 1.0f,
                                        animationSpec = infiniteRepeatable(
                                            animation = tween(700),
                                            repeatMode = RepeatMode.Reverse
                                        ),
                                        label = "SyncDotAlpha"
                                    ).value
                                } else 1f

                                if (currentPath.isEmpty()) {
                                    Image(
                                        painter = painterResource(id = R.drawable.ic_valise_mark),
                                        contentDescription = "Valise",
                                        modifier = Modifier.size(26.dp)
                                    )
                                    Spacer(Modifier.width(10.dp))
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = if (currentPath.isEmpty()) "Files" else currentPath.substringAfterLast('/'),
                                            fontSize = 25.sp,
                                            letterSpacing = (-0.5).sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = TextMain,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (currentPath.isEmpty()) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(CircleShape)
                                                    .clickable {
                                                        when {
                                                            syncing -> showToast("Syncing with your devices…")
                                                            trustedPeers.isEmpty() ->
                                                                showToast("No paired devices — open Pairing to connect")
                                                            hasUnsyncedLocalChanges && collectReachableTrustedEndpoints().isNotEmpty() ->
                                                                syncAllReachable(silent = false)
                                                            hasUnsyncedLocalChanges ->
                                                                showToast("Unsynced changes — waiting for a paired device")
                                                            dotIsGreen ->
                                                                showToast("Connected & in sync (${trustedPeers.size} ${if (trustedPeers.size == 1) "device" else "devices"})")
                                                            else ->
                                                                showToast("Up to date · No paired devices nearby")
                                                        }
                                                    }
                                                    .padding(6.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(9.dp)
                                                        .alpha(pulseAlpha)
                                                        .clip(CircleShape)
                                                        .background(dotColor)
                                                )
                                            }
                                        }
                                    }
                                    if (currentPath.isNotEmpty()) {
                                        Text(
                                            "Files / ${currentPath.replace("/", " / ")}",
                                            fontSize = 11.sp,
                                            color = TextSub,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (driveItems.isNotEmpty() || gridMode) {
                                    IconButton(
                                        onClick = {
                                            gridMode = !gridMode
                                            uiPrefs.edit().putBoolean("files_grid_mode", gridMode).apply()
                                        }
                                    ) {
                                        Icon(
                                            imageVector = if (gridMode) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                                            contentDescription = if (gridMode) "List view" else "Grid view",
                                            tint = TextSub,
                                            modifier = Modifier.size(21.dp)
                                        )
                                    }
                                }
                                IconButton(onClick = { searchOpen = true }) {
                                    Icon(Icons.Default.Search, contentDescription = "Search", tint = TextSub)
                                }
                                IconButton(onClick = { showSettingsSheet = true }) {
                                    Icon(
                                        Icons.Rounded.Settings,
                                        contentDescription = "Settings",
                                        tint = TextSub,
                                        modifier = Modifier.size(21.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Minimal borderless Sort / Offline sub-bar (shown only when vault has content or filter is active)
                    if ((driveItems.isNotEmpty() || offlineOnly) && selectedPaths.isEmpty() && !searchOpen) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { sortMenuOpen = true }
                                        .padding(horizontal = 4.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Sort,
                                        contentDescription = "Sort",
                                        tint = Accent,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        "${sortField.label} ${if (sortAsc) "↑" else "↓"}",
                                        color = TextSub,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                DropdownMenu(
                                    expanded = sortMenuOpen,
                                    onDismissRequest = { sortMenuOpen = false },
                                    containerColor = SurfaceDark
                                ) {
                                    DriveSortField.entries.forEach { field ->
                                        val active = sortField == field
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    "${field.label}${if (active) (if (sortAsc) " ↑" else " ↓") else ""}",
                                                    color = if (active) Accent else TextMain,
                                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                if (sortField == field) {
                                                    sortAsc = !sortAsc
                                                } else {
                                                    sortField = field
                                                    sortAsc = field == DriveSortField.NAME
                                                }
                                                uiPrefs.edit()
                                                    .putString("files_sort_field", sortField.key)
                                                    .putBoolean("files_sort_asc", sortAsc)
                                                    .apply()
                                                sortMenuOpen = false
                                            }
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.weight(1f))

                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (offlineOnly) ValiseColors.GoldWash else Color.Transparent)
                                    .clickable { offlineOnly = !offlineOnly }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    Icons.Default.OfflinePin,
                                    contentDescription = null,
                                    tint = if (offlineOnly) Accent else TextSub.copy(alpha = 0.7f),
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    if (offlineOnly) "On this phone" else "All files",
                                    color = if (offlineOnly) Accent else TextSub,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (offlineOnly) FontWeight.SemiBold else FontWeight.Normal
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = Hairline, thickness = 0.6.dp)

                    // Pull-to-refresh with custom champagne-gold indicator on OLED / Washi surface
                    val pullState = rememberPullToRefreshState()
                    PullToRefreshBox(
                        state = pullState,
                        isRefreshing = syncing,
                        onRefresh = { syncAllReachable(silent = false) },
                        indicator = {
                            PullToRefreshDefaults.Indicator(
                                state = pullState,
                                isRefreshing = syncing,
                                containerColor = SurfaceAlt,
                                color = Accent,
                                modifier = Modifier.align(Alignment.TopCenter)
                            )
                        },
                        modifier = Modifier.fillMaxSize()
                    ) {
                        if (displayedItems.isEmpty()) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(32.dp)
                            ) {
                                item {
                                    Box(
                                        modifier = Modifier.fillParentMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            if (!initialLoaded || syncing) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(28.dp),
                                                    strokeWidth = 2.5.dp,
                                                    color = Accent
                                                )
                                            } else {
                                                Image(
                                                    painter = painterResource(id = R.drawable.ic_valise_mark),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(44.dp).alpha(0.75f)
                                                )
                                            }
                                            Text(
                                                when {
                                                    !initialLoaded -> "Opening your vault…"
                                                    syncing -> "Syncing your vault…"
                                                    searchQuery.isNotBlank() -> "No matching files"
                                                    offlineOnly -> "No files kept on this phone here"
                                                    trustedPeers.isEmpty() -> "Pair your computer or server"
                                                    else -> "Your vault is empty"
                                                },
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = TextMain
                                            )
                                            Text(
                                                when {
                                                    !initialLoaded -> "Unlocking encrypted catalog"
                                                    syncing -> "Fetching file catalog over Wi-Fi"
                                                    offlineOnly -> "Tap All files or turn on Keep on device."
                                                    trustedPeers.isEmpty() -> "Open Pairing to connect on Wi-Fi or Direct Connect."
                                                    else -> "Pull down to sync, or tap + to add files and folders."
                                                },
                                                fontSize = 13.sp,
                                                color = TextSub
                                            )
                                            if (initialLoaded && !syncing && trustedPeers.isEmpty() && !offlineOnly) {
                                                Spacer(Modifier.height(6.dp))
                                                Button(onClick = { selectedTab = 1 }) { Text("Go to Pairing") }
                                            }
                                        }
                                    }
                                }
                            }
                        } else if (gridMode) {
                            // 2-Column Visual Grid View with RAM-Only Image Thumbnails
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 92.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                gridItems(displayedItems, key = { it.relPath }) { item ->
                                    val (icon, tint) = iconForItem(item)
                                    val selected = item.relPath in selectedPaths
                                    val isImg = !item.isDir && isImageFileName(item.name)
                                    val thumbFile = if (isImg && item.isCached) syncEngine.resolveCachedFile(item.relPath) else null
                                    val thumb = if (isImg) {
                                        rememberEncryptedThumbnail(
                                            file = thumbFile,
                                            fileCrypto = fileCrypto,
                                            isCached = item.isCached,
                                            targetPx = 360
                                        )
                                    } else null

                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(if (selected) ValiseColors.GoldWash else SurfaceDark)
                                            .border(
                                                width = if (selected) 1.5.dp else 1.dp,
                                                color = if (selected) Accent else Hairline,
                                                shape = RoundedCornerShape(14.dp)
                                            )
                                            .combinedClickable(
                                                onClick = {
                                                    if (selectedPaths.isNotEmpty()) toggleSelect(item.relPath)
                                                    else openDriveItem(item)
                                                },
                                                onLongClick = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    toggleSelect(item.relPath)
                                                }
                                            )
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(118.dp)
                                                .background(tint.copy(alpha = 0.10f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (thumb != null) {
                                                Image(
                                                    bitmap = thumb.asImageBitmap(),
                                                    contentDescription = item.name,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(
                                                    icon,
                                                    contentDescription = null,
                                                    tint = tint,
                                                    modifier = Modifier.size(38.dp)
                                                )
                                            }
                                            if (selected) {
                                                Icon(
                                                    Icons.Default.CheckCircle,
                                                    contentDescription = "Selected",
                                                    tint = Accent,
                                                    modifier = Modifier
                                                        .align(Alignment.TopStart)
                                                        .padding(8.dp)
                                                        .size(22.dp)
                                                        .clip(CircleShape)
                                                        .background(ValiseColors.Bg)
                                                )
                                            }
                                            if (item.isPinned) {
                                                Icon(
                                                    Icons.Default.OfflinePin,
                                                    contentDescription = "Kept on device",
                                                    tint = OkGreen,
                                                    modifier = Modifier
                                                        .align(Alignment.TopEnd)
                                                        .padding(8.dp)
                                                        .size(18.dp)
                                                        .clip(CircleShape)
                                                        .background(ValiseColors.Bg.copy(alpha = 0.78f))
                                                        .padding(1.dp)
                                                )
                                            }
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 10.dp, end = 2.dp, top = 8.dp, bottom = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    item.name,
                                                    fontSize = 13.sp,
                                                    fontWeight = if (item.isDir) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = TextMain,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    if (item.isDir) "${item.itemCount} ${if (item.itemCount == 1) "item" else "items"}"
                                                    else fmtBytes(item.size),
                                                    fontSize = 11.sp,
                                                    color = TextSub,
                                                    maxLines = 1
                                                )
                                            }
                                            IconButton(
                                                onClick = { activeItemSheet = item },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.MoreVert,
                                                    contentDescription = "Options",
                                                    tint = TextSub,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            // Clean List View with RAM-Only Image Thumbnails & Long-Press Multi-Select
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 84.dp)
                            ) {
                                items(displayedItems, key = { it.relPath }) { item ->
                                    val (icon, tint) = iconForItem(item)
                                    val selected = item.relPath in selectedPaths
                                    val isImg = !item.isDir && isImageFileName(item.name)
                                    val thumbFile = if (isImg && item.isCached) syncEngine.resolveCachedFile(item.relPath) else null
                                    val thumb = if (isImg) {
                                        rememberEncryptedThumbnail(
                                            file = thumbFile,
                                            fileCrypto = fileCrypto,
                                            isCached = item.isCached,
                                            targetPx = 140
                                        )
                                    } else null

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .background(if (selected) ValiseColors.GoldWash else Color.Transparent)
                                            .combinedClickable(
                                                onClick = {
                                                    if (selectedPaths.isNotEmpty()) toggleSelect(item.relPath)
                                                    else openDriveItem(item)
                                                },
                                                onLongClick = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    toggleSelect(item.relPath)
                                                }
                                            )
                                            .padding(horizontal = 16.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(RoundedCornerShape(11.dp))
                                                .background(if (selected) Accent else tint.copy(alpha = 0.14f))
                                                .border(
                                                    width = if (thumb != null || selected) 1.dp else 0.dp,
                                                    color = if (selected) Accent else Hairline,
                                                    shape = RoundedCornerShape(11.dp)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (selected) {
                                                Icon(
                                                    Icons.Default.CheckCircle,
                                                    contentDescription = "Selected",
                                                    tint = ValiseColors.OnGold,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            } else if (thumb != null) {
                                                Image(
                                                    bitmap = thumb.asImageBitmap(),
                                                    contentDescription = item.name,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
                                            }
                                        }

                                        Spacer(Modifier.width(14.dp))

                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                item.name,
                                                fontSize = 15.sp,
                                                fontWeight = if (item.isDir) FontWeight.Medium else FontWeight.Normal,
                                                color = TextMain,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(Modifier.height(2.dp))
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                val meta = if (item.isDir) {
                                                    "${item.itemCount} ${if (item.itemCount == 1) "item" else "items"}"
                                                } else {
                                                    listOf(fmtBytes(item.size), fmtDate(item.mtimeMs))
                                                        .filter { it.isNotEmpty() }
                                                        .joinToString(" • ")
                                                }
                                                Text(meta, fontSize = 12.sp, color = TextSub)
                                                if (item.isPinned) {
                                                    Icon(
                                                        Icons.Default.OfflinePin,
                                                        contentDescription = "Kept on device",
                                                        tint = OkGreen,
                                                        modifier = Modifier.size(14.dp)
                                                    )
                                                } else if (item.isCached && !item.isDir) {
                                                    Icon(
                                                        Icons.Default.CheckCircle,
                                                        contentDescription = "Cached",
                                                        tint = TextSub,
                                                        modifier = Modifier.size(13.dp)
                                                    )
                                                } else if (!item.isDir) {
                                                    Icon(
                                                        Icons.Default.CloudQueue,
                                                        contentDescription = "On device/server",
                                                        tint = TextSub.copy(alpha = 0.6f),
                                                        modifier = Modifier.size(13.dp)
                                                    )
                                                }
                                            }
                                        }

                                        if (selectedPaths.isEmpty()) {
                                            IconButton(onClick = { activeItemSheet = item }) {
                                                Icon(Icons.Default.MoreVert, contentDescription = "Options", tint = TextSub)
                                            }
                                        }
                                    }
                                    HorizontalDivider(
                                        modifier = Modifier.padding(start = 74.dp, end = 16.dp),
                                        color = Hairline.copy(alpha = 0.55f),
                                        thickness = 0.5.dp
                                    )
                                }
                            }
                        }
                    }
                }

                // =============================================================
                // TAB 1: PAIRING (CONSOLIDATED HOME WI-FI + DIRECT CONNECT)
                // =============================================================
                1 -> {
                    var manualIp by remember { mutableStateOf("") }
                    val trustedIds = trustedPeers.map { it.deviceId }.toSet()

                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        contentPadding = PaddingValues(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Pairing",
                                    fontSize = 25.sp,
                                    letterSpacing = (-0.5).sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextMain,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { showSettingsSheet = true }) {
                                    Icon(
                                        Icons.Rounded.Settings,
                                        contentDescription = "Settings",
                                        tint = TextSub,
                                        modifier = Modifier.size(21.dp)
                                    )
                                }
                            }
                        }

                        // Incoming 1-tap approval requests (urgent top banner — syncs immediately on Allow!)
                        items(pendingPairs) { p ->
                            CleanCard(borderColor = Accent) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Allow ${p.deviceName}?", fontWeight = FontWeight.SemiBold, color = TextMain)
                                    Text("Verification code: ${p.sasCode}", fontFamily = FontFamily.Monospace, color = Accent, fontSize = 13.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            store.approvePendingPair(p.deviceId)
                                            discoverable = false
                                            refreshUi()
                                            val live = discoveredPeers.firstOrNull { it.deviceId == p.deviceId }
                                            if (live != null) {
                                                runCatalogSync(live.host, live.port, trustNow = false, silent = false)
                                            } else {
                                                val host = p.remoteAddr.substringBefore(":").removePrefix("/").trim()
                                                if (host.isNotBlank() && host != "unknown") {
                                                    runCatalogSync(host, DEFAULT_SYNC_PORT, trustNow = false, silent = false)
                                                } else {
                                                    syncAllReachable(silent = false)
                                                }
                                            }
                                        }) { Text("Allow") }
                                        OutlinedButton(onClick = {
                                            store.rejectPendingPair(p.deviceId)
                                            refreshUi()
                                        }) { Text("Decline") }
                                    }
                                }
                            }
                        }

                        // HERO CARD: Paired Devices (elevated, champagne-gold highlight at top of Pairing)
                        if (trustedPeers.isNotEmpty()) {
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Accent.copy(alpha = 0.09f))
                                        .border(1.dp, Accent.copy(alpha = 0.48f), RoundedCornerShape(14.dp))
                                        .padding(16.dp)
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Text(
                                                    "Paired Devices",
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = TextMain,
                                                    fontSize = 15.sp
                                                )
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(Accent.copy(alpha = 0.20f))
                                                        .border(1.dp, Accent.copy(alpha = 0.42f), RoundedCornerShape(10.dp))
                                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                                ) {
                                                    Text(
                                                        "${trustedPeers.size} paired",
                                                        color = AccentHi,
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.SemiBold
                                                    )
                                                }
                                            }
                                            Text("Encrypted", color = TextSub, fontSize = 11.sp)
                                        }

                                        trustedPeers.forEach { tp ->
                                            val live = discoveredPeers.firstOrNull { it.deviceId == tp.deviceId }
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(11.dp))
                                                    .background(SurfaceDark)
                                                    .border(
                                                        1.dp,
                                                        if (live != null) OkGreen.copy(alpha = 0.45f) else Hairline,
                                                        RoundedCornerShape(11.dp)
                                                    )
                                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(34.dp)
                                                        .clip(RoundedCornerShape(9.dp))
                                                        .background((if (live != null) OkGreen else Accent).copy(alpha = 0.14f)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(10.dp)
                                                            .clip(CircleShape)
                                                            .background(if (live != null) OkGreen else Accent)
                                                    )
                                                }

                                                Column(Modifier.weight(1f)) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        Text(
                                                            tp.deviceName,
                                                            color = TextMain,
                                                            fontWeight = FontWeight.SemiBold,
                                                            fontSize = 14.sp,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        if (live != null) {
                                                            Box(
                                                                modifier = Modifier
                                                                    .clip(RoundedCornerShape(6.dp))
                                                                    .background(OkGreen.copy(alpha = 0.18f))
                                                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                                                            ) {
                                                                Text("Nearby", color = OkGreen, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                                                            }
                                                        }
                                                    }
                                                    val sub = when {
                                                        live != null -> "${if (live.viaWifiDirect) "Direct" else "Home Wi-Fi"} • ${live.host}"
                                                        !tp.lastAddr.isNullOrBlank() -> "Saved • ${tp.lastAddr.substringBefore(":").removePrefix("/")}"
                                                        else -> "Paired • Ready to sync"
                                                    }
                                                    Text(sub, color = TextSub, fontSize = 11.5.sp)
                                                }

                                                Button(
                                                    enabled = !syncing,
                                                    onClick = {
                                                        if (live != null) {
                                                            runCatalogSync(live.host, live.port, trustNow = false)
                                                        } else {
                                                            val host = tp.lastAddr?.substringBefore(":")?.removePrefix("/")
                                                            if (!host.isNullOrBlank() && host != "unknown") {
                                                                runCatalogSync(host, DEFAULT_SYNC_PORT, trustNow = false)
                                                            } else {
                                                                syncAllReachable(silent = false)
                                                            }
                                                        }
                                                    },
                                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                                    shape = RoundedCornerShape(8.dp)
                                                ) {
                                                    Text("Sync", fontSize = 12.5.sp)
                                                }

                                                IconButton(
                                                    onClick = {
                                                        store.removeTrustedPeer(tp.deviceId)
                                                        if (store.listTrustedPeers().isEmpty()) {
                                                            lastSyncedAnyPeerRev = localStateRev
                                                            uiPrefs.edit().putLong("sync_last_any_peer_rev", localStateRev).apply()
                                                            TrustedWifiGuard.clearTrustedNetworks(ctx)
                                                            trustedWifiCount = 0
                                                            SilentSyncJobService.reconcileSchedule(ctx, silentWifiSync, false)
                                                        }
                                                        refreshUi()
                                                    },
                                                    modifier = Modifier.size(32.dp)
                                                ) {
                                                    Icon(
                                                        Icons.Default.DeleteOutline,
                                                        contentDescription = "Remove",
                                                        tint = DangerRed,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Discoverable on Wi-Fi Toggle Card (Fixed title = ON state; Off = Stealth)
                        item {
                            CleanCard(borderColor = if (discoverable) Accent else Hairline) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .clip(CircleShape)
                                                    .background(if (discoverable) Accent else TextSub)
                                            )
                                            Text(
                                                "Discoverable on Wi-Fi",
                                                fontWeight = FontWeight.SemiBold,
                                                color = TextMain,
                                                fontSize = 14.sp
                                            )
                                            if (discoverable && discoverableSecsLeft > 0) {
                                                Text(
                                                    "${discoverableSecsLeft / 60}:${"%02d".format(discoverableSecsLeft % 60)}",
                                                    fontFamily = FontFamily.Monospace,
                                                    color = Accent,
                                                    fontSize = 12.sp
                                                )
                                            } else {
                                                Text(
                                                    "Hidden",
                                                    color = TextSub,
                                                    fontSize = 11.5.sp
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            if (discoverable) "Visible on this Wi-Fi so your PC or Server can find and pair with this phone."
                                            else "Off (Stealth) — hidden on Wi-Fi. Turn on briefly to pair a new device.",
                                            fontSize = 12.sp,
                                            color = TextSub
                                        )
                                    }
                                    Switch(
                                        checked = discoverable,
                                        onCheckedChange = { discoverable = it }
                                    )
                                }
                            }
                        }

                        // Nearby on Home Wi-Fi (New unpaired devices)
                        item {
                            val nearbyNew = discoveredPeers.filter { it.deviceId !in trustedIds }
                            CleanCard {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("Nearby on Wi-Fi", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                    if (nearbyNew.isEmpty()) {
                                        Text(
                                            "Looking for new devices on Wi-Fi...",
                                            fontSize = 13.sp,
                                            color = TextSub
                                        )
                                    } else {
                                        nearbyNew.forEach { peer: DiscoveredLanPeer ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(peer.deviceName, color = TextMain, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                                    Text(
                                                        if (peer.viaWifiDirect) "Direct Connect" else "Home Wi-Fi",
                                                        color = OkGreen,
                                                        fontSize = 12.sp
                                                    )
                                                }
                                                Button(
                                                    enabled = !syncing,
                                                    onClick = { runCatalogSync(peer.host, peer.port, trustNow = true) },
                                                    shape = RoundedCornerShape(9.dp)
                                                ) {
                                                    Text("Pair")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Consolidated Direct Connect (Wi-Fi Direct away from home)
                        item {
                            CleanCard {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Icon(Icons.Default.WifiTethering, contentDescription = null, tint = Accent, modifier = Modifier.size(18.dp))
                                        Text("Direct Connect (Away from Home)", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                    }
                                    Text(
                                        "On your PC, tap Start Direct Connect and scan its QR code with your camera — your PC will appear right above automatically. Or search via Wi-Fi Direct:",
                                        fontSize = 12.5.sp,
                                        color = TextSub
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { wifiDirect.discoverPeers() }, shape = RoundedCornerShape(9.dp)) {
                                            Text("Find PC Nearby")
                                        }
                                        if (wfdState.connected && wfdState.groupOwnerIp != null) {
                                            Button(
                                                enabled = !syncing,
                                                onClick = { runCatalogSync(wfdState.groupOwnerIp!!, DEFAULT_SYNC_PORT, trustNow = true) },
                                                shape = RoundedCornerShape(9.dp)
                                            ) {
                                                Text("Sync Direct")
                                            }
                                        }
                                    }
                                    if (wfdState.peers.isNotEmpty()) {
                                        wfdState.peers.forEach { p ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(p.name, color = TextMain, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
                                                TextButton(onClick = { wifiDirect.connectToPeer(p.macAddress) }) { Text("Connect") }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Quiet optional manual IP entry (hidden unless tapped)
                        item {
                            TextButton(onClick = { showManualIp = !showManualIp }) {
                                Text(
                                    if (showManualIp) "Hide manual address" else "Connect by IP address...",
                                    color = TextSub,
                                    fontSize = 12.5.sp
                                )
                            }
                            if (showManualIp) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = manualIp,
                                        onValueChange = { manualIp = it },
                                        placeholder = { Text("192.168.1.50") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(
                                        enabled = !syncing && manualIp.isNotBlank(),
                                        onClick = {
                                            val parts = manualIp.trim().split(":")
                                            val host = parts[0]
                                            val port = parts.getOrNull(1)?.toIntOrNull() ?: DEFAULT_SYNC_PORT
                                            runCatalogSync(host, port, trustNow = true)
                                            manualIp = ""
                                        }
                                    ) { Text("Pair") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // === FULLSCREEN IN-APP IMAGE VIEWER (SWIPE + PINCH ZOOM — STAYS INSIDE VALISE!) ===
    viewingImageIndex?.let { startIdx ->
        val folderImages = remember(driveItems, offlineOnly, sortField, sortAsc) {
            val base = driveItems.filter { !it.isDir && isImageFileName(it.name) && (!offlineOnly || it.isCached || it.isPinned) }
            val comp: Comparator<DriveBrowserItem> = when (sortField) {
                DriveSortField.NAME -> compareBy { it.name.lowercase() }
                DriveSortField.MODIFIED -> compareBy { it.mtimeMs }
                DriveSortField.SIZE -> compareBy { it.size }
            }
            base.sortedWith(if (sortAsc) comp else comp.reversed())
        }
        ImageViewerOverlay(
            images = folderImages,
            initialIndex = startIdx.coerceIn(0, (folderImages.size - 1).coerceAtLeast(0)),
            resolveFile = { rel -> syncEngine.resolveCachedFile(rel) },
            fileCrypto = fileCrypto,
            onClose = { viewingImageIndex = null },
            onRequestDownload = { imgItem, onReady ->
                ensureFileCachedThen(imgItem) { onReady() }
            },
            onToggleOffline = { imgItem, pinned ->
                store.setPinned(imgItem.relPath, pinned)
                refreshUi()
                showToast(if (pinned) "Kept on this device" else "Removed from keep on device")
            },
            onStoreLocally = { imgItem ->
                ensureFileCachedThen(imgItem) { cached ->
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { LocalStorageExporter.storeLocally(ctx, cached, imgItem.relPath, fileCrypto) }
                        }
                        saved.onSuccess { dest -> showToast("Saved to $dest") }
                            .onFailure { err -> showToast("Save failed: ${err.message}") }
                    }
                }
            },
            onShare = { imgItem ->
                ensureFileCachedThen(imgItem) { cached ->
                    LocalStorageExporter.shareCachedFile(ctx, cached, imgItem.name, fileCrypto)
                }
            }
        )
    }

    // === IN-APP PDF & TEXT/MARKDOWN VIEWER (STAYS INSIDE VALISE!) ===
    viewingDocItem?.let { docItem ->
        DocumentViewerOverlay(
            item = docItem,
            resolveFile = { rel -> syncEngine.resolveCachedFile(rel) },
            fileCrypto = fileCrypto,
            onClose = { viewingDocItem = null },
            onRequestDownload = { target, onReady ->
                ensureFileCachedThen(target) { onReady() }
            },
            onToggleOffline = { target, pinned ->
                store.setPinned(target.relPath, pinned)
                viewingDocItem = target.copy(isPinned = pinned)
                refreshUi()
                showToast(if (pinned) "Kept on this device" else "Removed from keep on device")
            },
            onStoreLocally = { target ->
                ensureFileCachedThen(target) { cached ->
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { LocalStorageExporter.storeLocally(ctx, cached, target.relPath, fileCrypto) }
                        }
                        saved.onSuccess { dest -> showToast("Saved to $dest") }
                            .onFailure { err -> showToast("Save failed: ${err.message}") }
                    }
                }
            },
            onShare = { target ->
                ensureFileCachedThen(target) { cached ->
                    LocalStorageExporter.shareCachedFile(ctx, cached, target.name, fileCrypto)
                }
            },
            onToast = { showToast(it) }
        )
    }

    // === ITEM ACTION BOTTOM SHEET (Keep Offline / Rename / Move / Store Locally / Share / Free Cache / Delete) ===
    activeItemSheet?.let { item ->
        ModalBottomSheet(
            onDismissRequest = { activeItemSheet = null },
            containerColor = SurfaceDark
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(item.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = TextMain)
                Text(
                    if (item.isDir) "${item.itemCount} items" else fmtBytes(item.size),
                    fontSize = 12.sp,
                    color = TextSub
                )
                Spacer(Modifier.height(10.dp))

                // 1. Keep available offline (managed LanVault cache)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Default.OfflinePin, contentDescription = null, tint = OkGreen)
                        Column {
                            Text("Keep on device", color = TextMain, fontSize = 14.5.sp)
                            Text("Always keep an encrypted copy in Valise", color = TextSub, fontSize = 11.5.sp)
                        }
                    }
                    Switch(
                        checked = item.isPinned,
                        onCheckedChange = { checked ->
                            store.setPinned(item.relPath, checked)
                            activeItemSheet = null
                            refreshUi()
                            if (checked) {
                                if (collectReachableTrustedEndpoints().isNotEmpty()) syncAllReachable(silent = false)
                                else showToast("Will download when connected to Wi-Fi")
                            }
                        }
                    )
                }

                // 2. Rename & Move
                SheetActionRow(
                    icon = Icons.Default.DriveFileRenameOutline,
                    title = "Rename",
                    subtitle = "Change name across synced devices",
                    onClick = {
                        activeItemSheet = null
                        renamingItem = item
                    }
                )
                SheetActionRow(
                    icon = Icons.AutoMirrored.Filled.DriveFileMove,
                    title = "Move to folder…",
                    subtitle = "Organize into another folder",
                    onClick = {
                        activeItemSheet = null
                        movingItems = listOf(item)
                    }
                )

                // 3. Store locally in standard Android filesystem (Downloads/Valise/...)
                if (!item.isDir) {
                    SheetActionRow(
                        icon = Icons.Default.Download,
                        title = "Store locally",
                        subtitle = "Save a copy to Android Downloads/Valise",
                        onClick = {
                            activeItemSheet = null
                            ensureFileCachedThen(item) { cached ->
                                scope.launch {
                                    val saved = withContext(Dispatchers.IO) {
                                        runCatching { LocalStorageExporter.storeLocally(ctx, cached, item.relPath, fileCrypto) }
                                    }
                                    saved.onSuccess { dest -> showToast("Saved to $dest") }
                                        .onFailure { err -> showToast("Save failed: ${err.message}") }
                                }
                            }
                        }
                    )

                    // 4. Share / Open with...
                    SheetActionRow(
                        icon = Icons.Default.Share,
                        title = "Share",
                        subtitle = "Send or open in another app",
                        onClick = {
                            activeItemSheet = null
                            ensureFileCachedThen(item) { cached ->
                                LocalStorageExporter.shareCachedFile(ctx, cached, item.name, fileCrypto)
                            }
                        }
                    )

                    // 5. Free local cache copy (keeps file safely on server)
                    if (item.isCached) {
                        SheetActionRow(
                            icon = Icons.Default.CloudQueue,
                            title = "Remove from device cache",
                            subtitle = "Frees phone storage; file stays on your PC/Server",
                            onClick = {
                                activeItemSheet = null
                                syncEngine.evictLocalCache(item.relPath)
                                refreshUi()
                                showToast("Removed local cache copy")
                            }
                        )
                    }
                }

                // 6. Move to Trash (asks for confirmation!)
                SheetActionRow(
                    icon = Icons.Default.DeleteOutline,
                    title = "Delete",
                    subtitle = "Moves to Trash across devices",
                    tint = DangerRed,
                    onClick = {
                        activeItemSheet = null
                        pendingDeleteItems = listOf(item)
                    }
                )
            }
        }
    }

    // === FLOATING "+" ADD MENU ===
    if (showAddSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAddSheet = false },
            containerColor = SurfaceDark
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SheetActionRow(
                    icon = Icons.Default.UploadFile,
                    title = "Add files",
                    subtitle = "Choose files from your phone to sync",
                    tint = Accent,
                    onClick = {
                        showAddSheet = false
                        filePicker.launch(arrayOf("*/*"))
                    }
                )
                SheetActionRow(
                    icon = Icons.Default.DriveFolderUpload,
                    title = "Add folder",
                    subtitle = "Include an existing folder from your phone",
                    tint = Accent,
                    onClick = {
                        showAddSheet = false
                        folderPicker.launch(null)
                    }
                )
                SheetActionRow(
                    icon = Icons.Default.CreateNewFolder,
                    title = "New folder",
                    subtitle = "Create an empty folder here",
                    tint = Accent,
                    onClick = {
                        showAddSheet = false
                        showNewFolderDialog = true
                    }
                )
            }
        }
    }

    if (showNewFolderDialog) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            containerColor = SurfaceDark,
            title = { Text("New Folder", color = TextMain) },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    placeholder = { Text("Folder name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val clean = folderName.trim().replace("/", "_")
                    if (clean.isNotEmpty()) {
                        val rel = if (currentPath.isEmpty()) clean else "$currentPath/$clean"
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching { syncEngine.createFolder(rel) }
                            }
                            markLocalMutation()
                            refreshUi()
                            syncAllReachable(silent = true)
                        }
                    }
                    showNewFolderDialog = false
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancel") }
            }
        )
    }

    // === DELETE CONFIRMATION DIALOG (single or batch) ===
    if (pendingDeleteItems.isNotEmpty()) {
        val itemsToDelete = pendingDeleteItems
        val single = itemsToDelete.size == 1
        AlertDialog(
            onDismissRequest = { pendingDeleteItems = emptyList() },
            containerColor = SurfaceDark,
            title = {
                Text(
                    if (single) {
                        if (itemsToDelete[0].isDir) "Delete folder?" else "Delete file?"
                    } else {
                        "Delete ${itemsToDelete.size} items?"
                    },
                    color = TextMain
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (single) {
                        Text(
                            itemsToDelete[0].name,
                            color = TextMain,
                            fontWeight = FontWeight.Medium,
                            fontSize = 14.sp
                        )
                    }
                    Text(
                        "This moves the selected ${if (single) "item" else "items"} to Trash across your synced devices.",
                        color = TextSub,
                        fontSize = 13.sp
                    )
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DangerRed,
                        contentColor = Color.White
                    ),
                    onClick = {
                        pendingDeleteItems = emptyList()
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                itemsToDelete.forEach { syncEngine.deleteDriveEntry(it.relPath) }
                            }
                            markLocalMutation()
                            refreshUi()
                            syncAllReachable(silent = true)
                            showToast(
                                if (single) "Deleted ${itemsToDelete[0].name}"
                                else "Deleted ${itemsToDelete.size} items"
                            )
                        }
                    }
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteItems = emptyList() }) { Text("Cancel") }
            }
        )
    }

    // === RENAME DIALOG ===
    renamingItem?.let { target ->
        var nextName by remember(target.relPath) { mutableStateOf(target.name) }
        AlertDialog(
            onDismissRequest = { renamingItem = null },
            containerColor = SurfaceDark,
            title = { Text(if (target.isDir) "Rename Folder" else "Rename File", color = TextMain) },
            text = {
                OutlinedTextField(
                    value = nextName,
                    onValueChange = { nextName = it },
                    singleLine = true,
                    placeholder = { Text("New name") }
                )
            },
            confirmButton = {
                Button(
                    enabled = nextName.trim().isNotEmpty() && nextName.trim() != target.name,
                    onClick = {
                        val clean = nextName.trim()
                        renamingItem = null
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { syncEngine.renameDriveEntry(target.relPath, clean) }
                            }
                            refreshUi()
                            res.onSuccess {
                                markLocalMutation()
                                showToast("Renamed to $clean")
                                syncAllReachable(silent = true)
                            }.onFailure { err ->
                                showToast(err.message ?: "Rename failed")
                            }
                        }
                    }
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renamingItem = null }) { Text("Cancel") }
            }
        )
    }

    // === MOVE TO FOLDER SHEET ===
    if (movingItems.isNotEmpty()) {
        val toMove = movingItems
        val blockedPrefixes = toMove.filter { it.isDir }.map { it.relPath.trim('/') }
        val folders = remember(toMove, driveItems) {
            syncEngine.listAllFolderPaths().filter { dest ->
                blockedPrefixes.none { b -> dest == b || dest.startsWith("$b/") }
            }
        }
        ModalBottomSheet(
            onDismissRequest = { movingItems = emptyList() },
            containerColor = SurfaceDark
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    if (toMove.size == 1) "Move \"${toMove[0].name}\" to…" else "Move ${toMove.size} items to…",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextMain
                )
                Spacer(Modifier.height(6.dp))
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                    items(folders) { dest ->
                        val label = if (dest.isEmpty()) "My Files (Root)" else dest.replace("/", " / ")
                        SheetActionRow(
                            icon = Icons.Default.Folder,
                            title = label,
                            subtitle = if (dest.isEmpty()) "Top level of your vault" else "Folder",
                            tint = if (dest == currentPath) Accent else TextMain,
                            onClick = {
                                movingItems = emptyList()
                                scope.launch {
                                    val moved = withContext(Dispatchers.IO) {
                                        var ok = 0
                                        var firstErr: String? = null
                                        for (item in toMove) {
                                            runCatching { syncEngine.moveDriveEntry(item.relPath, dest) }
                                                .onSuccess { ok++ }
                                                .onFailure { if (firstErr == null) firstErr = it.message }
                                        }
                                        Pair(ok, firstErr)
                                    }
                                    refreshUi()
                                    if (moved.first > 0) {
                                        markLocalMutation()
                                        val destLabel = if (dest.isEmpty()) "My Files" else dest.substringAfterLast('/')
                                        showToast("Moved ${moved.first} ${if (moved.first == 1) "item" else "items"} to $destLabel")
                                        syncAllReachable(silent = true)
                                    } else if (moved.second != null) {
                                        showToast(moved.second!!)
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    // === INCOMING "SHARE TO VALISE" SHEET ===
    if (sharedUris.isNotEmpty() || !sharedText.isNullOrEmpty()) {
        val folders = remember(sharedUris, sharedText, driveItems) { syncEngine.listAllFolderPaths() }
        var shareDest by remember(sharedUris, sharedText) { mutableStateOf(currentPath) }
        var noteTitle by remember(sharedText) {
            mutableStateOf("Shared note ${SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.getDefault()).format(Date())}.txt")
        }

        ModalBottomSheet(
            onDismissRequest = onClearShared,
            containerColor = SurfaceDark
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    if (sharedUris.isNotEmpty()) {
                        "Save ${sharedUris.size} ${if (sharedUris.size == 1) "file" else "files"} to Valise"
                    } else {
                        "Save shared text to Valise"
                    },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextMain
                )

                if (!sharedText.isNullOrEmpty() && sharedUris.isEmpty()) {
                    OutlinedTextField(
                        value = noteTitle,
                        onValueChange = { noteTitle = it },
                        label = { Text("File name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Text("Destination folder", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Accent)
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ValiseColors.Bg)
                        .border(1.dp, Hairline, RoundedCornerShape(12.dp))
                ) {
                    items(folders) { dest ->
                        val active = dest == shareDest
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (active) ValiseColors.GoldWash else Color.Transparent)
                                .clickable { shareDest = dest }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Default.Folder, contentDescription = null, tint = if (active) Accent else TextSub, modifier = Modifier.size(18.dp))
                            Text(
                                if (dest.isEmpty()) "My Files (Root)" else dest.replace("/", " / "),
                                color = if (active) TextMain else TextSub,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                fontSize = 13.5.sp
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onClearShared,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) { Text("Cancel") }
                    Button(
                        onClick = {
                            val uris = sharedUris
                            val txt = sharedText
                            val dest = shareDest
                            val fileName = noteTitle.trim().replace("/", "_").ifBlank { "shared-note.txt" }
                            onClearShared()
                            scope.launch {
                                val savedCount = withContext(Dispatchers.IO) {
                                    var n = 0
                                    if (uris.isNotEmpty()) {
                                        for (uri in uris) {
                                            runCatching {
                                                LocalStorageExporter.importContentUri(ctx, uri, dest, syncEngine)
                                                n++
                                            }
                                        }
                                    } else if (!txt.isNullOrEmpty()) {
                                        runCatching {
                                            val noteRel = if (dest.isEmpty()) fileName else "$dest/$fileName"
                                            syncEngine.importStreamToVault(noteRel, txt.byteInputStream(Charsets.UTF_8))
                                            n++
                                        }
                                    }
                                    n
                                }
                                selectedTab = 0
                                currentPath = dest
                                refreshUi()
                                if (savedCount > 0) {
                                    markLocalMutation()
                                    showToast("Saved $savedCount ${if (savedCount == 1) "item" else "items"} to Valise")
                                    syncAllReachable(silent = true)
                                } else {
                                    showToast("Couldn't import shared content")
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp)
                    ) { Text("Save") }
                }
            }
        }
    }

    // === SETTINGS MODAL SHEET (Appearance, Storage & Cache, Security, Activity, About) ===
    if (showSettingsSheet) {
        ValiseSettingsSheet(
            totalCatalogFiles = totalCatalogFiles,
            cachedCount = cachedCount,
            cachedBytesLabel = fmtBytes(cachedBytes),
            pinnedCount = pinnedCount,
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            appLockEnabled = appLockEnabled,
            onToggleAppLock = { wantLock ->
                if (wantLock) {
                    triggerBiometricUnlock(
                        context = ctx,
                        onSuccess = {
                            appLockEnabled = true
                            uiPrefs.edit().putBoolean("app_lock_enabled", true).apply()
                            showToast("App Lock enabled")
                        },
                        onFailure = { msg -> showToast(msg) }
                    )
                } else {
                    appLockEnabled = false
                    uiPrefs.edit().putBoolean("app_lock_enabled", false).apply()
                    showToast("App Lock disabled")
                }
            },
            silentWifiSync = silentWifiSync,
            trustedWifiCount = trustedWifiCount,
            onToggleSilentWifiSync = { enable ->
                silentWifiSync = enable
                uiPrefs.edit().putBoolean(SilentSyncJobService.PREF_SILENT_WIFI_SYNC, enable).apply()
                SilentSyncJobService.reconcileSchedule(ctx, enable, trustedPeers.isNotEmpty())
                showToast(if (enable) "Silent Wi-Fi Sync enabled" else "Silent Wi-Fi Sync paused")
            },
            hardwareIdentity = identity.hardwareBacked,
            hardwareStorage = fileCrypto.hardwareBacked,
            events = events,
            onClearUnpinnedCache = {
                scope.launch {
                    val freed = withContext(Dispatchers.IO) { syncEngine.clearUnpinnedCache() }
                    refreshUi()
                    showToast("Cleared $freed unpinned cached ${if (freed == 1) "file" else "files"}")
                }
            },
            onDismiss = { showSettingsSheet = false }
        )
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color = TextMain,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp, horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, contentDescription = null, tint = tint)
        Column {
            Text(title, color = tint, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TextSub, fontSize = 11.5.sp)
        }
    }
}

@Composable
private fun ValiseBottomDock(
    selectedTab: Int,
    hasPendingPairs: Boolean,
    onSelect: (Int) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val items = listOf(
        Triple(0, Icons.Rounded.Folder, "Files"),
        Triple(1, Icons.Rounded.Link, "Pairing"),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ValiseColors.Bg)
            .navigationBarsPadding()
    ) {
        HorizontalDivider(color = ValiseColors.Border, thickness = 0.75.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            items.forEach { (idx, icon, desc) ->
                val selected = idx == selectedTab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(idx)
                        }
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        Icon(
                            imageVector = icon,
                            contentDescription = desc,
                            tint = if (selected) ValiseColors.Gold else ValiseColors.Muted,
                            modifier = Modifier.size(28.dp)
                        )
                        if (idx == 1 && hasPendingPairs) {
                            Box(
                                modifier = Modifier
                                    .offset(x = 3.dp, y = (-2).dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(ValiseColors.GoldBright)
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(4.dp)
                            .clip(CircleShape)
                            .background(if (selected) ValiseColors.Gold else Color.Transparent)
                    )
                }
            }
        }
    }
}

@Composable
private fun CleanCard(borderColor: Color = Hairline, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceDark)
            .border(1.dp, borderColor, RoundedCornerShape(14.dp))
            .padding(16.dp)
    ) {
        content()
    }
}
