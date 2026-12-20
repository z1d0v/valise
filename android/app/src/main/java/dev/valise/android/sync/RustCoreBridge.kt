package dev.valise.android.sync

import android.content.Context
import android.os.Build
import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import uniffi.valise_uniffi.MobileHardwareSigner
import uniffi.valise_uniffi.ValiseMobileEngine
import java.io.File

/**
 * Process-wide singleton holder for the native Rust UniFFI `ValiseMobileEngine`.
 *
 * Bridges Android's non-extractable hardware Keystore ECDSA P-256 identity (`MobileHardwareSigner`)
 * and hardware-wrapped VLS4 DEK into the shared `sovereign-sync` / `valise` Rust core, and
 * performs a one-time non-destructive migration of legacy paired peers & pins from `valise_state.db`.
 */
object RustCoreBridge {
    private val lock = Any()
    private val engines = mutableMapOf<String, ValiseMobileEngine>()

    fun getOrCreate(
        dataDir: File,
        vaultDir: File,
        deviceName: String,
        identity: DeviceIdentity,
        fileCrypto: EncryptedFileStore
    ): ValiseMobileEngine {
        val key = "${runCatching { dataDir.canonicalPath }.getOrDefault(dataDir.absolutePath)}|" +
            runCatching { vaultDir.canonicalPath }.getOrDefault(vaultDir.absolutePath)
        synchronized(lock) {
            engines[key]?.let { return it }
            val signer = object : MobileHardwareSigner {
                override fun signP1363(message: ByteArray): ByteArray = identity.signP1363(message)
            }
            val engine = ValiseMobileEngine(
                dataDir = dataDir.absolutePath,
                vaultDir = vaultDir.absolutePath,
                deviceName = deviceName,
                identityPubBytes = identity.publicKeyBytes,
                hardwareSigner = signer,
                vls4DekBytes = fileCrypto.exportDekBytes()
            )
            engines[key] = engine
            return engine
        }
    }

    /**
     * Convenience accessor for Android components (`MainActivity`, `InboundSyncServer`,
     * `SilentSyncJobService`) ensuring a single shared native engine & one-time migration.
     */
    fun openForApp(context: Context): Triple<ValiseMobileEngine, DeviceIdentity, EncryptedFileStore> {
        val appCtx = context.applicationContext
        val dataDir = File(appCtx.filesDir, "valise").apply { mkdirs() }
        val vaultDir = File(appCtx.filesDir, "vault").apply { mkdirs() }
        val identity = DeviceIdentity.loadOrGenerateHardwareBacked(dataDir)
        val fileCrypto = EncryptedFileStore.loadOrCreateHardwareBacked(dataDir)
        val devName = Build.MODEL?.ifBlank { "Android" } ?: "Android"
        val engine = getOrCreate(dataDir, vaultDir, devName, identity, fileCrypto)
        migrateLegacySqliteIfNeeded(appCtx, engine, fileCrypto)
        return Triple(engine, identity, fileCrypto)
    }

