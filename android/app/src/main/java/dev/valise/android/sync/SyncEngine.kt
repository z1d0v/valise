package dev.valise.android.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import dev.valise.android.crypto.DeviceIdentity
import dev.valise.android.crypto.EncryptedFileStore
import dev.valise.android.crypto.EncryptedStream
import dev.valise.android.crypto.FRAME_TYPE_BLOCK
import dev.valise.android.crypto.FRAME_TYPE_CONTROL
import dev.valise.android.crypto.handshakeClient
import dev.valise.android.crypto.handshakeServer
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

private const val TRASH_DIR = ".valise-trash"
private const val STAGE_DIR = ".valise-stage"
private const val BLOBS_DIR = "blobs"
private const val TMP_PREFIX = ".valise-tmp."
private const val BLOCK_BATCH_SIZE = 32
private const val INDEX_BATCH_SIZE = 500
private const val CHUNK_LIST_BATCH_SIZE = 2000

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
    val filesPulled: Int = 0,
    val filesPushed: Int = 0,
    val filesDeleted: Int = 0,
    val conflicts: Int = 0,
    val resumedChunks: Int = 0,
    val bytesReceived: Long = 0L,
    val bytesSent: Long = 0L
)

private data class FolderOfferWire(
    @SerializedName("folder_id") val folderId: String,
    @SerializedName("label") val label: String,
    @SerializedName("sync_mode") val syncMode: String
)

private class TeeInputStream(
    private val src: InputStream,
    private val sink: OutputStream
) : InputStream() {
    override fun read(): Int {
        val b = src.read()
        if (b >= 0) sink.write(b)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = src.read(b, off, len)
        if (n > 0) sink.write(b, off, n)
        return n
    }
}

