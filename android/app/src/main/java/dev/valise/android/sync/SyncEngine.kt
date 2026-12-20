package dev.valise.android.sync

import dev.valise.android.crypto.EncryptedFileStore
import uniffi.valise_uniffi.MobileProgressCallback
import uniffi.valise_uniffi.MobileSyncResult
import uniffi.valise_uniffi.MobileTransferProgress
import uniffi.valise_uniffi.ValiseMobileEngine
import java.io.File
import java.io.InputStream
import java.util.UUID

private const val BLOBS_DIR = "blobs"
private const val STAGE_DIR = ".valise-stage"
private const val TRASH_DIR = ".valise-trash"
private const val TMP_PREFIX = ".valise-tmp."

data class DriveBrowserItem(
    val name: String,
    val relPath: String,
    val isDir: Boolean,
    val size: Long,
    val mtimeMs: Long,
    val isCached: Boolean,
    val isPinned: Boolean,
    val itemCount: Int = 0
)

data class TransferProgress(
    val active: Boolean = false,
    val phase: String = "idle",
    val peerName: String = "",
    val currentFile: String = "",
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedBps: Long = 0L
)

data class SyncResult(
    val peerId: String,
    val peerName: String,
    val sasCode: String,
    val trusted: Boolean,
    val peerIsBlindAnchor: Boolean = false,
    val filesPulled: Int = 0,
    val filesPushed: Int = 0,
    val filesDeleted: Int = 0,
    val conflicts: Int = 0,
    val resumedChunks: Int = 0,
    val bytesReceived: Long = 0L,
    val bytesSent: Long = 0L
)

internal fun MobileSyncResult.toSyncResult(): SyncResult = SyncResult(
    peerId = peerId,
    peerName = peerName,
    sasCode = sasCode,
    trusted = trusted,
    peerIsBlindAnchor = peerIsBlindAnchor,
    filesPulled = filesPulled.toInt(),
    filesPushed = filesPushed.toInt(),
    filesDeleted = filesDeleted.toInt(),
    conflicts = conflicts.toInt(),
    resumedChunks = resumedChunks.toInt(),
    bytesReceived = bytesReceived.toLong(),
    bytesSent = bytesSent.toLong()
)

/**
 * Thin Kotlin facade over the shared native Rust `ValiseMobileEngine` (via UniFFI).
 *
 * All wire protocol framing, Noise-style P-256 handshakes, FastCDC chunking, vector-clock
 * reconciliation, Zero-Knowledge Blind Anchor encryption, and VLS4 blob encryption execute
 * inside the single shared Rust `sovereign-sync` + `valise` core.
 */
