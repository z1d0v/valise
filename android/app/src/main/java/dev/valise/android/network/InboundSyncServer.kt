package dev.valise.android.network

import android.content.Context
import android.os.Build
import dev.valise.android.crypto.DEFAULT_SYNC_PORT
import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.sync.SqliteVaultStore
import dev.valise.android.sync.SyncEngine
import dev.valise.android.sync.SyncResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Shared singleton TCP listener on :47747 coordinated between MainActivity (while open)
 * and ValiseSyncService (when Background Sync is enabled).
 *
 * Uses SO_REUSEADDR so rapid lifecycle transitions never hit BindException,
 * and stays completely decoupled from mDNS Discoverable announcements (Stealth by default).
 */
object InboundSyncServer {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var foregroundActive = false
    private var backgroundActive = false
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    @Volatile
    private var onSessionUpdate: ((SyncResult?) -> Unit)? = null

    fun setForegroundActive(
        context: Context,
        active: Boolean,
        onUpdate: ((SyncResult?) -> Unit)? = null
    ) {
        synchronized(lock) {
            foregroundActive = active
            if (active) {
                onSessionUpdate = onUpdate
            } else {
                onSessionUpdate = null
            }
            reconcileLocked(context.applicationContext)
        }
    }

    fun setBackgroundActive(context: Context, active: Boolean) {
        synchronized(lock) {
            backgroundActive = active
            reconcileLocked(context.applicationContext)
        }
    }

    private fun reconcileLocked(appContext: Context) {
        val shouldRun = foregroundActive || backgroundActive
        if (shouldRun && acceptJob?.isActive != true) {
            startLocked(appContext)
        } else if (!shouldRun && acceptJob != null) {
            stopLocked()
        }
    }

    private fun startLocked(appContext: Context) {
        val dataDir = File(appContext.filesDir, "valise")
        val identity = DeviceIdentity.loadOrGenerateHardwareBacked(dataDir)
        val fileCrypto = EncryptedFileStore.loadOrCreateHardwareBacked(dataDir)
        val store = SqliteVaultStore.getInstance(appContext, fileCrypto)
        val devName = Build.MODEL?.ifBlank { "Android" } ?: "Android"
        val engine = SyncEngine(identity, devName, store, fileCrypto, opaqueBlobMode = true)

        acceptJob = scope.launch {
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DEFAULT_SYNC_PORT))
                }
                synchronized(lock) { serverSocket = ss }
                while (isActive && !ss.isClosed) {
                    val client = ss.accept()
                    launch {
                        val res = runCatching {
                            engine.handleIncomingSession(
                                client,
                                pairingModeOpen = false,
                                selectiveCatalogOnly = true
                            )
                        }.getOrNull()
                        onSessionUpdate?.invoke(res)
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { ss?.close() }
                synchronized(lock) {
                    if (serverSocket === ss) serverSocket = null
                }
            }
        }
    }

    private fun stopLocked() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
    }
}
