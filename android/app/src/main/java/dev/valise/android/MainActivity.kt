package dev.valise.android

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DriveFolderUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OfflinePin
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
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
import dev.valise.android.network.WifiDirectController
import dev.valise.android.service.ValiseSyncService
import dev.valise.android.sync.DEFAULT_VAULT_ID
import dev.valise.android.sync.DriveBrowserItem
import dev.valise.android.sync.FolderConfig
import dev.valise.android.sync.LocalStorageExporter
import dev.valise.android.sync.SqliteVaultStore
import dev.valise.android.sync.SyncEngine
import dev.valise.android.sync.TransferProgress
import dev.valise.android.sync.VaultStoreApi
import dev.valise.android.ui.BiometricLockScreen
import dev.valise.android.ui.DarkValisePalette
import dev.valise.android.ui.ImageViewerOverlay
import dev.valise.android.ui.LightValisePalette
import dev.valise.android.ui.ThemeMode
import dev.valise.android.ui.ValiseColors
import dev.valise.android.ui.ValiseTheme
import dev.valise.android.ui.isImageFileName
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

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        LocalStorageExporter.clearOpenTempCache(this)
        val dataDir = File(filesDir, "valise")
        vaultDir = File(filesDir, "vault").apply { mkdirs() }
        identity = DeviceIdentity.loadOrGenerateHardwareBacked(dataDir)
        fileCrypto = EncryptedFileStore.loadOrCreateHardwareBacked(dataDir)
        store = SqliteVaultStore(applicationContext)

        val prefs = getSharedPreferences("valise_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("app_lock_enabled", false)) {
            lockedState.value = true
        }

        // Ensure unified self-contained Drive ("vault") exists automatically — zero setup forms!
        if (store.listFolders().none { it.folderId == DEFAULT_VAULT_ID }) {
            store.upsertFolder(
                FolderConfig(
                    folderId = DEFAULT_VAULT_ID,
                    label = "My Files",
                    localPath = vaultDir.absolutePath,
                    enabled = true
                )
            )
        }

        val devName = Build.MODEL?.ifBlank { "Android" } ?: "Android"
        syncEngine = SyncEngine(identity, devName, store, fileCrypto)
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
                        vaultDir = vaultDir,
                        store = store,
                        syncEngine = syncEngine,
                        discovery = discovery,
                        wifiDirect = wifiDirect,
                        themeMode = themeMode,
                        onThemeModeChange = { next ->
                            themeMode = next
                            prefs.edit().putString("theme_mode", next.key).apply()
                        }
                    )
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        LocalStorageExporter.clearOpenTempCache(this)
        val prefs = getSharedPreferences("valise_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("app_lock_enabled", false)) {
            lockedState.value = true
        }
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ValiseApp(
    identity: DeviceIdentity,
    fileCrypto: EncryptedFileStore,
    vaultDir: File,
    store: VaultStoreApi,
    syncEngine: SyncEngine,
    discovery: LanDiscoveryManager,
    wifiDirect: WifiDirectController,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val discoveredPeers by discovery.peers.collectAsState()
    val wfdState by wifiDirect.state.collectAsState()
    val bgServiceRunning by ValiseSyncService.running.collectAsState()

    // 0 = Files, 1 = Sync, 2 = Pairing
    var selectedTab by remember { mutableIntStateOf(0) }
    var currentPath by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    var driveItems by remember { mutableStateOf(syncEngine.browseDrive("", "")) }
    var trustedPeers by remember { mutableStateOf(store.listTrustedPeers()) }
    var pendingPairs by remember { mutableStateOf(store.listPendingPairs()) }
    var events by remember { mutableStateOf(store.listEvents()) }
    var syncing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(TransferProgress()) }

    var activeItemSheet by remember { mutableStateOf<DriveBrowserItem?>(null) }
    var viewingImageIndex by remember { mutableStateOf<Int?>(null) }
    var showAddSheet by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showManualIp by remember { mutableStateOf(false) }

    // Stealth by default! Discoverable broadcasts _valise._tcp + listens on :47747 for 3 minutes.
    var discoverable by remember { mutableStateOf(false) }
    var discoverableSecsLeft by remember { mutableIntStateOf(0) }

    val devModelName = remember { Build.MODEL?.ifBlank { "Android" } ?: "Android" }

    fun refreshUi() {
        driveItems = syncEngine.browseDrive(currentPath, if (searchOpen) searchQuery else "")
        trustedPeers = store.listTrustedPeers()
        pendingPairs = store.listPendingPairs()
        events = store.listEvents()
    }

    // Keep TCP :47747 listener active while Valise is open (coordinated with ValiseSyncService)
    // so already-paired devices can always sync even when Stealth Mode (no mDNS broadcast) is active.
    DisposableEffect(Unit) {
        InboundSyncServer.setForegroundActive(ctx, true) {
            scope.launch(Dispatchers.Main) { refreshUi() }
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

    // Find the best currently reachable endpoint for a trusted peer (LAN mDNS -> Wi-Fi Direct -> last known)
    fun findReachableTrustedEndpoint(): Pair<String, Int>? {
        val trustedIds = store.listTrustedPeers().map { it.deviceId }.toSet()
        discoveredPeers.firstOrNull { it.deviceId in trustedIds }?.let {
            return Pair(it.host, it.port)
        }
        if (wfdState.connected && wfdState.groupOwnerIp != null) {
            return Pair(wfdState.groupOwnerIp!!, DEFAULT_SYNC_PORT)
        }
        store.listTrustedPeers().firstOrNull { !it.lastAddr.isNullOrBlank() }?.lastAddr?.let { addr ->
            val host = addr.substringBefore(":").removePrefix("/")
            if (host.isNotBlank() && host != "unknown") {
                return Pair(host, DEFAULT_SYNC_PORT)
            }
        }
        return null
    }

    fun runCatalogSync(host: String, port: Int, trustNow: Boolean = false, silent: Boolean = false) {
        if (syncing) return
        syncing = true
        scope.launch {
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
            refreshUi()
            res.onSuccess { r ->
                if (!r.trusted) {
                    showToast("Confirm code ${r.sasCode} on ${r.peerName}")
                } else if (!silent) {
                    val summary = when {
                        r.filesPulled > 0 || r.filesPushed > 0 ->
                            "Synced with ${r.peerName} (${r.filesPulled} received, ${r.filesPushed} sent)"
                        else -> "Up to date with ${r.peerName}"
                    }
                    showToast(summary)
                }
            }.onFailure { err ->
                if (!silent) showToast("Couldn't reach device: ${err.message}")
            }
        }
    }

    fun syncAnyReachable(silent: Boolean = false) {
        val ep = findReachableTrustedEndpoint()
        if (ep != null) {
            runCatalogSync(ep.first, ep.second, trustNow = false, silent = silent)
        } else if (!silent) {
            showToast("No paired device reachable on Wi-Fi")
        }
    }

    // Automatically refresh catalog when a trusted peer appears on LAN!
    LaunchedEffect(discoveredPeers) {
        val trustedIds = store.listTrustedPeers().map { it.deviceId }.toSet()
        val match = discoveredPeers.firstOrNull { it.deviceId in trustedIds }
        if (match != null && !syncing) {
            runCatalogSync(match.host, match.port, trustNow = false, silent = true)
        }
    }

    fun ensureFileCachedThen(item: DriveBrowserItem, action: (File) -> Unit) {
        val localFile = File(vaultDir, item.relPath)
        if (localFile.isFile) {
            action(localFile)
            return
        }
        val ep = findReachableTrustedEndpoint()
        if (ep == null) {
            showToast("Connect to home Wi-Fi or Direct Connect to download ${item.name}")
            return
        }
        if (syncing) return
        syncing = true
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    syncEngine.syncWithPeer(
                        host = ep.first,
                        port = ep.second,
                        trustPeerNow = false,
                        selectiveCatalogOnly = true,
                        onlyRelPath = item.relPath
                    ) { p -> progress = p }
                }
            }
            progress = TransferProgress()
            syncing = false
            refreshUi()
            res.onSuccess {
                if (localFile.isFile) action(localFile)
                else showToast("File unavailable on peer")
            }.onFailure { err ->
                showToast("Download failed: ${err.message}")
            }
        }
    }

    // Native Android multi-file picker for "+ Add files"
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val targetDir = if (currentPath.isEmpty()) vaultDir else File(vaultDir, currentPath)
            val count = withContext(Dispatchers.IO) {
                var added = 0
                for (uri in uris) {
                    runCatching {
                        LocalStorageExporter.importContentUri(ctx, uri, targetDir, fileCrypto)
                        added++
                    }
                }
                syncEngine.primaryVaultFolder()?.let { syncEngine.scanFolder(it, selectiveCatalogOnly = true) }
                added
            }
            refreshUi()
            if (count > 0) {
                showToast("Added $count ${if (count == 1) "file" else "files"}")
                syncAnyReachable(silent = true)
            }
        }
    }

    // Native Android folder picker for "+ Add folder"
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val targetDir = if (currentPath.isEmpty()) vaultDir else File(vaultDir, currentPath)
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val imported = LocalStorageExporter.importFolderTreeUri(ctx, treeUri, targetDir, fileCrypto)
                    syncEngine.primaryVaultFolder()?.let { syncEngine.scanFolder(it, selectiveCatalogOnly = true) }
                    imported
                }
            }
            refreshUi()
            res.onSuccess { (name, count) ->
                val summary = if (count > 0) {
                    "Added folder $name ($count ${if (count == 1) "file" else "files"})"
                } else {
                    "Added folder $name"
                }
                showToast(summary)
                syncAnyReachable(silent = true)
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
            if (selectedTab == 0) {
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
            // Slim live transfer strip at very top whenever active
            if (progress.active) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SurfaceAlt)
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            progress.currentFile.ifBlank { "Syncing..." },
                            fontSize = 12.sp,
                            color = TextMain,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            "${fmtBytes(progress.speedBps)}/s",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Accent
                        )
                    }
                    Spacer(Modifier.height(5.dp))
                    val frac = if (progress.bytesTotal > 0L) {
                        (progress.bytesDone.toFloat() / progress.bytesTotal.toFloat()).coerceIn(0f, 1f)
                    } else 0.4f
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                        color = Accent,
                        trackColor = BgDark
                    )
                }
            }

            when (selectedTab) {
                // =============================================================
                // TAB 0: FILES (PROTON DRIVE / DROPBOX CLEAN BROWSER)
                // =============================================================
                0 -> {
                    // Clean Top Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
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
                            if (currentPath.isEmpty()) {
                                Image(
                                    painter = painterResource(id = R.drawable.ic_launcher_fg),
                                    contentDescription = "Valise",
                                    modifier = Modifier.size(30.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (currentPath.isEmpty()) "Files" else currentPath.substringAfterLast('/'),
                                    fontSize = 25.sp,
                                    letterSpacing = (-0.5).sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextMain,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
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
                            IconButton(onClick = { searchOpen = true }) {
                                Icon(Icons.Default.Search, contentDescription = "Search", tint = TextSub)
                            }
                        }
                    }

                    HorizontalDivider(color = Hairline, thickness = 0.7.dp)

                    if (driveItems.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize().padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Default.Folder, contentDescription = null, tint = TextSub, modifier = Modifier.size(44.dp))
                                Text(
                                    if (searchQuery.isNotBlank()) "No matching files"
                                    else if (trustedPeers.isEmpty()) "Pair your computer or server"
                                    else "This folder is empty",
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = TextMain
                                )
                                Text(
                                    if (trustedPeers.isEmpty()) "Open Pairing to connect on Wi-Fi or Direct Connect."
                                    else "Tap + to add files or sync from your home devices.",
                                    fontSize = 13.sp,
                                    color = TextSub
                                )
                                if (trustedPeers.isEmpty()) {
                                    Spacer(Modifier.height(6.dp))
                                    Button(onClick = { selectedTab = 2 }) { Text("Go to Pairing") }
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 84.dp)
                        ) {
                            items(driveItems, key = { it.relPath }) { item ->
                                val (icon, tint) = iconForItem(item)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (item.isDir) {
                                                currentPath = item.relPath
                                                searchOpen = false
                                                searchQuery = ""
                                            } else if (isImageFileName(item.name)) {
                                                val imgs = driveItems.filter { !it.isDir && isImageFileName(it.name) }
                                                val idx = imgs.indexOfFirst { it.relPath == item.relPath }.coerceAtLeast(0)
                                                viewingImageIndex = idx
                                            } else {
                                                ensureFileCachedThen(item) { file ->
                                                    runCatching { LocalStorageExporter.openCachedFile(ctx, file, fileCrypto) }
                                                        .onFailure { showToast("No app found to open ${item.name}") }
                                                }
                                            }
                                        }
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .clip(RoundedCornerShape(11.dp))
                                            .background(tint.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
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
                                                    contentDescription = "Available offline",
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

                                    IconButton(onClick = { activeItemSheet = item }) {
                                        Icon(Icons.Default.MoreVert, contentDescription = "Options", tint = TextSub)
                                    }
                                }
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                                    color = Hairline.copy(alpha = 0.55f),
                                    thickness = 0.5.dp
                                )
                            }
                        }
                    }
                }

                // =============================================================
                // TAB 1: SYNC (CLEAN STATUS + CACHE SUMMARY + BACKGROUND SYNC)
                // =============================================================
                1 -> {
                    val allCatalog = store.listFiles(DEFAULT_VAULT_ID).filter { !it.deleted && !it.isDirEntry() }
                    val cachedFiles = allCatalog.filter { File(vaultDir, it.relPath).isFile }
                    val cachedBytes = cachedFiles.sumOf { File(vaultDir, it.relPath).length() }
                    val pinnedCount = store.listPinnedPaths().size

                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        contentPadding = PaddingValues(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Text("Sync", fontSize = 25.sp, letterSpacing = (-0.5).sp, fontWeight = FontWeight.SemiBold, color = TextMain)
                        }
                        item {
                            CleanCard {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Box(
                                            modifier = Modifier
                                                .size(10.dp)
                                                .clip(CircleShape)
                                                .background(if (syncing) Accent else if (trustedPeers.isNotEmpty()) OkGreen else TextSub)
                                        )
                                        Text(
                                            when {
                                                syncing -> "Syncing your files..."
                                                trustedPeers.isEmpty() -> "No paired device yet"
                                                findReachableTrustedEndpoint() != null -> "Connected & ready"
                                                else -> "Offline — $pinnedCount pinned offline"
                                            },
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = TextMain
                                        )
                                    }
                                    Button(
                                        enabled = !syncing,
                                        onClick = { syncAnyReachable(silent = false) },
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text("Sync Now")
                                    }
                                }
                            }
                        }
                        item {
                            CleanCard {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Storage & Cache", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                    Text(
                                        "${allCatalog.size} files in your Drive  •  ${cachedFiles.size} cached on phone (${fmtBytes(cachedBytes)})",
                                        fontSize = 13.sp,
                                        color = TextSub
                                    )
                                    if (cachedFiles.isNotEmpty()) {
                                        TextButton(
                                            onClick = {
                                                val pins = store.listPinnedPaths()
                                                var freed = 0
                                                for (f in cachedFiles) {
                                                    val pinned = f.relPath in pins || pins.any { f.relPath.startsWith("$it/") }
                                                    if (!pinned) {
                                                        File(vaultDir, f.relPath).delete()
                                                        freed++
                                                    }
                                                }
                                                refreshUi()
                                                showToast("Cleared $freed unpinned cached file(s)")
                                            },
                                            contentPadding = PaddingValues(0.dp)
                                        ) {
                                            Text("Clear unpinned cache", color = Accent, fontSize = 13.sp)
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            CleanCard {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(
                                        "Appearance",
                                        fontWeight = FontWeight.SemiBold,
                                        color = Accent,
                                        fontSize = 13.sp
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(ValiseColors.Bg)
                                            .border(1.dp, Hairline, RoundedCornerShape(14.dp))
                                            .padding(4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        ThemeMode.entries.forEach { mode ->
                                            val active = themeMode == mode
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(if (active) Accent else Color.Transparent)
                                                    .clickable { onThemeModeChange(mode) }
                                                    .padding(vertical = 9.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = mode.label,
                                                    fontSize = 13.sp,
                                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = if (active) ValiseColors.OnGold else TextSub
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            val prefs = remember { ctx.getSharedPreferences("valise_prefs", android.content.Context.MODE_PRIVATE) }
                            var appLockEnabled by remember { mutableStateOf(prefs.getBoolean("app_lock_enabled", false)) }
                            CleanCard {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text("Biometric App Lock", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                            Text(
                                                "Require fingerprint, face, or PIN when opening Valise",
                                                fontSize = 12.sp,
                                                color = TextSub
                                            )
                                        }
                                        Switch(
                                            checked = appLockEnabled,
                                            onCheckedChange = { wantLock ->
                                                if (wantLock) {
                                                    triggerBiometricUnlock(
                                                        context = ctx,
                                                        onSuccess = {
                                                            appLockEnabled = true
                                                            prefs.edit().putBoolean("app_lock_enabled", true).apply()
                                                            showToast("App Lock enabled")
                                                        },
                                                        onFailure = { msg -> showToast(msg) }
                                                    )
                                                } else {
                                                    appLockEnabled = false
                                                    prefs.edit().putBoolean("app_lock_enabled", false).apply()
                                                    showToast("App Lock disabled")
                                                }
                                            }
                                        )
                                    }
                                    HorizontalDivider(color = Hairline, thickness = 0.6.dp)
                                    Text(
                                        "Security: Noise v2 encrypted handshake • " +
                                            (if (identity.hardwareBacked) "Hardware Keystore ID" else "P-256 ID") +
                                            " • " +
                                            (if (fileCrypto.hardwareBacked) "Hardware-encrypted cache" else "AES-256-GCM cache"),
                                        fontSize = 11.5.sp,
                                        color = Accent
                                    )
                                }
                            }
                        }
                        item {
                            CleanCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("Background Sync", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                        Text(
                                            "Stay reachable on home Wi-Fi even when screen is off",
                                            fontSize = 12.sp,
                                            color = TextSub
                                        )
                                    }
                                    Switch(
                                        checked = bgServiceRunning,
                                        onCheckedChange = { enable ->
                                            val intent = Intent(ctx, ValiseSyncService::class.java)
                                            if (enable) ContextCompat.startForegroundService(ctx, intent)
                                            else ctx.stopService(intent)
                                        }
                                    )
                                }
                            }
                        }
                        if (events.isNotEmpty()) {
                            item {
                                CleanCard {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("Recent Activity", fontWeight = FontWeight.SemiBold, color = TextMain, fontSize = 14.sp)
                                        events.take(8).forEach { ev ->
                                            Text(ev.message, fontSize = 12.5.sp, color = TextSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // =============================================================
                // TAB 2: PAIRING (CONSOLIDATED HOME WI-FI + DIRECT CONNECT)
                // =============================================================
                2 -> {
                    var manualIp by remember { mutableStateOf("") }
                    val trustedIds = trustedPeers.map { it.deviceId }.toSet()

                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        contentPadding = PaddingValues(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Text("Pairing", fontSize = 25.sp, letterSpacing = (-0.5).sp, fontWeight = FontWeight.SemiBold, color = TextMain)
                        }

                        // Incoming 1-tap approval requests (urgent top banner)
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
                                            syncAnyReachable(silent = false)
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
                                            Text("Noise v2", color = TextSub, fontSize = 11.sp)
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
                                                                Text("Online", color = OkGreen, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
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
                                                                syncAnyReachable(silent = false)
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
        val folderImages = remember(driveItems) {
            driveItems.filter { !it.isDir && isImageFileName(it.name) }
        }
        ImageViewerOverlay(
            images = folderImages,
            initialIndex = startIdx,
            vaultDir = vaultDir,
            fileCrypto = fileCrypto,
            onClose = { viewingImageIndex = null },
            onRequestDownload = { imgItem, onReady ->
                ensureFileCachedThen(imgItem) { onReady() }
            },
            onToggleOffline = { imgItem, pinned ->
                store.setPinned(imgItem.relPath, pinned)
                refreshUi()
                showToast(if (pinned) "Saved for offline viewing" else "Unpinned from offline")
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
                    LocalStorageExporter.shareCachedFile(ctx, cached, fileCrypto)
                }
            }
        )
    }

    // === ITEM ACTION BOTTOM SHEET (Keep Offline / Store Locally / Share / Free Cache / Delete) ===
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
                            Text("Available offline", color = TextMain, fontSize = 14.5.sp)
                            Text("Keep synced inside Valise", color = TextSub, fontSize = 11.5.sp)
                        }
                    }
                    Switch(
                        checked = item.isPinned,
                        onCheckedChange = { checked ->
                            store.setPinned(item.relPath, checked)
                            activeItemSheet = null
                            refreshUi()
                            if (checked) {
                                val ep = findReachableTrustedEndpoint()
                                if (ep != null) runCatalogSync(ep.first, ep.second, silent = false)
                                else showToast("Will download when connected to Wi-Fi")
                            }
                        }
                    )
                }

                // 2. Store locally in standard Android filesystem (Downloads/Valise/...)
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

                    // 3. Share / Open with...
                    SheetActionRow(
                        icon = Icons.Default.Share,
                        title = "Share",
                        subtitle = "Send or open in another app",
                        onClick = {
                            activeItemSheet = null
                            ensureFileCachedThen(item) { cached ->
                                LocalStorageExporter.shareCachedFile(ctx, cached, fileCrypto)
                            }
                        }
                    )

                    // 4. Free local cache copy (keeps file safely on server)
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

                // 5. Move to Trash
                SheetActionRow(
                    icon = Icons.Default.DeleteOutline,
                    title = "Delete",
                    subtitle = "Moves to Trash across devices",
                    tint = DangerRed,
                    onClick = {
                        activeItemSheet = null
                        syncEngine.deleteDriveEntry(item.relPath)
                        refreshUi()
                        syncAnyReachable(silent = true)
                        showToast("Deleted ${item.name}")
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
                        val target = if (currentPath.isEmpty()) File(vaultDir, clean) else File(File(vaultDir, currentPath), clean)
                        target.mkdirs()
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                syncEngine.primaryVaultFolder()?.let { syncEngine.scanFolder(it, selectiveCatalogOnly = true) }
                            }
                            refreshUi()
                            syncAnyReachable(silent = true)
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
        Triple(1, Icons.Rounded.Sync, "Sync"),
        Triple(2, Icons.Rounded.Link, "Pairing"),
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
                .padding(horizontal = 12.dp, vertical = 6.dp),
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
                        if (idx == 2 && hasPendingPairs) {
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