class SyncEngine(
    val native: ValiseMobileEngine,
    private val vaultDir: File,
    private val fileCrypto: EncryptedFileStore? = null,
    private val importTmpDir: File = File(vaultDir, ".import-tmp")
) {
    companion object {
        @Volatile
        private var lastActiveEngine: ValiseMobileEngine? = null

        fun cancelActiveTransfer() {
            runCatching { lastActiveEngine?.cancelActiveTransfer() }
        }
    }

    init {
        lastActiveEngine = native
    }

    fun vaultKeyFingerprint(): String? = native.vaultKeyFingerprint()

    fun exportVaultKeyBase64(): String? = native.exportVaultKeyB64()

    fun importVaultKeyBase64(b64: String): String = native.importVaultKeyB64(b64)

    fun resolveCachedFile(relPath: String): File? {
        val path = native.resolveCachedBlobPath(relPath) ?: return null
        val f = File(path)
        return if (f.isFile) f else null
    }

    fun cachedStorageSummary(): Pair<Int, Long> {
        val s = native.cachedStorageSummary()
        return Pair(s.cachedFiles.toInt(), s.totalBytes.toLong())
    }

    fun clearUnpinnedCache(): Int = native.clearUnpinnedCache().toInt()

    /**
     * Travel/panic wipe: deletes ALL local cached encrypted blobs and offline pins without
     * generating delete tombstones (desktop & server copies remain completely untouched).
     */
    fun wipeAllCacheAndPins(): Int = native.wipeAllCacheAndPins().toInt()

    fun evictLocalCache(relPath: String) {
        native.evictLocalCache(relPath)
    }

    /**
     * One-time migration for legacy pre-v0.9.3 Android installs that stored mirrored paths inside
     * `filesDir/vault/` instead of opaque `blobs/<sha256>.vls`.
     */
    fun migrateLegacyMirroredFilesToBlobs() {
        if (!vaultDir.isDirectory) return
        val legacyTop = vaultDir.listFiles()?.filter { child ->
            child.name != BLOBS_DIR &&
                child.name != STAGE_DIR &&
                child.name != ".import-tmp" &&
                !child.name.startsWith(TMP_PREFIX)
        } ?: return
        if (legacyTop.isEmpty()) return

        for (entry in legacyTop) {
            if (entry.name == TRASH_DIR) {
                runCatching { entry.deleteRecursively() }
                continue
            }
            entry.walkTopDown().forEach { item ->
                val rel = runCatching { item.relativeTo(vaultDir).path.replace('\\', '/').trim('/') }.getOrNull()
                if (rel.isNullOrEmpty()) return@forEach
                if (item.isDirectory) {
                    runCatching { native.createFolder(rel) }
                } else if (item.isFile) {
                    runCatching {
                        val stream = if (fileCrypto != null) {
                            fileCrypto.openDecryptedStream(item)
                        } else {
                            item.inputStream().buffered()
                        }
                        stream.use { importStreamToVault(rel, it) }
                    }
                }
            }
            runCatching { entry.deleteRecursively() }
        }
    }

    fun createFolder(relPath: String): String = native.createFolder(relPath)

    /**
     * Streams plaintext bytes into a private temp file and hands it to the native Rust core for
     * FastCDC chunking + hardware-DEK VLS4 opaque blob encryption, deleting the temp file in `finally`.
     */
    fun importStreamToVault(relPath: String, input: InputStream): String {
        importTmpDir.mkdirs()
        val tmp = File(importTmpDir, "$TMP_PREFIX${UUID.randomUUID()}.bin")
        try {
            tmp.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            return native.importFileFromPath(tmp.absolutePath, relPath)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    fun browseDrive(currentDir: String, query: String = ""): List<DriveBrowserItem> =
        native.listDir(currentDir, query.ifBlank { null }).map { item ->
            DriveBrowserItem(
                name = item.name,
                relPath = item.relPath,
                isDir = item.isDir,
                size = item.size.toLong(),
                mtimeMs = item.mtimeMs,
                isCached = item.isCached,
                isPinned = item.isPinned,
                itemCount = item.itemCount.toInt()
            )
        }

    fun deleteDriveEntry(relPath: String) {
        native.deleteItem(relPath)
    }

    fun listAllFolderPaths(): List<String> = listOf("") + native.listAllFolders()

    fun renameDriveEntry(oldRelPath: String, newName: String): String =
        native.renameItem(oldRelPath, newName)

    fun moveDriveEntry(oldRelPath: String, targetDirRel: String): String =
        native.moveItem(oldRelPath, targetDirRel)

    fun syncWithPeer(
        host: String,
        port: Int,
        trustPeerNow: Boolean,
        selectiveCatalogOnly: Boolean = true,
        onlyRelPath: String? = null,
        onProgress: ((TransferProgress) -> Unit)? = null
    ): SyncResult {
        lastActiveEngine = native
        val cb = onProgress?.let { listener ->
            object : MobileProgressCallback {
                override fun onProgress(progress: MobileTransferProgress) {
                    listener(
                        TransferProgress(
                            active = progress.active,
                            phase = progress.phase,
                            peerName = progress.peerName,
                            currentFile = progress.currentFile,
                            bytesDone = progress.bytesDone.toLong(),
                            bytesTotal = progress.bytesTotal.toLong(),
                            speedBps = progress.speedBps.toLong()
                        )
                    )
                }
            }
        }
        return native.syncWithPeer(
            host = host,
            port = port.toUShort(),
            trustPeerNow = trustPeerNow,
            selectiveCatalogOnly = selectiveCatalogOnly,
            onlyRelPath = onlyRelPath,
            progressCb = cb
        ).toSyncResult()
    }
}
