package dev.valise.android.network

import android.content.Context
import dev.valise.android.crypto.DEFAULT_SYNC_PORT
import dev.valise.android.sync.RustCoreBridge
import dev.valise.android.sync.SyncResult
import dev.valise.android.sync.toSyncResult
import uniffi.valise_uniffi.MobileInboundCallback
import uniffi.valise_uniffi.MobileSyncResult
import uniffi.valise_uniffi.ValiseMobileEngine

/**
 * Foreground TCP listener on :47747 active while Valise is open, powered directly by the shared
 * Rust `ValiseMobileEngine` inbound listener over UniFFI.
 *
 * Stays completely decoupled from mDNS Discoverable announcements (Stealth by default) and keeps
 * `pairingOpen = false` so untrusted LAN peers always require explicit SAS approval.
 */
object InboundSyncServer {
    private val lock = Any()
    private var foregroundActive = false
    private var activeEngine: ValiseMobileEngine? = null
    @Volatile
    private var onSessionUpdate: ((SyncResult?) -> Unit)? = null

    fun setForegroundActive(
        context: Context,
        active: Boolean,
        onUpdate: ((SyncResult?) -> Unit)? = null
    ) {
        synchronized(lock) {
            foregroundActive = active
            onSessionUpdate = if (active) onUpdate else null
            reconcileLocked(context.applicationContext)
        }
    }

    private fun reconcileLocked(appContext: Context) {
        if (foregroundActive && activeEngine == null) {
            startLocked(appContext)
        } else if (!foregroundActive && activeEngine != null) {
            stopLocked()
        }
    }

    private fun startLocked(appContext: Context) {
        val (engine, _, _) = RustCoreBridge.openForApp(appContext)
        val callback = object : MobileInboundCallback {
            override fun onSessionComplete(result: MobileSyncResult) {
                val mapped = result.toSyncResult()
                if (mapped.trusted) {
                    TrustedWifiGuard.recordCurrentWifiTrusted(appContext)
                }
                onSessionUpdate?.invoke(mapped)
            }
        }
        runCatching {
            engine.startInboundListener(
                port = DEFAULT_SYNC_PORT.toUShort(),
                pairingOpen = false,
                progressCb = null,
                inboundCb = callback
            )
            activeEngine = engine
        }
    }

    private fun stopLocked() {
        val eng = activeEngine
        activeEngine = null
        runCatching { eng?.stopInboundListener() }
    }
}