class SyncEngine(
    private val identity: DeviceIdentity,
    private val deviceName: String,
    private val store: VaultStoreApi,
    private val fileCrypto: EncryptedFileStore? = null,
    val opaqueBlobMode: Boolean = false
) {
    companion object {
        // Serializes concurrent foreground & inbound sessions across a 3-device mesh to prevent partial-sync races
        private val sessionLock = Any()
        private val cancelRequested = AtomicBoolean(false)
        @Volatile
        private var activeSocket: Socket? = null

        fun cancelActiveTransfer() {
            cancelRequested.set(true)
            runCatching { activeSocket?.close() }
        }
    }

    private fun checkNotCancelled() {
        if (cancelRequested.get()) {
            throw CancellationException("Transfer cancelled")
        }
    }

    private val gson = Gson()

    fun primaryVaultFolder(): FolderConfig? =
        store.listFolders().firstOrNull { it.folderId == DEFAULT_VAULT_ID }
            ?: store.listFolders().firstOrNull()

    private fun blobsDir(root: File): File = File(root, BLOBS_DIR)

    private fun blobFileForHash(root: File, fileHash: String): File? {
        if (fileHash.isEmpty() || !fileHash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        return File(blobsDir(root), "$fileHash.vls")
    }

    /**
     * Resolves the local storage File for a catalog record (opaque `blobs/<sha256>.vls` when
     * `opaqueBlobMode = true`, or mirrored path in legacy/test mode).
     */
    fun resolveLocalFile(folder: FolderConfig, rec: FileRecord): File? {
        if (rec.deleted || rec.isDirEntry()) return null
        val root = File(folder.localPath)
        return if (opaqueBlobMode) {
            blobFileForHash(root, rec.fileHash)
        } else {
            runCatching { safeResolve(root, rec.relPath) }.getOrNull()
        }
    }

    /**
     * Returns the locally cached encrypted File for `relPath` if present on disk, or null if remote-only.
     */
    fun resolveCachedFile(relPath: String): File? {
        val folder = primaryVaultFolder() ?: return null
        val clean = relPath.trim('/')
        if (clean.isEmpty()) return null
        val rec = store.listFiles(folder.folderId).firstOrNull { !it.deleted && it.relPath == clean }
        if (rec != null) {
            val f = resolveLocalFile(folder, rec)
            if (f != null && f.isFile) return f
        }
        if (!opaqueBlobMode) {
            val fallback = runCatching { safeResolve(File(folder.localPath), clean) }.getOrNull()
            if (fallback != null && fallback.isFile) return fallback
        }
        return null
    }

    /**
     * Returns (cachedFileCount, totalDiskBytes) across the primary vault.
     */
    fun cachedStorageSummary(): Pair<Int, Long> {
        val folder = primaryVaultFolder() ?: return Pair(0, 0L)
        val active = store.listFiles(folder.folderId).filter { !it.deleted && !it.isDirEntry() }
        var cachedCount = 0
        val uniqueFiles = linkedSetOf<String>()
        var totalBytes = 0L
        for (rec in active) {
            val f = resolveLocalFile(folder, rec)
            if (f != null && f.isFile) {
                cachedCount++
                if (uniqueFiles.add(f.absolutePath)) {
                    totalBytes += f.length()
                }
            }
        }
        return Pair(cachedCount, totalBytes)
    }

    /**
     * Removes unpinned cached blobs/files from local phone storage while keeping them in the catalog.
     */
    fun clearUnpinnedCache(): Int {
        val folder = primaryVaultFolder() ?: return 0
        val active = store.listFiles(folder.folderId).filter { !it.deleted && !it.isDirEntry() }
        val pins = store.listPinnedPaths()
        fun isPinned(rel: String): Boolean = rel in pins || pins.any { rel.startsWith("$it/") }

        if (opaqueBlobMode) {
            val pinnedHashes = active
                .filter { isPinned(it.relPath) }
                .map { it.fileHash }
                .toHashSet()
            var freed = 0
            val toDeleteBlobs = linkedSetOf<File>()
            for (rec in active) {
                if (isPinned(rec.relPath)) continue
                val f = resolveLocalFile(folder, rec)
                if (f != null && f.isFile) {
                    if (rec.fileHash !in pinnedHashes) {
                        toDeleteBlobs.add(f)
                        freed++
                    }
                }
            }
            toDeleteBlobs.forEach { runCatching { it.delete() } }
            return freed
        } else {
            var freed = 0
            for (rec in active) {
                if (isPinned(rec.relPath)) continue
                val f = resolveLocalFile(folder, rec)
                if (f != null && f.isFile) {
                    f.delete()
                    freed++
                }
            }
            return freed
        }
    }

    private fun gcUnreferencedBlobs(folder: FolderConfig) {
        if (!opaqueBlobMode) return
        val root = File(folder.localPath)
        val bDir = blobsDir(root)
        if (!bDir.isDirectory) return
        val activeHashes = store.listFiles(folder.folderId)
            .filter { !it.deleted && !it.isDirEntry() && it.fileHash.isNotEmpty() }
            .map { "${it.fileHash}.vls" }
            .toHashSet()
        bDir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.startsWith(TMP_PREFIX) && f.name !in activeHashes) {
                runCatching { f.delete() }
            }
        }
    }

    /**
     * One-time upgrade migration: converts any legacy mirrored folders/files inside Android's private
     * `filesDir/vault/` into opaque `blobs/<sha256>.vls` + encrypted catalog records, removing all
     * plaintext file/folder names from Android disk.
     */
    fun migrateLegacyMirroredFilesToBlobs() {
        if (!opaqueBlobMode) return
        val folder = primaryVaultFolder() ?: return
        val root = File(folder.localPath)
        if (!root.isDirectory) return
        blobsDir(root).mkdirs()

        val legacyTop = root.listFiles()?.filter { child ->
            child.name != BLOBS_DIR && child.name != STAGE_DIR && !child.name.startsWith(TMP_PREFIX)
        } ?: return
        if (legacyTop.isEmpty()) return

        val existingByPath = store.listFiles(folder.folderId).associateBy { it.relPath }

        for (entry in legacyTop) {
            if (entry.name == TRASH_DIR) {
                runCatching { entry.deleteRecursively() }
                continue
            }
            entry.walkTopDown().forEach { item ->
                val rel = runCatching { item.relativeTo(root).path.replace('\\', '/').trim('/') }.getOrNull()
                if (rel.isNullOrEmpty()) return@forEach
                if (item.isDirectory) {
                    val prev = existingByPath[rel]
                    if (prev == null || prev.deleted) {
                        val nextVer = if (prev != null) incrementVv(prev.version, identity.deviceId) else mapOf(identity.deviceId to 1L)
                        store.upsertFile(
                            folder.folderId,
                            FileRecord(
                                relPath = rel,
                                size = 0L,
                                mtimeMs = item.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                                mode = DIR_MODE,
                                deleted = false,
                                fileHash = DIR_MARKER_HASH,
                                chunks = emptyList(),
                                version = nextVer,
                                modifiedBy = identity.deviceId
                            )
                        )
                    }
                } else if (item.isFile) {
                    runCatching {
                        val mtime = item.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                        val input = if (fileCrypto != null) fileCrypto.openDecryptedStream(item) else item.inputStream().buffered()
                        input.use { stream ->
                            importStreamToVault(rel, stream, mtime)
                        }
                    }
                }
            }
            runCatching { entry.deleteRecursively() }
        }
    }

    /**
     * Creates a folder directly inside the encrypted vault catalog (zero plaintext folder created on disk in opaque mode).
     */
    fun createFolder(relPath: String): FileRecord {
        val folder = primaryVaultFolder() ?: throw IllegalStateException("Vault not initialized")
        val clean = relPath.trim('/')
        require(clean.isNotEmpty() && !clean.startsWith("/") && !clean.contains("..") && !clean.contains("\\")) {
            "Invalid folder path: $relPath"
        }
        val existing = store.listFiles(folder.folderId).associateBy { it.relPath }
        val prev = existing[clean]
        if (prev != null && !prev.deleted && prev.isDirEntry()) {
            return prev
        }
        val nextVer = if (prev != null) incrementVv(prev.version, identity.deviceId) else mapOf(identity.deviceId to 1L)
        val rec = FileRecord(
            relPath = clean,
            size = 0L,
            mtimeMs = System.currentTimeMillis(),
            mode = DIR_MODE,
            deleted = false,
            fileHash = DIR_MARKER_HASH,
            chunks = emptyList(),
            version = nextVer,
            modifiedBy = identity.deviceId
        )
        if (!opaqueBlobMode) {
            safeResolve(File(folder.localPath), clean).mkdirs()
        }
        store.upsertFile(folder.folderId, rec)
        return rec
    }

    /**
     * Streams plaintext bytes into the vault in a single pass:
     * computes FastCDC chunks + SHA-256 while writing an encrypted VLS1 opaque blob,
     * then records metadata in the encrypted catalog DB.
     */
    fun importStreamToVault(
        relPath: String,
        input: InputStream,
        mtimeMs: Long = System.currentTimeMillis()
    ): FileRecord {
        val folder = primaryVaultFolder() ?: throw IllegalStateException("Vault not initialized")
        val clean = relPath.trim('/')
        require(clean.isNotEmpty() && !clean.startsWith("/") && !clean.contains("..") && !clean.contains("\\")) {
            "Invalid file path: $relPath"
        }
        val root = File(folder.localPath)
        val existing = store.listFiles(folder.folderId).associateBy { it.relPath }
        val prev = existing[clean]

        if (opaqueBlobMode) {
            val bDir = blobsDir(root).apply { mkdirs() }
            val tmpBlob = File(bDir, "$TMP_PREFIX${UUID.randomUUID()}.vls")
            val chunked = try {
                val outStream = fileCrypto?.openEncryptingOutputStream(tmpBlob) ?: tmpBlob.outputStream().buffered()
                outStream.use { out ->
                    FastCdc.chunkStream(TeeInputStream(input, out))
                }
            } catch (t: Throwable) {
                runCatching { tmpBlob.delete() }
                throw t
            }
            val finalBlob = blobFileForHash(root, chunked.fileHash)
                ?: throw IllegalStateException("Invalid content hash")
            if (finalBlob.isFile) {
                tmpBlob.delete()
            } else {
                check(tmpBlob.renameTo(finalBlob)) { "Atomic blob rename failed" }
            }
            val nextVer = when {
                prev != null && !prev.deleted && prev.fileHash == chunked.fileHash -> prev.version
                prev != null -> incrementVv(prev.version, identity.deviceId)
                else -> mapOf(identity.deviceId to 1L)
            }
            val rec = FileRecord(
                relPath = clean,
                size = chunked.totalSize,
                mtimeMs = mtimeMs,
                mode = 420,
                deleted = false,
                fileHash = chunked.fileHash,
                chunks = chunked.chunks,
                version = nextVer,
                modifiedBy = identity.deviceId
            )
            store.upsertFile(folder.folderId, rec)
            return rec
        } else {
            val dst = safeResolve(root, clean)
            dst.parentFile?.mkdirs()
            val outStream = fileCrypto?.openEncryptingOutputStream(dst) ?: dst.outputStream().buffered()
            val chunked = outStream.use { out ->
                FastCdc.chunkStream(TeeInputStream(input, out))
            }
            dst.setLastModified(mtimeMs)
            val nextVer = when {
                prev != null && !prev.deleted && prev.fileHash == chunked.fileHash -> prev.version
                prev != null -> incrementVv(prev.version, identity.deviceId)
                else -> mapOf(identity.deviceId to 1L)
            }
            val rec = FileRecord(
                relPath = clean,
                size = chunked.totalSize,
                mtimeMs = dst.lastModified().takeIf { it > 0L } ?: mtimeMs,
                mode = 420,
                deleted = false,
                fileHash = chunked.fileHash,
                chunks = chunked.chunks,
                version = nextVer,
                modifiedBy = identity.deviceId
            )
            store.upsertFile(folder.folderId, rec)
            return rec
        }
    }

    /**
     * Build a Proton-Drive-style directory listing strictly from the encrypted synced catalog
     * (never walking OS directories in `opaqueBlobMode`).
     */
    fun browseDrive(currentDir: String, query: String = ""): List<DriveBrowserItem> {
        val folder = primaryVaultFolder() ?: return emptyList()
        val root = File(folder.localPath)
        val cleanDir = currentDir.trim('/')
        val prefix = if (cleanDir.isEmpty()) "" else "$cleanDir/"
        val qLower = query.trim().lowercase()
        val pins = store.listPinnedPaths()
        val files = store.listFiles(folder.folderId).filter { !it.deleted }

        fun pinnedFor(rel: String): Boolean = rel in pins || pins.any { rel.startsWith("$it/") }

        if (qLower.isNotEmpty()) {
            return files
                .filter { it.relPath.startsWith(prefix) && it.relPath.substringAfterLast('/').lowercase().contains(qLower) }
                .map { f ->
                    val isDir = f.isDirEntry()
                    val cached = if (isDir) true else (resolveLocalFile(folder, f)?.isFile == true)
                    DriveBrowserItem(
                        name = f.relPath.substringAfterLast('/'),
                        relPath = f.relPath,
                        isDir = isDir,
                        size = if (isDir) 0L else f.size,
                        mtimeMs = f.mtimeMs,
                        isCached = cached,
                        isPinned = pinnedFor(f.relPath)
                    )
                }
                .sortedWith(compareByDescending<DriveBrowserItem> { it.isDir }.thenBy { it.name.lowercase() })
        }

        val dirStats = linkedMapOf<String, MutableList<FileRecord>>()
        val dirMtime = mutableMapOf<String, Long>()
        val directFiles = mutableListOf<DriveBrowserItem>()

        for (f in files) {
            if (!f.relPath.startsWith(prefix)) continue
            val rest = f.relPath.removePrefix(prefix)
            if (f.isDirEntry()) {
                val childDirName = rest.substringBefore('/')
                if (childDirName.isNotEmpty()) {
                    dirStats.getOrPut(childDirName) { mutableListOf() }
                    dirMtime[childDirName] = maxOf(dirMtime[childDirName] ?: 0L, f.mtimeMs)
                }
                continue
            }
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                val childDirName = rest.substring(0, slash)
                dirStats.getOrPut(childDirName) { mutableListOf() }.add(f)
            } else {
                directFiles.add(
                    DriveBrowserItem(
                        name = rest,
                        relPath = f.relPath,
                        isDir = false,
                        size = f.size,
                        mtimeMs = f.mtimeMs,
                        isCached = resolveLocalFile(folder, f)?.isFile == true,
                        isPinned = pinnedFor(f.relPath)
                    )
                )
            }
        }

        // Only inspect raw filesystem dirs when NOT in opaque database-only mode
        if (!opaqueBlobMode) {
            val diskDir = if (cleanDir.isEmpty()) root else safeResolve(root, cleanDir)
            diskDir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name != TRASH_DIR && child.name != STAGE_DIR && child.name != BLOBS_DIR && !child.name.startsWith(TMP_PREFIX)) {
                    dirStats.putIfAbsent(child.name, mutableListOf())
                }
            }
        }

        val dirs = dirStats.map { (name, children) ->
            val rel = if (cleanDir.isEmpty()) name else "$cleanDir/$name"
            val allCached = children.isNotEmpty() && children.all { resolveLocalFile(folder, it)?.isFile == true }
            val fallbackMtime = if (opaqueBlobMode) (dirMtime[name] ?: 0L) else safeResolve(root, rel).lastModified()
            val maxMtime = children.maxOfOrNull { it.mtimeMs } ?: fallbackMtime
            DriveBrowserItem(
                name = name,
                relPath = rel,
                isDir = true,
                size = children.sumOf { it.size },
                mtimeMs = maxMtime,
                isCached = allCached,
                isPinned = pinnedFor(rel),
                itemCount = children.size
            )
        }.sortedBy { it.name.lowercase() }

        return dirs + directFiles.sortedBy { it.name.lowercase() }
    }

    fun deleteDriveEntry(relPath: String) {
        val folder = primaryVaultFolder() ?: return
        val root = File(folder.localPath)
        val clean = relPath.trim('/')
        val all = store.listFiles(folder.folderId)
        val matching = all.filter { !it.deleted && (it.relPath == clean || it.relPath.startsWith("$clean/")) }
        val isDir = matching.any { it.relPath.startsWith("$clean/") || (it.relPath == clean && it.isDirEntry()) } ||
            (!opaqueBlobMode && safeResolve(root, clean).isDirectory)

        if (isDir) {
            for (rec in matching) {
                if (!opaqueBlobMode && !rec.isDirEntry()) {
                    moveToTrash(root, rec.relPath)
                }
                store.upsertFile(
                    folder.folderId,
                    rec.copy(
                        deleted = true,
                        size = 0L,
                        fileHash = "",
                        chunks = emptyList(),
                        version = incrementVv(rec.version, identity.deviceId),
                        modifiedBy = identity.deviceId
                    )
                )
            }
            if (!opaqueBlobMode) {
                safeResolve(root, clean).deleteRecursively()
            }
        } else {
            if (!opaqueBlobMode) {
                moveToTrash(root, clean)
            }
            val prev = all.firstOrNull { it.relPath == clean }
            if (prev != null && !prev.deleted) {
                store.upsertFile(
                    folder.folderId,
                    prev.copy(
                        deleted = true,
                        size = 0L,
                        fileHash = "",
                        chunks = emptyList(),
                        version = incrementVv(prev.version, identity.deviceId),
                        modifiedBy = identity.deviceId
                    )
                )
            }
        }
        store.setPinned(clean, false)
        gcUnreferencedBlobs(folder)
        store.logEvent("delete", "Moved $clean to Trash")
    }

    /**
     * Evict a cached copy from Android's internal cache while keeping it in the catalog on your Server/PC!
     */
    fun evictLocalCache(relPath: String) {
        val folder = primaryVaultFolder() ?: return
        val clean = relPath.trim('/')
        store.setPinned(clean, false)
        val all = store.listFiles(folder.folderId).filter { !it.deleted && !it.isDirEntry() }
        val rec = all.firstOrNull { it.relPath == clean }
        if (opaqueBlobMode) {
            if (rec != null && rec.fileHash.isNotEmpty()) {
                val pins = store.listPinnedPaths()
                val pinnedElsewhere = all.any {
                    it.relPath != clean && it.fileHash == rec.fileHash &&
                        (it.relPath in pins || pins.any { p -> it.relPath.startsWith("$p/") })
                }
                if (!pinnedElsewhere) {
                    resolveLocalFile(folder, rec)?.let { if (it.isFile) it.delete() }
                }
            }
        } else {
            val f = safeResolve(File(folder.localPath), clean)
            if (f.isFile) f.delete()
        }
    }

    /**
     * List all active directory relative paths (including "" for root) for the Move-to picker.
     */
    fun listAllFolderPaths(): List<String> {
        val folder = primaryVaultFolder() ?: return listOf("")
        val root = File(folder.localPath)
        val dirs = linkedSetOf("")
        for (rec in store.listFiles(folder.folderId)) {
            if (rec.deleted) continue
            if (rec.isDirEntry()) {
                dirs.add(rec.relPath.trim('/'))
            } else if ('/' in rec.relPath) {
                var p = rec.relPath.substringBeforeLast('/')
                while (p.isNotEmpty()) {
                    dirs.add(p)
                    p = p.substringBeforeLast('/', "")
                }
            }
        }
        if (!opaqueBlobMode) {
            root.walkTopDown()
                .onEnter { dir ->
                    dir == root || (dir.name != TRASH_DIR && dir.name != STAGE_DIR && dir.name != BLOBS_DIR && !dir.name.startsWith(TMP_PREFIX))
                }
                .filter { it != root && it.isDirectory }
                .forEach { d ->
                    val rel = d.relativeTo(root).path.replace('\\', '/').trim('/')
                    if (rel.isNotEmpty()) dirs.add(rel)
                }
        }
        return dirs.sorted()
    }

    /**
     * Rename a file or folder in-place (preserves chunks & opaque blobs for zero-cost dedup across peers).
     */
    fun renameDriveEntry(oldRelPath: String, newName: String): String {
        val cleanOld = oldRelPath.trim('/')
        val cleanName = newName.trim().replace("/", "_").replace("\\", "_")
        require(cleanOld.isNotEmpty() && cleanName.isNotEmpty() && cleanName != "." && cleanName != "..") {
            "Invalid name"
        }
        val parent = cleanOld.substringBeforeLast('/', "")
        val newRel = if (parent.isEmpty()) cleanName else "$parent/$cleanName"
        if (newRel == cleanOld) return newRel
        return relocateDriveEntry(cleanOld, newRel)
    }

    /**
     * Move a file or folder into `targetDirRel` ("" for Drive root).
     */
    fun moveDriveEntry(oldRelPath: String, targetDirRel: String): String {
        val cleanOld = oldRelPath.trim('/')
        val cleanTarget = targetDirRel.trim('/')
        require(cleanOld.isNotEmpty()) { "Invalid source path" }
        val baseName = cleanOld.substringAfterLast('/')
        val newRel = if (cleanTarget.isEmpty()) baseName else "$cleanTarget/$baseName"
        if (newRel == cleanOld) return newRel
        require(newRel != cleanOld && !newRel.startsWith("$cleanOld/")) {
            "Cannot move a folder into itself"
        }
        return relocateDriveEntry(cleanOld, newRel)
    }

    private fun relocateDriveEntry(cleanOld: String, cleanNew: String): String {
        val folder = primaryVaultFolder() ?: throw IllegalStateException("Vault not initialized")
        val root = File(folder.localPath)
        val existingFiles = store.listFiles(folder.folderId)
        val existingByPath = existingFiles.associateBy { it.relPath }

        val targetExists = existingByPath[cleanNew]?.let { !it.deleted } == true ||
            (!opaqueBlobMode && safeResolve(root, cleanNew).exists())
        require(!targetExists) { "An item named '${cleanNew.substringAfterLast('/')}' already exists there" }

        val matching = existingFiles.filter { !it.deleted && (it.relPath == cleanOld || it.relPath.startsWith("$cleanOld/")) }
        val isDir = matching.any { it.relPath == cleanOld && it.isDirEntry() } ||
            matching.any { it.relPath.startsWith("$cleanOld/") } ||
            (!opaqueBlobMode && safeResolve(root, cleanOld).isDirectory)

        // 1. Move local file or directory on disk ONLY in non-opaque mirror mode (opaque blobs are content-addressed!)
        if (!opaqueBlobMode) {
            val src = safeResolve(root, cleanOld)
            val dst = safeResolve(root, cleanNew)
            if (src.exists()) {
                dst.parentFile?.mkdirs()
                if (!src.renameTo(dst)) {
                    if (src.isDirectory) {
                        src.copyRecursively(dst, overwrite = true)
                        src.deleteRecursively()
                    } else {
                        src.copyTo(dst, overwrite = true)
                        src.delete()
                    }
                }
            } else if (isDir) {
                dst.mkdirs()
            }
        }

        // 2. Update catalog records with new paths + tombstones for old paths (zero-cost chunk dedup on peer!)
        val pins = store.listPinnedPaths()
        if (matching.isNotEmpty()) {
            for (rec in matching) {
                val mappedRel = cleanNew + rec.relPath.removePrefix(cleanOld)
                val prevAtDest = existingByPath[mappedRel]
                val nextDestVer = if (prevAtDest != null) {
                    incrementVv(prevAtDest.version, identity.deviceId)
                } else {
                    mapOf(identity.deviceId to 1L)
                }
                store.upsertFile(
                    folder.folderId,
                    rec.copy(
                        relPath = mappedRel,
                        deleted = false,
                        version = nextDestVer,
                        modifiedBy = identity.deviceId
                    )
                )
                store.upsertFile(
                    folder.folderId,
                    rec.copy(
                        deleted = true,
                        size = 0L,
                        fileHash = "",
                        chunks = emptyList(),
                        version = incrementVv(rec.version, identity.deviceId),
                        modifiedBy = identity.deviceId
                    )
                )
                if (rec.relPath in pins) {
                    store.setPinned(rec.relPath, false)
                    store.setPinned(mappedRel, true)
                }
            }
        } else if (isDir) {
            store.upsertFile(
                folder.folderId,
                FileRecord(
                    relPath = cleanNew,
                    size = 0L,
                    mtimeMs = System.currentTimeMillis(),
                    mode = DIR_MODE,
                    deleted = false,
                    fileHash = DIR_MARKER_HASH,
                    chunks = emptyList(),
                    version = mapOf(identity.deviceId to 1L),
                    modifiedBy = identity.deviceId
                )
            )
        }
        if (cleanOld in pins) {
            store.setPinned(cleanOld, false)
            store.setPinned(cleanNew, true)
        }
        store.logEvent("move", "Moved $cleanOld → $cleanNew")
        return cleanNew
    }

    /**
     * Scans only locally present files in mirror mode (no-op in opaque database-only mode where
     * imports/folder creations update the encrypted catalog directly).
     */
    fun scanFolder(folder: FolderConfig, selectiveCatalogOnly: Boolean = false) {
        if (opaqueBlobMode) return
        val root = File(folder.localPath)
        root.mkdirs()
        val existing = store.listFiles(folder.folderId).associateBy { it.relPath }
        val seen = mutableSetOf<String>()

        root.walkTopDown()
            .onEnter { dir ->
                dir == root || (dir.name != TRASH_DIR && dir.name != STAGE_DIR && dir.name != BLOBS_DIR && !dir.name.startsWith(TMP_PREFIX))
            }
            .filter { it != root && (it.isDirectory || it.isFile) }
            .forEach { entry ->
                val rel = entry.relativeTo(root).path.replace('\\', '/')
                if (rel.isEmpty() || rel.startsWith(TMP_PREFIX) || rel.contains("/$TRASH_DIR/") || rel.startsWith("$TRASH_DIR/")
                    || rel.contains("/$STAGE_DIR/") || rel.startsWith("$STAGE_DIR/")
                    || rel.contains("/$BLOBS_DIR/") || rel.startsWith("$BLOBS_DIR/")
                ) {
                    return@forEach
                }
                seen.add(rel)
                val mtime = entry.lastModified()
                val prev = existing[rel]

                if (entry.isDirectory) {
                    if (prev != null && !prev.deleted && prev.isDirEntry()) {
                        return@forEach
                    }
                    val nextVer = if (prev != null) incrementVv(prev.version, identity.deviceId) else mapOf(identity.deviceId to 1L)
                    store.upsertFile(
                        folder.folderId,
                        FileRecord(
                            relPath = rel,
                            size = 0L,
                            mtimeMs = mtime,
                            mode = DIR_MODE,
                            deleted = false,
                            fileHash = DIR_MARKER_HASH,
                            chunks = emptyList(),
                            version = nextVer,
                            modifiedBy = identity.deviceId
                        )
                    )
                    return@forEach
                }

                val isEnc = fileCrypto?.isEncryptedFile(entry) == true
                if (prev != null && !prev.deleted && !prev.isDirEntry() && prev.mtimeMs == mtime && (isEnc || prev.size == entry.length())) {
                    return@forEach
                }
                val chunked = if (fileCrypto != null) {
                    fileCrypto.openDecryptedStream(entry).use { FastCdc.chunkStream(it) }
                } else {
                    FastCdc.chunkFile(entry)
                }
                val nextVer = when {
                    prev != null && !prev.deleted && prev.fileHash == chunked.fileHash -> prev.version
                    prev != null -> incrementVv(prev.version, identity.deviceId)
                    else -> mapOf(identity.deviceId to 1L)
                }
                store.upsertFile(
                    folder.folderId,
                    FileRecord(
                        relPath = rel,
                        size = chunked.totalSize,
                        mtimeMs = mtime,
                        mode = 420,
                        deleted = false,
                        fileHash = chunked.fileHash,
                        chunks = chunked.chunks,
                        version = nextVer,
                        modifiedBy = identity.deviceId
                    )
                )
            }

        if (!selectiveCatalogOnly) {
            for ((rel, prev) in existing) {
                if (!prev.deleted && rel !in seen) {
                    store.upsertFile(
                        folder.folderId,
                        prev.copy(
                            deleted = true,
                            size = 0L,
                            fileHash = "",
                            chunks = emptyList(),
                            version = incrementVv(prev.version, identity.deviceId),
                            modifiedBy = identity.deviceId
                        )
                    )
                }
            }
        }
    }

    private fun sendCtrl(stream: EncryptedStream, obj: Any) {
        stream.writeFrame(FRAME_TYPE_CONTROL, gson.toJson(obj).toByteArray(Charsets.UTF_8))
    }

    private fun recvCtrl(stream: EncryptedStream): JsonObject {
        val (ft, body) = stream.readFrame()
        require(ft == FRAME_TYPE_CONTROL) { "Expected control frame, got $ft" }
        return JsonParser.parseString(String(body, Charsets.UTF_8)).asJsonObject
    }

    private fun encodeBlockFrame(hash: String, data: ByteArray): ByteArray {
        val hb = hash.toByteArray(Charsets.UTF_8)
        val bb = ByteBuffer.allocate(2 + hb.size + data.size)
        bb.putShort(hb.size.toShort())
        bb.put(hb)
        bb.put(data)
        return bb.array()
    }

    private fun decodeBlockFrame(frame: ByteArray): Pair<String, ByteArray> {
        val hlen = ByteBuffer.wrap(frame, 0, 2).short.toInt() and 0xffff
        val hash = String(frame, 2, hlen, Charsets.UTF_8)
        val data = frame.copyOfRange(2 + hlen, frame.size)
        return Pair(hash, data)
    }

    private fun safeResolve(root: File, relPath: String): File {
        require(relPath.isNotEmpty() && !relPath.startsWith("/") && !relPath.contains("..") && !relPath.contains("\\")) {
            "Unsafe relative path: $relPath"
        }
        return File(root, relPath)
    }

    private fun stageChunkFile(stageDir: File, hash: String): File {
        require(hash.isNotEmpty() && hash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            "Invalid chunk hash: $hash"
        }
        return File(stageDir, "$hash.chk")
    }

    private fun expectedStagedLen(plainLen: Int): Long =
        if (fileCrypto != null) plainLen.toLong() + 32L else plainLen.toLong()

    private fun writeStagedChunk(stageDir: File, hash: String, bytes: ByteArray) {
        stageDir.mkdirs()
        val dst = stageChunkFile(stageDir, hash)
        val tmp = File(stageDir, "$TMP_PREFIX${UUID.randomUUID()}")
        val payload = fileCrypto?.encryptBytes(bytes) ?: bytes
        tmp.writeBytes(payload)
        if (dst.exists()) dst.delete()
        tmp.renameTo(dst)
    }

    private fun readStagedChunk(file: File): ByteArray {
        val raw = file.readBytes()
        return fileCrypto?.decryptBytes(raw) ?: raw
    }

    private fun moveToTrash(root: File, relPath: String) {
        val src = safeResolve(root, relPath)
        if (!src.exists()) return
        val dst = File(File(File(root, TRASH_DIR), (System.currentTimeMillis() / 1000).toString()), relPath)
        dst.parentFile?.mkdirs()
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun makeConflictPath(relPath: String, modBy: String): String {
        val shortId = modBy.take(6)
        val ts = System.currentTimeMillis() / 1000
        val idx = relPath.lastIndexOf('/')
        val dir = if (idx >= 0) relPath.substring(0, idx) else ""
        val name = if (idx >= 0) relPath.substring(idx + 1) else relPath
        val dot = name.lastIndexOf('.')
        val conflictName = if (dot > 0) {
            "${name.substring(0, dot)}.sync-conflict-$ts-$shortId.${name.substring(dot + 1)}"
        } else {
            "$name.sync-conflict-$ts-$shortId"
        }
        return if (dir.isEmpty()) conflictName else "$dir/$conflictName"
    }

    private data class PullMetrics(
        val pulled: Int,
        val deleted: Int,
        val conflicts: Int,
        val resumed: Int,
        val bytesRx: Long
    )

    private fun runPullPhase(
        enc: EncryptedStream,
        peerName: String,
        shared: List<FolderConfig>,
        selectiveCatalogOnly: Boolean,
        onlyRelPath: String?,
        onProgress: (TransferProgress) -> Unit
    ): PullMetrics {
        var pulled = 0
        var deleted = 0
        var conflicts = 0
        var resumed = 0
        var bytesRx = 0L
        val startedMs = System.currentTimeMillis()

        for (folder in shared) {
            onProgress(
                TransferProgress(
                    active = true,
                    phase = "syncing",
                    peerName = peerName,
                    currentFile = "Syncing catalog…"
                )
            )
            // 1. Receive lightweight catalog metadata in bounded batches (chunks omitted)
            val remoteEntries = mutableListOf<FileRecord>()
            while (true) {
                val idxMsg = recvCtrl(enc)
                val msgType = idxMsg.get("type")?.asString
                require(msgType == "folder_index") { "Expected folder_index, got $msgType" }
                idxMsg.getAsJsonArray("entries")?.forEach { el ->
                    remoteEntries.add(gson.fromJson(el, FileRecord::class.java))
                }
                if (idxMsg.get("has_more")?.asBoolean != true) break
            }

            if (folder.syncMode == "send_only") {
                sendCtrl(enc, mapOf("type" to "request_file_chunks", "folder_id" to folder.folderId, "rel_paths" to emptyList<String>()))
                val doneChunks = recvCtrl(enc)
                require(doneChunks.get("type")?.asString == "file_chunks_complete") { "Expected file_chunks_complete" }
                sendCtrl(enc, mapOf("type" to "request_blocks", "folder_id" to folder.folderId, "hashes" to emptyList<String>()))
                recvCtrl(enc)
                continue
            }

            val localMap = store.listFiles(folder.folderId).associateBy { it.relPath }
            val root = File(folder.localPath)
            val stageDir = File(root, STAGE_DIR)
            val localByHash = mutableMapOf<String, FileRecord>()
            for (f in localMap.values) {
                if (!f.deleted && !f.isDirEntry() && f.fileHash.isNotEmpty() && f.chunks.isNotEmpty()) {
                    localByHash.putIfAbsent(f.fileHash, f)
                }
            }

            val toPull = mutableListOf<Triple<FileRecord, FileRecord?, Boolean>>()
            val toDelete = mutableListOf<FileRecord>()

            fun isLocalPresent(rec: FileRecord?): Boolean =
                rec != null && resolveLocalFile(folder, rec)?.isFile == true

            fun shouldDownloadBytes(relPath: String, localRec: FileRecord?): Boolean {
                if (onlyRelPath != null) return relPath == onlyRelPath || relPath.startsWith("$onlyRelPath/")
                if (!selectiveCatalogOnly) return true
                return store.isPathPinned(relPath) || isLocalPresent(localRec)
            }

            store.runInTransaction {
                for (remote in remoteEntries) {
                    val local = localMap[remote.relPath]

                    // Directories take 0 bytes — always track in encrypted catalog regardless of selectiveCatalogOnly!
                    if (remote.isDirEntry() && !remote.deleted) {
                        val shouldApply = when {
                            local == null -> true
                            local.deleted -> compareVv(local.version, remote.version) != VvOrdering.LOCAL_DOMINATES
                            else -> {
                                val merged = mergeVv(local.version, remote.version)
                                if (merged != local.version) store.upsertFile(folder.folderId, local.copy(version = merged))
                                if (!opaqueBlobMode) safeResolve(root, remote.relPath).mkdirs()
                                false
                            }
                        }
                        if (shouldApply) {
                            if (!opaqueBlobMode) safeResolve(root, remote.relPath).mkdirs()
                            val merged = if (local != null) mergeVv(local.version, remote.version) else remote.version
                            store.upsertFile(folder.folderId, remote.copy(version = merged))
                        }
                        continue
                    }

                    val wantBytes = shouldDownloadBytes(remote.relPath, local)

                    if (local == null) {
                        if (remote.deleted) {
                            store.upsertFile(folder.folderId, remote)
                        } else if (wantBytes) {
                            toPull.add(Triple(remote, null, false))
                        } else {
                            store.upsertFile(folder.folderId, remote)
                        }
                    } else if (local.deleted == remote.deleted && local.fileHash == remote.fileHash) {
                        val merged = mergeVv(local.version, remote.version)
                        if (merged != local.version) store.upsertFile(folder.folderId, local.copy(version = merged))
                        if (!remote.deleted && wantBytes && !isLocalPresent(local)) {
                            toPull.add(Triple(remote, local, false))
                        }
                    } else {
                        when (compareVv(local.version, remote.version)) {
                            VvOrdering.EQUAL, VvOrdering.LOCAL_DOMINATES -> {}
                            VvOrdering.REMOTE_DOMINATES -> {
                                if (remote.deleted) {
                                    toDelete.add(remote)
                                } else if (wantBytes) {
                                    toPull.add(Triple(remote, local, false))
                                } else {
                                    store.upsertFile(folder.folderId, remote)
                                }
                            }
                            VvOrdering.CONCURRENT -> {
                                if (local.deleted && !remote.deleted) {
                                    if (wantBytes) {
                                        toPull.add(Triple(remote, local, false))
                                    } else {
                                        store.upsertFile(folder.folderId, remote)
                                    }
                                } else if (!local.deleted && remote.deleted) {
                                    val nextV = incrementVv(mergeVv(local.version, remote.version), identity.deviceId)
                                    store.upsertFile(folder.folderId, local.copy(version = nextV, modifiedBy = identity.deviceId))
                                } else if (wantBytes) {
                                    toPull.add(Triple(remote, local, true))
                                } else {
                                    store.upsertFile(folder.folderId, remote)
                                }
                            }
                        }
                    }
                }
            }

            // 2. Lazily request chunk lists ONLY for files we actually need to download right now
            val needChunksPaths = linkedSetOf<String>()
            for ((remote, _, _) in toPull) {
                val alreadyHasBlob = opaqueBlobMode && blobFileForHash(root, remote.fileHash)?.isFile == true
                if (remote.size > 0L && !alreadyHasBlob) {
                    needChunksPaths.add(remote.relPath)
                }
            }
            sendCtrl(
                enc,
                mapOf(
                    "type" to "request_file_chunks",
                    "folder_id" to folder.folderId,
                    "rel_paths" to needChunksPaths.toList()
                )
            )

            val remoteChunksMap = mutableMapOf<String, MutableList<ChunkMeta>>()
            while (true) {
                val msg = recvCtrl(enc)
                when (val t = msg.get("type")?.asString) {
                    "file_chunks" -> {
                        val rp = msg.get("rel_path").asString
                        val list = remoteChunksMap.getOrPut(rp) { mutableListOf() }
                        msg.getAsJsonArray("chunks")?.forEach { el ->
                            list.add(gson.fromJson(el, ChunkMeta::class.java))
                        }
                    }
                    "file_chunks_complete" -> break
                    "error" -> throw IllegalStateException("Peer chunk list error: ${msg.get("message")?.asString}")
                    else -> throw IllegalStateException("Expected file_chunks or file_chunks_complete, got $t")
                }
            }

            // Attach received chunks and build local chunk index ONLY if wire blocks are needed
            val localChunks = mutableMapOf<String, Pair<File, ChunkMeta>>()
            if (needChunksPaths.isNotEmpty()) {
                for (f in localMap.values) {
                    val localFile = resolveLocalFile(folder, f)
                    if (!f.deleted && localFile != null && localFile.isFile) {
                        for (c in f.chunks) localChunks.putIfAbsent(c.hash, Pair(localFile, c))
                    }
                }
            }

            val neededOrder = mutableListOf<String>()
            val neededSeen = hashSetOf<String>()
            var bytesTotal = 0L

            val resolvedPull = toPull.map { (remote, local, isConflict) ->
                val resolvedChunks = remoteChunksMap[remote.relPath]
                    ?: localByHash[remote.fileHash]?.chunks
                    ?: remote.chunks
                val withChunks = remote.copy(chunks = resolvedChunks)
                val alreadyHasBlob = opaqueBlobMode && blobFileForHash(root, withChunks.fileHash)?.isFile == true
                if (!alreadyHasBlob) {
                    for (c in withChunks.chunks) {
                        if (c.hash in localChunks) continue
                        val staged = stageChunkFile(stageDir, c.hash)
                        if (staged.isFile && staged.length() == expectedStagedLen(c.len)) {
                            resumed++
                            continue
                        }
                        if (neededSeen.add(c.hash)) {
                            neededOrder.add(c.hash)
                            bytesTotal += c.len
                        }
                    }
                }
                Triple(withChunks, local, isConflict)
            }

            // Stream missing chunks directly to encrypted disk staging dir in bounded batches
            var folderRx = 0L
            for (batch in neededOrder.chunked(BLOCK_BATCH_SIZE)) {
                checkNotCancelled()
                sendCtrl(enc, mapOf("type" to "request_blocks", "folder_id" to folder.folderId, "hashes" to batch))
                while (true) {
                    checkNotCancelled()
                    val (ft, body) = enc.readFrame()
                    if (ft == FRAME_TYPE_BLOCK) {
                        val (hash, bytes) = decodeBlockFrame(body)
                        require(FastCdc.sha256Hex(bytes) == hash) { "Corrupted block $hash" }
                        writeStagedChunk(stageDir, hash, bytes)
                        bytesRx += bytes.size
                        folderRx += bytes.size
                        val elapsedSec = ((System.currentTimeMillis() - startedMs).coerceAtLeast(50L)) / 1000.0
                        onProgress(
                            TransferProgress(
                                active = true,
                                phase = "pulling",
                                peerName = peerName,
                                currentFile = onlyRelPath?.substringAfterLast('/') ?: "${toPull.size} file(s)",
                                bytesDone = folderRx,
                                bytesTotal = bytesTotal,
                                speedBps = (bytesRx / elapsedSec).toLong()
                            )
                        )
                    } else {
                        val ctrl = JsonParser.parseString(String(body, Charsets.UTF_8)).asJsonObject
                        if (ctrl.get("type")?.asString == "blocks_complete") break
                        throw IllegalStateException("Unexpected frame during blocks: $ctrl")
                    }
                }
            }

            sendCtrl(enc, mapOf("type" to "request_blocks", "folder_id" to folder.folderId, "hashes" to emptyList<String>()))
            recvCtrl(enc)

            if (toDelete.isNotEmpty()) {
                store.runInTransaction {
                    for (del in toDelete.sortedByDescending { it.relPath.length }) {
                        if (!opaqueBlobMode) {
                            val target = safeResolve(root, del.relPath)
                            if (del.isDirEntry() || target.isDirectory) {
                                target.delete()
                            } else {
                                moveToTrash(root, del.relPath)
                            }
                        }
                        store.upsertFile(folder.folderId, del)
                        deleted++
                        store.logEvent("delete", "Removed ${del.relPath}")
                    }
                }
            }

            for ((remote, local, isConflict) in resolvedPull) {
                val targetRel = if (isConflict && local != null && isLocalPresent(local)) {
                    val remoteWins = remote.mtimeMs > local.mtimeMs ||
                        (remote.mtimeMs == local.mtimeMs && remote.modifiedBy > local.modifiedBy)
                    conflicts++
                    if (remoteWins) {
                        val conflictRel = makeConflictPath(local.relPath, identity.deviceId)
                        if (!opaqueBlobMode) {
                            val src = safeResolve(root, local.relPath)
                            val dst = safeResolve(root, conflictRel)
                            if (src.exists()) {
                                dst.parentFile?.mkdirs()
                                src.copyTo(dst, overwrite = true)
                            }
                        }
                        store.upsertFile(
                            folder.folderId,
                            local.copy(relPath = conflictRel, version = mapOf(identity.deviceId to 1L))
                        )
                        store.logEvent("conflict", "Conflict on ${remote.relPath}")
                        remote.relPath
                    } else {
                        val keptV = incrementVv(mergeVv(local.version, remote.version), identity.deviceId)
                        store.upsertFile(folder.folderId, local.copy(version = keptV, modifiedBy = identity.deviceId))
                        val conflictRel = makeConflictPath(remote.relPath, remote.modifiedBy)
                        store.logEvent("conflict", "Conflict on ${remote.relPath}")
                        conflictRel
                    }
                } else {
                    remote.relPath
                }

                val dstFile = if (opaqueBlobMode) {
                    blobsDir(root).mkdirs()
                    blobFileForHash(root, remote.fileHash)
                        ?: throw IllegalStateException("Invalid file hash for $targetRel")
                } else {
                    safeResolve(root, targetRel)
                }

                if (!(opaqueBlobMode && dstFile.isFile)) {
                    dstFile.parentFile?.mkdirs()
                    val tmpFile = File(dstFile.parentFile, "$TMP_PREFIX${UUID.randomUUID()}")
                    val md = MessageDigest.getInstance("SHA-256")
                    val outStream = fileCrypto?.openEncryptingOutputStream(tmpFile) ?: tmpFile.outputStream()
                    outStream.use { out ->
                        for (c in remote.chunks) {
                            val staged = stageChunkFile(stageDir, c.hash)
                            val bytes = if (staged.isFile) {
                                readStagedChunk(staged)
                            } else {
                                val (srcFile, meta) = localChunks[c.hash]
                                    ?: throw IllegalStateException("Missing chunk ${c.hash}")
                                if (fileCrypto != null) fileCrypto.readDecryptedSlice(srcFile, meta.offset, meta.len)
                                else FastCdc.readChunkSlice(srcFile, meta.offset, meta.len)
                            }
                            md.update(bytes)
                            out.write(bytes)
                        }
                    }
                    val actualHash = md.digest().joinToString("") { "%02x".format(it) }
                    if (actualHash != remote.fileHash) {
                        tmpFile.delete()
                        throw IllegalStateException("Integrity mismatch for $targetRel")
                    }
                    tmpFile.setLastModified(remote.mtimeMs)
                    if (dstFile.exists()) dstFile.delete()
                    check(tmpFile.renameTo(dstFile)) { "Atomic rename failed for $targetRel" }
                }

                val finalVersion = when {
                    isConflict && local != null && targetRel == remote.relPath ->
                        incrementVv(mergeVv(local.version, remote.version), identity.deviceId)
                    isConflict -> mapOf(identity.deviceId to 1L)
                    else -> remote.version
                }
                store.upsertFile(folder.folderId, remote.copy(relPath = targetRel, version = finalVersion))
                pulled++
                store.logEvent("pull", "Downloaded $targetRel")
            }

            if (stageDir.exists()) stageDir.deleteRecursively()
            gcUnreferencedBlobs(folder)
        }

        sendCtrl(
            enc,
            mapOf(
                "type" to "sync_done",
                "files_pulled" to pulled,
                "files_deleted" to deleted,
                "conflicts" to conflicts,
                "bytes_received" to bytesRx
            )
        )
        return PullMetrics(pulled, deleted, conflicts, resumed, bytesRx)
    }

    private fun runPushPhase(
        enc: EncryptedStream,
        peerName: String,
        shared: List<FolderConfig>,
        selectiveCatalogOnly: Boolean,
        onProgress: (TransferProgress) -> Unit
    ): Pair<Int, Long> {
        var bytesTx = 0L
        val startedMs = System.currentTimeMillis()

        for (folder in shared) {
            scanFolder(folder, selectiveCatalogOnly)
            val root = File(folder.localPath)
            val entries = if (folder.syncMode == "receive_only") {
                emptyList()
            } else {
                store.listFiles(folder.folderId).filter {
                    it.deleted ||
                        (it.isDirEntry() && (opaqueBlobMode || safeResolve(root, it.relPath).isDirectory)) ||
                        (resolveLocalFile(folder, it)?.isFile == true) ||
                        it.modifiedBy == identity.deviceId
                }
            }

            // 1. Stream lightweight catalog metadata in bounded batches (chunks omitted)
            val metaEntries = entries.map { it.copy(chunks = emptyList()) }
            if (metaEntries.isEmpty()) {
                sendCtrl(
                    enc,
                    mapOf(
                        "type" to "folder_index",
                        "folder_id" to folder.folderId,
                        "entries" to emptyList<FileRecord>(),
                        "has_more" to false
                    )
                )
            } else {
                val batches = metaEntries.chunked(INDEX_BATCH_SIZE)
                batches.forEachIndexed { idx, batch ->
                    sendCtrl(
                        enc,
                        mapOf(
                            "type" to "folder_index",
                            "folder_id" to folder.folderId,
                            "entries" to batch,
                            "has_more" to (idx + 1 < batches.size)
                        )
                    )
                }
            }

            // 2. Lazily stream chunk lists ONLY for requested files
            val reqChunksMsg = recvCtrl(enc)
            require(reqChunksMsg.get("type")?.asString == "request_file_chunks") {
                "Expected request_file_chunks, got ${reqChunksMsg.get("type")?.asString}"
            }
            val reqPaths = reqChunksMsg.getAsJsonArray("rel_paths")?.map { it.asString }.orEmpty()
            val entriesByPath = entries.associateBy { it.relPath }
            val chunkIdx = mutableMapOf<String, Triple<File, String, ChunkMeta>>()
            var fullIndexBuilt = false

            for (rp in reqPaths) {
                val f = entriesByPath[rp] ?: continue
                if (f.deleted || f.chunks.isEmpty()) continue
                val srcFile = resolveLocalFile(folder, f)
                if (srcFile != null && srcFile.isFile) {
                    for (c in f.chunks) chunkIdx.putIfAbsent(c.hash, Triple(srcFile, f.relPath, c))
                }
                for (batch in f.chunks.chunked(CHUNK_LIST_BATCH_SIZE)) {
                    sendCtrl(
                        enc,
                        mapOf(
                            "type" to "file_chunks",
                            "folder_id" to folder.folderId,
                            "rel_path" to rp,
                            "chunks" to batch
                        )
                    )
                }
            }
            sendCtrl(enc, mapOf("type" to "file_chunks_complete", "folder_id" to folder.folderId))

            // 3. Stream requested blocks in bounded batches
            while (true) {
                val reqMsg = recvCtrl(enc)
                val requested = reqMsg.getAsJsonArray("hashes").map { it.asString }
                if (requested.isEmpty()) {
                    sendCtrl(
                        enc,
                        mapOf("type" to "blocks_complete", "folder_id" to folder.folderId, "sent_count" to 0, "missing_hashes" to emptyList<String>())
                    )
                    break
                }

                if (!fullIndexBuilt && requested.any { it !in chunkIdx }) {
                    for (f in entries) {
                        val srcFile = resolveLocalFile(folder, f)
                        if (!f.deleted && srcFile != null && srcFile.isFile) {
                            for (c in f.chunks) chunkIdx.putIfAbsent(c.hash, Triple(srcFile, f.relPath, c))
                        }
                    }
                    fullIndexBuilt = true
                }

                var sent = 0
                val missing = mutableListOf<String>()
                for (h in requested) {
                    checkNotCancelled()
                    val loc = chunkIdx[h]
                    if (loc != null) {
                        val (srcFile, relPath, meta) = loc
                        val bytes = if (fileCrypto != null) {
                            fileCrypto.readDecryptedSlice(srcFile, meta.offset, meta.len)
                        } else {
                            FastCdc.readChunkSlice(srcFile, meta.offset, meta.len)
                        }
                        bytesTx += bytes.size
                        enc.writeFrame(FRAME_TYPE_BLOCK, encodeBlockFrame(h, bytes))
                        sent++
                        val elapsedSec = ((System.currentTimeMillis() - startedMs).coerceAtLeast(50L)) / 1000.0
                        onProgress(
                            TransferProgress(
                                active = true,
                                phase = "pushing",
                                peerName = peerName,
                                currentFile = relPath.substringAfterLast('/'),
                                bytesDone = bytesTx,
                                bytesTotal = bytesTx,
                                speedBps = (bytesTx / elapsedSec).toLong()
                            )
                        )
                    } else {
                        missing.add(h)
                    }
                }
                sendCtrl(
                    enc,
                    mapOf("type" to "blocks_complete", "folder_id" to folder.folderId, "sent_count" to sent, "missing_hashes" to missing)
                )
            }
        }

        val peerDone = recvCtrl(enc)
        val pushed = peerDone.get("files_pulled")?.asInt ?: 0
        return Pair(pushed, bytesTx)
    }

    /**
     * Outbound sync over LAN or Wi-Fi Direct.
     */
    fun syncWithPeer(
        host: String,
        port: Int,
        trustPeerNow: Boolean = false,
        selectiveCatalogOnly: Boolean = false,
        onlyRelPath: String? = null,
        onProgress: (TransferProgress) -> Unit = {}
    ): SyncResult = synchronized(sessionLock) {
        cancelRequested.set(false)
        val socket = Socket()
        activeSocket = socket
        try {
            socket.connect(InetSocketAddress(host, port), 5000)
            socket.soTimeout = 60_000
        } catch (t: Throwable) {
            if (activeSocket === socket) activeSocket = null
            runCatching { socket.close() }
            throw t
        }

        val (enc, peerInfo) = handshakeClient(socket, identity, deviceName)
        try {
            val serverTrust = recvCtrl(enc)
            val serverTrusted = serverTrust.get("trusted")?.asBoolean == true

            val pubB64 = Base64.getEncoder().encodeToString(peerInfo.identityPub)
            val existing = store.getTrustedPeer(peerInfo.deviceId)
            val localTrusted = when {
                existing != null -> {
                    require(existing.identityPubB64 == pubB64) { "SECURITY ALERT: Peer key mismatch!" }
                    store.upsertTrustedPeer(existing.copy(deviceName = peerInfo.deviceName, lastAddr = "$host:$port"))
                    true
                }
                trustPeerNow -> {
                    store.upsertTrustedPeer(TrustedPeer(peerInfo.deviceId, peerInfo.deviceName, pubB64, "$host:$port"))
                    store.logEvent("paired", "Paired with ${peerInfo.deviceName}")
                    true
                }
                else -> {
                    store.recordPendingPair(PendingPair(peerInfo.deviceId, peerInfo.deviceName, pubB64, peerInfo.sasCode, "$host:$port"))
                    false
                }
            }

            sendCtrl(
                enc,
                mapOf(
                    "type" to "trust_status",
                    "trusted" to localTrusted,
                    "pairing_pending" to !localTrusted,
                    "message" to if (localTrusted) "trusted" else "Code ${peerInfo.sasCode}"
                )
            )

            if (!localTrusted || !serverTrusted) {
                return SyncResult(peerInfo.deviceId, peerInfo.deviceName, peerInfo.sasCode, trusted = false)
            }

            val enabledFolders = store.listFolders().filter { it.enabled }
            sendCtrl(
                enc,
                mapOf("type" to "folder_list", "folders" to enabledFolders.map { FolderOfferWire(it.folderId, it.label, it.syncMode) })
            )
            val srvFolderMsg = recvCtrl(enc)
            val srvIds = srvFolderMsg.getAsJsonArray("folders").map { it.asJsonObject.get("folder_id").asString }.toSet()
            val shared = enabledFolders.filter { it.folderId in srvIds }.sortedBy { it.folderId }
            shared.forEach { scanFolder(it, selectiveCatalogOnly) }

            val pull = runPullPhase(enc, peerInfo.deviceName, shared, selectiveCatalogOnly, onlyRelPath, onProgress)
            val (pushed, bytesTx) = runPushPhase(enc, peerInfo.deviceName, shared, selectiveCatalogOnly, onProgress)
            onProgress(TransferProgress(active = false, phase = "idle"))

            return SyncResult(
                peerId = peerInfo.deviceId,
                peerName = peerInfo.deviceName,
                sasCode = peerInfo.sasCode,
                trusted = true,
                filesPulled = pull.pulled,
                filesPushed = pushed,
                filesDeleted = pull.deleted,
                conflicts = pull.conflicts,
                resumedChunks = pull.resumed,
                bytesReceived = pull.bytesRx,
                bytesSent = bytesTx
            )
        } finally {
            if (activeSocket === socket) activeSocket = null
            onProgress(TransferProgress(active = false, phase = "idle"))
            enc.close()
        }
    }

    /**
     * Inbound server sync (Android Foreground / Background Listener).
     */
    fun handleIncomingSession(
        socket: Socket,
        pairingModeOpen: Boolean = false,
        selectiveCatalogOnly: Boolean = false,
        onProgress: (TransferProgress) -> Unit = {}
    ): SyncResult = synchronized(sessionLock) {
        cancelRequested.set(false)
        activeSocket = socket
        socket.soTimeout = 60_000
        val remoteIp = socket.inetAddress?.hostAddress?.removePrefix("/") ?: "unknown"
        val remoteAddr = if (remoteIp != "unknown") "$remoteIp:${dev.valise.android.crypto.DEFAULT_SYNC_PORT}" else "unknown"
        val (enc, peerInfo) = try {
            handshakeServer(socket, identity, deviceName)
        } catch (t: Throwable) {
            if (activeSocket === socket) activeSocket = null
            throw t
        }
        try {
            val pubB64 = Base64.getEncoder().encodeToString(peerInfo.identityPub)
            val existing = store.getTrustedPeer(peerInfo.deviceId)
            val localTrusted = when {
                existing != null -> {
                    require(existing.identityPubB64 == pubB64) { "SECURITY ALERT: Peer key mismatch!" }
                    store.upsertTrustedPeer(existing.copy(deviceName = peerInfo.deviceName, lastAddr = remoteAddr))
                    true
                }
                pairingModeOpen -> {
                    store.upsertTrustedPeer(TrustedPeer(peerInfo.deviceId, peerInfo.deviceName, pubB64, remoteAddr))
                    store.logEvent("paired", "Paired with ${peerInfo.deviceName}")
                    true
                }
                else -> {
                    store.recordPendingPair(PendingPair(peerInfo.deviceId, peerInfo.deviceName, pubB64, peerInfo.sasCode, remoteAddr))
                    false
                }
            }

            sendCtrl(
                enc,
                mapOf(
                    "type" to "trust_status",
                    "trusted" to localTrusted,
                    "pairing_pending" to !localTrusted,
                    "message" to if (localTrusted) "trusted" else "Code ${peerInfo.sasCode}"
                )
            )
            val clientTrust = recvCtrl(enc)
            val clientTrusted = clientTrust.get("trusted")?.asBoolean == true
            if (!localTrusted || !clientTrusted) {
                return SyncResult(peerInfo.deviceId, peerInfo.deviceName, peerInfo.sasCode, trusted = false)
            }

            val enabledFolders = store.listFolders().filter { it.enabled }
            val clientFolderMsg = recvCtrl(enc)
            sendCtrl(
                enc,
                mapOf("type" to "folder_list", "folders" to enabledFolders.map { FolderOfferWire(it.folderId, it.label, it.syncMode) })
            )
            val clientIds = clientFolderMsg.getAsJsonArray("folders").map { it.asJsonObject.get("folder_id").asString }.toSet()
            val shared = enabledFolders.filter { it.folderId in clientIds }.sortedBy { it.folderId }

            val (pushed, bytesTx) = runPushPhase(enc, peerInfo.deviceName, shared, selectiveCatalogOnly, onProgress)
            val pull = runPullPhase(enc, peerInfo.deviceName, shared, selectiveCatalogOnly, null, onProgress)
            onProgress(TransferProgress(active = false, phase = "idle"))

            return SyncResult(
                peerId = peerInfo.deviceId,
                peerName = peerInfo.deviceName,
                sasCode = peerInfo.sasCode,
                trusted = true,
                filesPulled = pull.pulled,
                filesPushed = pushed,
                filesDeleted = pull.deleted,
                conflicts = pull.conflicts,
                resumedChunks = pull.resumed,
                bytesReceived = pull.bytesRx,
                bytesSent = bytesTx
            )
        } finally {
            if (activeSocket === socket) activeSocket = null
            onProgress(TransferProgress(active = false, phase = "idle"))
            enc.close()
        }
    }
}
