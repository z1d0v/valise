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
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

private const val TRASH_DIR = ".valise-trash"
private const val STAGE_DIR = ".valise-stage"
private const val TMP_PREFIX = ".valise-tmp."
private const val BLOCK_BATCH_SIZE = 32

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

class SyncEngine(
    private val identity: DeviceIdentity,
    private val deviceName: String,
    private val store: VaultStoreApi,
    private val fileCrypto: EncryptedFileStore? = null
) {
    private val gson = Gson()

    fun primaryVaultFolder(): FolderConfig? =
        store.listFolders().firstOrNull { it.folderId == DEFAULT_VAULT_ID }
            ?: store.listFolders().firstOrNull()

    /**
     * Build a Proton-Drive-style directory listing combining the complete synced catalog
     * (including remote-only files not yet downloaded) and local cached/empty folders.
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
                    val local = safeResolve(root, f.relPath)
                    DriveBrowserItem(
                        name = f.relPath.substringAfterLast('/'),
                        relPath = f.relPath,
                        isDir = isDir,
                        size = if (isDir) 0L else f.size,
                        mtimeMs = f.mtimeMs,
                        isCached = if (isDir) local.isDirectory else local.isFile,
                        isPinned = pinnedFor(f.relPath)
                    )
                }
                .sortedWith(compareByDescending<DriveBrowserItem> { it.isDir }.thenBy { it.name.lowercase() })
        }

        val dirStats = linkedMapOf<String, MutableList<FileRecord>>()
        val directFiles = mutableListOf<DriveBrowserItem>()

        for (f in files) {
            if (!f.relPath.startsWith(prefix)) continue
            val rest = f.relPath.removePrefix(prefix)
            if (f.isDirEntry()) {
                val childDirName = rest.substringBefore('/')
                if (childDirName.isNotEmpty()) {
                    dirStats.getOrPut(childDirName) { mutableListOf() }
                }
                continue
            }
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                val childDirName = rest.substring(0, slash)
                dirStats.getOrPut(childDirName) { mutableListOf() }.add(f)
            } else {
                val local = safeResolve(root, f.relPath)
                directFiles.add(
                    DriveBrowserItem(
                        name = rest,
                        relPath = f.relPath,
                        isDir = false,
                        size = f.size,
                        mtimeMs = f.mtimeMs,
                        isCached = local.isFile,
                        isPinned = pinnedFor(f.relPath)
                    )
                )
            }
        }

        // Also include empty local folders created by the user
        val diskDir = if (cleanDir.isEmpty()) root else safeResolve(root, cleanDir)
        diskDir.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name != TRASH_DIR && child.name != STAGE_DIR && !child.name.startsWith(TMP_PREFIX)) {
                dirStats.putIfAbsent(child.name, mutableListOf())
            }
        }

        val dirs = dirStats.map { (name, children) ->
            val rel = if (cleanDir.isEmpty()) name else "$cleanDir/$name"
            val allCached = children.isNotEmpty() && children.all { safeResolve(root, it.relPath).isFile }
            val maxMtime = children.maxOfOrNull { it.mtimeMs } ?: safeResolve(root, rel).lastModified()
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
        val target = safeResolve(root, clean)
        if (target.isDirectory) {
            // Mark every cataloged file & directory inside this folder as deleted tombstone
            store.listFiles(folder.folderId)
                .filter { !it.deleted && (it.relPath == clean || it.relPath.startsWith("$clean/")) }
                .forEach { rec ->
                    if (!rec.isDirEntry()) {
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
            target.deleteRecursively()
        } else {
            moveToTrash(root, clean)
            val prev = store.listFiles(folder.folderId).firstOrNull { it.relPath == clean }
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
        store.logEvent("delete", "Moved $clean to Trash")
    }

    /**
     * Evict a cached copy from Android's internal cache while keeping it in the catalog on your Server/PC!
     */
    fun evictLocalCache(relPath: String) {
        val folder = primaryVaultFolder() ?: return
        val root = File(folder.localPath)
        val f = safeResolve(root, relPath.trim('/'))
        if (f.isFile) f.delete()
        store.setPinned(relPath.trim('/'), false)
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
        root.walkTopDown()
            .onEnter { dir ->
                dir == root || (dir.name != TRASH_DIR && dir.name != STAGE_DIR && !dir.name.startsWith(TMP_PREFIX))
            }
            .filter { it != root && it.isDirectory }
            .forEach { d ->
                val rel = d.relativeTo(root).path.replace('\\', '/').trim('/')
                if (rel.isNotEmpty()) dirs.add(rel)
            }
        return dirs.sorted()
    }

    /**
     * Rename a file or folder in-place (preserves chunks for zero-retransfer dedup across peers).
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
        val src = safeResolve(root, cleanOld)
        val dst = safeResolve(root, cleanNew)
        val existingFiles = store.listFiles(folder.folderId)
        val existingByPath = existingFiles.associateBy { it.relPath }

        val targetExists = dst.exists() || existingByPath[cleanNew]?.let { !it.deleted } == true
        require(!targetExists) { "An item named '${cleanNew.substringAfterLast('/')}' already exists there" }

        val matching = existingFiles.filter { !it.deleted && (it.relPath == cleanOld || it.relPath.startsWith("$cleanOld/")) }
        val isDir = src.isDirectory || matching.any { it.relPath == cleanOld && it.isDirEntry() } ||
            matching.any { it.relPath.startsWith("$cleanOld/") }

        // 1. Move local file or directory on disk if cached/present locally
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
            // Local empty dir not yet scanned
            store.upsertFile(
                folder.folderId,
                FileRecord(
                    relPath = cleanNew,
                    size = 0L,
                    mtimeMs = dst.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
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
     * Scans only locally present files in the vault.
     * Note: Uncached catalog-only entries (remote files not yet downloaded on Android) are NOT treated as deletions!
     */
    fun scanFolder(folder: FolderConfig, selectiveCatalogOnly: Boolean = false) {
        val root = File(folder.localPath)
        root.mkdirs()
        val existing = store.listFiles(folder.folderId).associateBy { it.relPath }
        val seen = mutableSetOf<String>()

        root.walkTopDown()
            .onEnter { dir ->
                dir == root || (dir.name != TRASH_DIR && dir.name != STAGE_DIR && !dir.name.startsWith(TMP_PREFIX))
            }
            .filter { it != root && (it.isDirectory || it.isFile) }
            .forEach { entry ->
                val rel = entry.relativeTo(root).path.replace('\\', '/')
                if (rel.isEmpty() || rel.startsWith(TMP_PREFIX) || rel.contains("/$TRASH_DIR/") || rel.startsWith("$TRASH_DIR/")
                    || rel.contains("/$STAGE_DIR/") || rel.startsWith("$STAGE_DIR/")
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

        // In full-sync mode, missing files become tombstones; in selective catalog mode, explicit deleteDriveEntry() creates tombstones.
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

    private fun writeStagedChunk(stageDir: File, hash: String, bytes: ByteArray) {
        stageDir.mkdirs()
        val dst = stageChunkFile(stageDir, hash)
        val tmp = File(stageDir, "$TMP_PREFIX${UUID.randomUUID()}")
        tmp.writeBytes(bytes)
        if (dst.exists()) dst.delete()
        tmp.renameTo(dst)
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
            val idxMsg = recvCtrl(enc)
            val remoteEntries = idxMsg.getAsJsonArray("entries").map {
                gson.fromJson(it, FileRecord::class.java)
            }

            if (folder.syncMode == "send_only") {
                sendCtrl(enc, mapOf("type" to "request_blocks", "folder_id" to folder.folderId, "hashes" to emptyList<String>()))
                recvCtrl(enc)
                continue
            }

            val localMap = store.listFiles(folder.folderId).associateBy { it.relPath }
            val root = File(folder.localPath)
            val stageDir = File(root, STAGE_DIR)
            val localChunks = mutableMapOf<String, Pair<String, ChunkMeta>>()
            for (f in localMap.values) {
                if (!f.deleted && safeResolve(root, f.relPath).isFile) {
                    for (c in f.chunks) localChunks.putIfAbsent(c.hash, Pair(f.relPath, c))
                }
            }

            val neededOrder = mutableListOf<String>()
            val neededSeen = hashSetOf<String>()
            var bytesTotal = 0L
            val toPull = mutableListOf<Triple<FileRecord, FileRecord?, Boolean>>()
            val toDelete = mutableListOf<FileRecord>()

            fun shouldDownloadBytes(relPath: String): Boolean {
                if (onlyRelPath != null) return relPath == onlyRelPath || relPath.startsWith("$onlyRelPath/")
                if (!selectiveCatalogOnly) return true
                return store.isPathPinned(relPath) || safeResolve(root, relPath).isFile
            }

            fun queueChunks(remote: FileRecord) {
                for (c in remote.chunks) {
                    if (c.hash in localChunks) continue
                    val staged = stageChunkFile(stageDir, c.hash)
                    if (staged.isFile && staged.length() == c.len.toLong()) {
                        resumed++
                        continue
                    }
                    if (neededSeen.add(c.hash)) {
                        neededOrder.add(c.hash)
                        bytesTotal += c.len
                    }
                }
            }

            for (remote in remoteEntries) {
                val local = localMap[remote.relPath]

                // Directories take 0 bytes — always create & track them locally regardless of selectiveCatalogOnly!
                if (remote.isDirEntry() && !remote.deleted) {
                    val shouldApply = when {
                        local == null -> true
                        local.deleted -> compareVv(local.version, remote.version) != VvOrdering.LOCAL_DOMINATES
                        else -> {
                            val merged = mergeVv(local.version, remote.version)
                            if (merged != local.version) store.upsertFile(folder.folderId, local.copy(version = merged))
                            safeResolve(root, remote.relPath).mkdirs()
                            false
                        }
                    }
                    if (shouldApply) {
                        safeResolve(root, remote.relPath).mkdirs()
                        val merged = if (local != null) mergeVv(local.version, remote.version) else remote.version
                        store.upsertFile(folder.folderId, remote.copy(version = merged))
                    }
                    continue
                }

                val wantBytes = shouldDownloadBytes(remote.relPath)

                if (local == null) {
                    if (remote.deleted) {
                        store.upsertFile(folder.folderId, remote)
                    } else if (wantBytes) {
                        queueChunks(remote)
                        toPull.add(Triple(remote, null, false))
                    } else {
                        // Catalog-only: record metadata so user can browse immediately without downloading!
                        store.upsertFile(folder.folderId, remote)
                    }
                } else if (local.deleted == remote.deleted && local.fileHash == remote.fileHash) {
                    val merged = mergeVv(local.version, remote.version)
                    if (merged != local.version) store.upsertFile(folder.folderId, local.copy(version = merged))
                    // If user pinned or requested this catalog-only file and it isn't cached yet, pull bytes now!
                    if (!remote.deleted && wantBytes && !safeResolve(root, remote.relPath).isFile) {
                        queueChunks(remote)
                        toPull.add(Triple(remote, local, false))
                    }
                } else {
                    when (compareVv(local.version, remote.version)) {
                        VvOrdering.EQUAL, VvOrdering.LOCAL_DOMINATES -> {}
                        VvOrdering.REMOTE_DOMINATES -> {
                            if (remote.deleted) {
                                toDelete.add(remote)
                            } else if (wantBytes) {
                                queueChunks(remote)
                                toPull.add(Triple(remote, local, false))
                            } else {
                                store.upsertFile(folder.folderId, remote)
                            }
                        }
                        VvOrdering.CONCURRENT -> {
                            if (local.deleted && !remote.deleted) {
                                if (wantBytes) {
                                    queueChunks(remote)
                                    toPull.add(Triple(remote, local, false))
                                } else {
                                    store.upsertFile(folder.folderId, remote)
                                }
                            } else if (!local.deleted && remote.deleted) {
                                val nextV = incrementVv(mergeVv(local.version, remote.version), identity.deviceId)
                                store.upsertFile(folder.folderId, local.copy(version = nextV, modifiedBy = identity.deviceId))
                            } else if (wantBytes) {
                                queueChunks(remote)
                                toPull.add(Triple(remote, local, true))
                            } else {
                                store.upsertFile(folder.folderId, remote)
                            }
                        }
                    }
                }
            }

            // Stream missing chunks directly to disk staging dir in bounded batches
            var folderRx = 0L
            for (batch in neededOrder.chunked(BLOCK_BATCH_SIZE)) {
                sendCtrl(enc, mapOf("type" to "request_blocks", "folder_id" to folder.folderId, "hashes" to batch))
                while (true) {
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

            for (del in toDelete.sortedByDescending { it.relPath.length }) {
                val target = safeResolve(root, del.relPath)
                if (del.isDirEntry() || target.isDirectory) {
                    target.delete()
                } else {
                    moveToTrash(root, del.relPath)
                }
                store.upsertFile(folder.folderId, del)
                deleted++
                store.logEvent("delete", "Removed ${del.relPath}")
            }

            for ((remote, local, isConflict) in toPull) {
                val targetRel = if (isConflict && local != null && safeResolve(root, local.relPath).isFile) {
                    val remoteWins = remote.mtimeMs > local.mtimeMs ||
                        (remote.mtimeMs == local.mtimeMs && remote.modifiedBy > local.modifiedBy)
                    conflicts++
                    if (remoteWins) {
                        val conflictRel = makeConflictPath(local.relPath, identity.deviceId)
                        val src = safeResolve(root, local.relPath)
                        val dst = safeResolve(root, conflictRel)
                        if (src.exists()) {
                            dst.parentFile?.mkdirs()
                            src.copyTo(dst, overwrite = true)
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

                val dstFile = safeResolve(root, targetRel)
                dstFile.parentFile?.mkdirs()
                val tmpFile = File(dstFile.parentFile, "$TMP_PREFIX${UUID.randomUUID()}")
                val md = MessageDigest.getInstance("SHA-256")
                val outStream = fileCrypto?.openEncryptingOutputStream(tmpFile) ?: tmpFile.outputStream()
                outStream.use { out ->
                    for (c in remote.chunks) {
                        val staged = stageChunkFile(stageDir, c.hash)
                        val bytes = if (staged.isFile) {
                            staged.readBytes()
                        } else {
                            val (srcRel, meta) = localChunks[c.hash]
                                ?: throw IllegalStateException("Missing chunk ${c.hash}")
                            val srcFile = safeResolve(root, srcRel)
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
            // Only offer files whose content we actually hold locally (plus tombstones) so peer never pulls missing catalog-only entries
            val entries = if (folder.syncMode == "receive_only") {
                emptyList()
            } else {
                store.listFiles(folder.folderId).filter {
                    it.deleted ||
                        (it.isDirEntry() && safeResolve(root, it.relPath).isDirectory) ||
                        safeResolve(root, it.relPath).isFile ||
                        it.modifiedBy == identity.deviceId
                }
            }
            sendCtrl(enc, mapOf("type" to "folder_index", "folder_id" to folder.folderId, "entries" to entries))

            val chunkIdx = mutableMapOf<String, Pair<String, ChunkMeta>>()
            for (f in entries) {
                if (!f.deleted) {
                    for (c in f.chunks) chunkIdx.putIfAbsent(c.hash, Pair(f.relPath, c))
                }
            }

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

                var sent = 0
                val missing = mutableListOf<String>()
                for (h in requested) {
                    val loc = chunkIdx[h]
                    if (loc != null) {
                        val srcFile = safeResolve(root, loc.first)
                        val bytes = if (fileCrypto != null) {
                            fileCrypto.readDecryptedSlice(srcFile, loc.second.offset, loc.second.len)
                        } else {
                            FastCdc.readChunkSlice(srcFile, loc.second.offset, loc.second.len)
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
                                currentFile = loc.first.substringAfterLast('/'),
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
     * - `selectiveCatalogOnly = true`: Proton Drive style (syncs full browsable file catalog + pinned offline files + uploads).
     * - `onlyRelPath != null`: On-demand single file/folder fetch when user taps a file in Files!
     */
    fun syncWithPeer(
        host: String,
        port: Int,
        trustPeerNow: Boolean = false,
        selectiveCatalogOnly: Boolean = false,
        onlyRelPath: String? = null,
        onProgress: (TransferProgress) -> Unit = {}
    ): SyncResult {
        val socket = Socket()
        socket.connect(InetSocketAddress(host, port), 8000)
        socket.soTimeout = 30_000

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
            onProgress(TransferProgress(active = false, phase = "idle"))
            enc.close()
        }
    }

    /**
     * Inbound server sync (Android Background Service).
     */
    fun handleIncomingSession(
        socket: Socket,
        pairingModeOpen: Boolean = false,
        selectiveCatalogOnly: Boolean = false,
        onProgress: (TransferProgress) -> Unit = {}
    ): SyncResult {
        socket.soTimeout = 30_000
        val remoteIp = socket.inetAddress?.hostAddress?.removePrefix("/") ?: "unknown"
        val remoteAddr = if (remoteIp != "unknown") "$remoteIp:${dev.valise.android.crypto.DEFAULT_SYNC_PORT}" else "unknown"
        val (enc, peerInfo) = handshakeServer(socket, identity, deviceName)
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
            onProgress(TransferProgress(active = false, phase = "idle"))
            enc.close()
        }
    }
}
