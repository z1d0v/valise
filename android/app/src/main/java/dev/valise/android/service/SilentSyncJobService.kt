package dev.valise.android.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import dev.valise.android.crypto.DEFAULT_SYNC_PORT
import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.network.TrustedWifiGuard
import dev.valise.android.sync.SqliteVaultStore
import dev.valise.android.sync.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Silent, zero-notification background Wi-Fi sync powered by Android's native JobScheduler.
 *
 * Wakes roughly every 15 minutes only on unmetered Wi-Fi, verifies the current network's
 * gateway/subnet fingerprint against previously synced home networks (zero probes on public Wi-Fi),
 * syncs the lightweight catalog + pinned files + local phone edits outbound to paired devices,
 * and immediately sleeps.
 */
class SilentSyncJobService : JobService() {

    companion object {
        const val JOB_ID = 47748
        const val PREF_SILENT_WIFI_SYNC = "silent_wifi_sync"
        private const val PERIOD_MS = 15 * 60_000L
        private const val FLEX_MS = 5 * 60_000L

        fun reconcileSchedule(context: Context, enabled: Boolean, hasTrustedPeers: Boolean) {
            val appCtx = context.applicationContext
            val scheduler = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (!enabled || !hasTrustedPeers) {
                scheduler.cancel(JOB_ID)
                return
            }
            if (scheduler.getPendingJob(JOB_ID) != null) {
                return
            }
            val component = ComponentName(appCtx, SilentSyncJobService::class.java)
            val builder = JobInfo.Builder(JOB_ID, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPersisted(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.setPeriodic(PERIOD_MS, FLEX_MS)
            } else {
                builder.setPeriodic(PERIOD_MS)
            }
            runCatching { scheduler.schedule(builder.build()) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val appCtx = applicationContext
        val prefs = appCtx.getSharedPreferences("valise_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_SILENT_WIFI_SYNC, true)) {
            return false
        }
        // Strict privacy gate: exit immediately with zero packets on unknown/public Wi-Fi
        if (!TrustedWifiGuard.isCurrentWifiTrusted(appCtx)) {
            return false
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val dataDir = File(appCtx.filesDir, "valise")
                val identity = DeviceIdentity.loadOrGenerateHardwareBacked(dataDir)
                val fileCrypto = EncryptedFileStore.loadOrCreateHardwareBacked(dataDir)
                val store = SqliteVaultStore.getInstance(appCtx, fileCrypto)
                val peers = store.listTrustedPeers()
                if (peers.isEmpty()) return@launch

                val devName = Build.MODEL?.ifBlank { "Android" } ?: "Android"
                val engine = SyncEngine(identity, devName, store, fileCrypto, opaqueBlobMode = true)

                val reachedHosts = mutableListOf<String>()
                var fanOutNeeded = false
                var localRev = prefs.getLong("sync_local_rev", 0L)

                for (tp in peers) {
                    if (!isActive) break
                    val host = tp.lastAddr?.substringBefore(":")?.removePrefix("/")?.trim().orEmpty()
                    if (host.isBlank() || host == "unknown") continue
                    val res = runCatching {
                        engine.syncWithPeer(
                            host = host,
                            port = DEFAULT_SYNC_PORT,
                            trustPeerNow = false,
                            selectiveCatalogOnly = true
                        )
                    }.getOrNull() ?: continue

                    if (res.trusted) {
                        if ((res.filesPulled > 0 || res.filesDeleted > 0) && reachedHosts.isNotEmpty()) {
                            fanOutNeeded = true
                        }
                        if ((res.filesPulled > 0 || res.filesDeleted > 0) && peers.size > 1) {
                            localRev += 1L
                            prefs.edit().putLong("sync_local_rev", localRev).apply()
                        }
                        prefs.edit()
                            .putLong("sync_peer_rev_${res.peerId}", localRev)
                            .putLong("sync_last_any_peer_rev", localRev)
                            .putLong("sync_last_connected_ms", System.currentTimeMillis())
                            .apply()
                        reachedHosts.add(host)
                    }
                }

                // 3-device mesh convergence pass if a later peer delivered new files
                if (fanOutNeeded && reachedHosts.size > 1 && isActive) {
                    for (host in reachedHosts.dropLast(1)) {
                        if (!isActive) break
                        val res = runCatching {
                            engine.syncWithPeer(
                                host = host,
                                port = DEFAULT_SYNC_PORT,
                                trustPeerNow = false,
                                selectiveCatalogOnly = true
                            )
                        }.getOrNull()
                        if (res != null && res.trusted) {
                            prefs.edit()
                                .putLong("sync_peer_rev_${res.peerId}", localRev)
                                .putLong("sync_last_any_peer_rev", localRev)
                                .putLong("sync_last_connected_ms", System.currentTimeMillis())
                                .apply()
                        }
                    }
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        SyncEngine.cancelActiveTransfer()
        return false
    }
}