    /**
     * Seamlessly carries over existing paired devices and pinned offline paths from pre-0.10.0
     * Android installs so upgrading requires zero re-pairing.
     */
    private fun migrateLegacySqliteIfNeeded(
        appContext: Context,
        engine: ValiseMobileEngine,
        fileCrypto: EncryptedFileStore
    ) {
        val prefs = appContext.getSharedPreferences("valise_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("rust_core_migrated_v1", false)) return
        synchronized(lock) {
            if (prefs.getBoolean("rust_core_migrated_v1", false)) return
            val legacyDbFile = appContext.getDatabasePath("valise_state.db")
            if (legacyDbFile.isFile) {
                runCatching {
                    val legacy = SqliteVaultStore.getInstance(appContext, fileCrypto)
                    for (tp in legacy.listTrustedPeers()) {
                        engine.seedTrustedPeer(
                            deviceId = tp.deviceId,
                            deviceName = tp.deviceName,
                            identityPubB64 = tp.identityPubB64,
                            lastAddr = tp.lastAddr.orEmpty(),
                            isBlindAnchor = tp.isBlindAnchor
                        )
                    }
                    for (pin in legacy.listPinnedPaths()) {
                        engine.seedPinnedPath(pin)
                    }
                }
            }
            prefs.edit().putBoolean("rust_core_migrated_v1", true).apply()
        }
    }
}

/**
 * `VaultStoreApi` implementation backed directly by the native Rust `ValiseMobileEngine`.
 */
class RustVaultStore(
    private val engine: ValiseMobileEngine,
    private val vaultDir: File
) : VaultStoreApi {

    override fun listFolders(): List<FolderConfig> = listOf(
        FolderConfig(
            folderId = DEFAULT_VAULT_ID,
            label = "Vault",
            localPath = vaultDir.absolutePath,
            enabled = true,
            syncMode = "send_receive"
        )
    )

    override fun upsertFolder(folder: FolderConfig) {
        // Unified vault folder is managed natively by ValiseMobileEngine
    }

    override fun toggleFolder(folderId: String, enabled: Boolean) {}

    override fun removeFolder(folderId: String) {}

    override fun listTrustedPeers(): List<TrustedPeer> =
        engine.listTrustedPeers().map { p ->
            TrustedPeer(
                deviceId = p.deviceId,
                deviceName = p.deviceName,
                identityPubB64 = p.identityPubB64,
                lastAddr = p.lastAddr.ifBlank { null },
                isBlindAnchor = p.isBlindAnchor
            )
        }

    override fun getTrustedPeer(deviceId: String): TrustedPeer? =
        listTrustedPeers().firstOrNull { it.deviceId == deviceId }

    override fun upsertTrustedPeer(peer: TrustedPeer) {
        engine.seedTrustedPeer(
            deviceId = peer.deviceId,
            deviceName = peer.deviceName,
            identityPubB64 = peer.identityPubB64,
            lastAddr = peer.lastAddr.orEmpty(),
            isBlindAnchor = peer.isBlindAnchor
        )
    }

    override fun removeTrustedPeer(deviceId: String) {
        engine.removeTrustedPeer(deviceId)
    }

    override fun listPendingPairs(): List<PendingPair> =
        engine.listPendingPairs().map { p ->
            PendingPair(
                deviceId = p.deviceId,
                deviceName = p.deviceName,
                identityPubB64 = p.identityPubB64,
                sasCode = p.sasCode,
                remoteAddr = p.remoteAddr
            )
        }

    override fun recordPendingPair(p: PendingPair) {
        // Inbound pairing requests are recorded directly inside ValiseMobileEngine
    }

    override fun approvePendingPair(deviceId: String): TrustedPeer? =
        engine.approvePendingPair(deviceId)?.let { p ->
            TrustedPeer(
                deviceId = p.deviceId,
                deviceName = p.deviceName,
                identityPubB64 = p.identityPubB64,
                lastAddr = p.lastAddr.ifBlank { null },
                isBlindAnchor = p.isBlindAnchor
            )
        }

    override fun rejectPendingPair(deviceId: String) {
        engine.rejectPendingPair(deviceId)
    }

    override fun listFiles(folderId: String): List<FileRecord> =
        engine.listActiveCatalogFiles().map { f ->
            FileRecord(
                relPath = f.relPath,
                size = f.size.toLong(),
                mtimeMs = f.mtimeMs,
                mode = f.mode.toInt(),
                deleted = false,
                fileHash = f.fileHash
            )
        }

    override fun upsertFile(folderId: String, rec: FileRecord) {
        // Catalog mutations flow through SyncEngine -> ValiseMobileEngine
    }

    override fun listPinnedPaths(): Set<String> = engine.listPinnedPaths().toSet()

    override fun setPinned(relPath: String, pinned: Boolean) {
        engine.setPinned(relPath, pinned)
    }

    override fun logEvent(kind: String, message: String) {
        // Events are logged natively inside ValiseMobileEngine
    }

    override fun listEvents(): List<SyncEventRecord> =
        engine.listEvents(60u).map { ev ->
            SyncEventRecord(
                ts = ev.ts,
                kind = ev.kind,
                message = ev.message
            )
        }
}
