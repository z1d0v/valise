package dev.valise.android.sync

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import java.io.File

const val DEFAULT_VAULT_ID = "vault"
const val DIR_MARKER_HASH = "__dir__"
const val DIR_MODE = 16877 // 0o040755

enum class VvOrdering {
    EQUAL,
    LOCAL_DOMINATES,
    REMOTE_DOMINATES,
    CONCURRENT
}

fun compareVv(local: Map<String, Long>, remote: Map<String, Long>): VvOrdering {
    var localGt = false
    var remoteGt = false
    for ((k, lv) in local) {
        val rv = remote[k] ?: 0L
        if (lv > rv) localGt = true
        else if (rv > lv) remoteGt = true
    }
    for ((k, rv) in remote) {
        if (!local.containsKey(k) && rv > 0L) remoteGt = true
    }
    return when {
        !localGt && !remoteGt -> VvOrdering.EQUAL
        localGt && !remoteGt -> VvOrdering.LOCAL_DOMINATES
        !localGt && remoteGt -> VvOrdering.REMOTE_DOMINATES
        else -> VvOrdering.CONCURRENT
    }
}

fun mergeVv(a: Map<String, Long>, b: Map<String, Long>): MutableMap<String, Long> {
    val out = a.toMutableMap()
    for ((k, v) in b) {
        val cur = out[k] ?: 0L
        if (v > cur) out[k] = v
    }
    return out
}

fun incrementVv(v: Map<String, Long>, deviceId: String): MutableMap<String, Long> {
    val out = v.toMutableMap()
    out[deviceId] = (out[deviceId] ?: 0L) + 1L
    return out
}

data class FolderConfig(
    @SerializedName("folder_id") val folderId: String,
    @SerializedName("label") val label: String,
    @SerializedName("local_path") val localPath: String,
    @SerializedName("enabled") val enabled: Boolean = true,
    @SerializedName("sync_mode") val syncMode: String = "send_receive"
)

data class TrustedPeer(
    @SerializedName("device_id") val deviceId: String,
    @SerializedName("device_name") val deviceName: String,
    @SerializedName("identity_pub_b64") val identityPubB64: String,
    @SerializedName("last_addr") val lastAddr: String? = null,
    @SerializedName("paired_at") val pairedAt: Long = System.currentTimeMillis(),
    @SerializedName("is_blind_anchor") val isBlindAnchor: Boolean = false
)

data class PendingPair(
    val deviceId: String,
    val deviceName: String,
    val identityPubB64: String,
    val sasCode: String,
    val remoteAddr: String,
    val seenAt: Long = System.currentTimeMillis()
)

data class FileRecord(
    @SerializedName("rel_path") val relPath: String,
    @SerializedName("size") val size: Long,
    @SerializedName("mtime_ms") val mtimeMs: Long,
    @SerializedName("mode") val mode: Int = 420,
    @SerializedName("deleted") val deleted: Boolean = false,
    @SerializedName("file_hash") val fileHash: String = "",
    @SerializedName("chunks") val chunks: List<ChunkMeta> = emptyList(),
    @SerializedName("version") val version: Map<String, Long> = emptyMap(),
    @SerializedName("modified_by") val modifiedBy: String = ""
) {
    fun isDirEntry(): Boolean = fileHash == DIR_MARKER_HASH || (mode and 0xF000) == 0x4000
}

data class SyncEventRecord(
    val ts: Long = System.currentTimeMillis(),
    val kind: String,
    val message: String
)

interface VaultStoreApi {
    fun listFolders(): List<FolderConfig>
    fun upsertFolder(folder: FolderConfig)
    fun toggleFolder(folderId: String, enabled: Boolean)
    fun removeFolder(folderId: String)

    fun listTrustedPeers(): List<TrustedPeer>
    fun getTrustedPeer(deviceId: String): TrustedPeer?
    fun upsertTrustedPeer(peer: TrustedPeer)
    fun removeTrustedPeer(deviceId: String)

    fun listPendingPairs(): List<PendingPair>
    fun recordPendingPair(p: PendingPair)
    fun approvePendingPair(deviceId: String): TrustedPeer?
    fun rejectPendingPair(deviceId: String)

    fun listFiles(folderId: String): List<FileRecord>
    fun upsertFile(folderId: String, rec: FileRecord)

    fun listPinnedPaths(): Set<String>
    fun setPinned(relPath: String, pinned: Boolean)
    fun isPathPinned(relPath: String): Boolean {
        val pins = listPinnedPaths()
        if (relPath in pins) return true
        return pins.any { p -> relPath.startsWith("$p/") }
    }

    fun logEvent(kind: String, message: String)
    fun listEvents(): List<SyncEventRecord>

    fun <T> runInTransaction(block: () -> T): T = block()
}

private data class VaultSnapshot(
    val folders: MutableList<FolderConfig> = mutableListOf(),
    val trustedPeers: MutableMap<String, TrustedPeer> = mutableMapOf(),
    val pendingPairs: MutableMap<String, PendingPair> = mutableMapOf(),
    val filesByFolder: MutableMap<String, MutableMap<String, FileRecord>> = mutableMapOf(),
    val pinnedPaths: MutableSet<String> = mutableSetOf(),
    val events: MutableList<SyncEventRecord> = mutableListOf()
)

class VaultStore(private val stateFile: File) : VaultStoreApi {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val lock = Any()
    private var data: VaultSnapshot = load()

    private fun load(): VaultSnapshot = try {
        if (stateFile.exists()) {
            gson.fromJson(stateFile.readText(), VaultSnapshot::class.java) ?: VaultSnapshot()
        } else {
            VaultSnapshot()
        }
    } catch (_: Exception) {
        VaultSnapshot()
    }

    private fun persist() {
        stateFile.parentFile?.mkdirs()
        val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
        tmp.writeText(gson.toJson(data))
        tmp.renameTo(stateFile)
    }

    override fun listFolders(): List<FolderConfig> = synchronized(lock) { data.folders.toList() }

    override fun upsertFolder(folder: FolderConfig) = synchronized(lock) {
        data.folders.removeAll { it.folderId == folder.folderId }
        data.folders.add(folder)
        File(folder.localPath).mkdirs()
        persist()
    }

    override fun toggleFolder(folderId: String, enabled: Boolean) = synchronized(lock) {
        val idx = data.folders.indexOfFirst { it.folderId == folderId }
        if (idx >= 0) {
            data.folders[idx] = data.folders[idx].copy(enabled = enabled)
            persist()
        }
    }

    override fun removeFolder(folderId: String) = synchronized(lock) {
        data.folders.removeAll { it.folderId == folderId }
        data.filesByFolder.remove(folderId)
        persist()
    }

    override fun listTrustedPeers(): List<TrustedPeer> = synchronized(lock) { data.trustedPeers.values.toList() }

    override fun getTrustedPeer(deviceId: String): TrustedPeer? = synchronized(lock) { data.trustedPeers[deviceId] }

    override fun upsertTrustedPeer(peer: TrustedPeer) = synchronized(lock) {
        data.trustedPeers[peer.deviceId] = peer
        data.pendingPairs.remove(peer.deviceId)
        persist()
    }

    override fun removeTrustedPeer(deviceId: String) = synchronized(lock) {
        data.trustedPeers.remove(deviceId)
        persist()
    }

    override fun listPendingPairs(): List<PendingPair> = synchronized(lock) { data.pendingPairs.values.toList() }

    override fun recordPendingPair(p: PendingPair) = synchronized(lock) {
        data.pendingPairs[p.deviceId] = p
        persist()
    }

    override fun approvePendingPair(deviceId: String): TrustedPeer? = synchronized(lock) {
        val p = data.pendingPairs.remove(deviceId) ?: return null
        val tp = TrustedPeer(p.deviceId, p.deviceName, p.identityPubB64, p.remoteAddr)
        data.trustedPeers[tp.deviceId] = tp
        persist()
        tp
    }

    override fun rejectPendingPair(deviceId: String) = synchronized(lock) {
        data.pendingPairs.remove(deviceId)
        persist()
    }

    override fun listFiles(folderId: String): List<FileRecord> = synchronized(lock) {
        data.filesByFolder[folderId]?.values?.sortedBy { it.relPath } ?: emptyList()
    }

    override fun upsertFile(folderId: String, rec: FileRecord) = synchronized(lock) {
        val map = data.filesByFolder.getOrPut(folderId) { mutableMapOf() }
        map[rec.relPath] = rec
        persist()
    }

    override fun listPinnedPaths(): Set<String> = synchronized(lock) { data.pinnedPaths.toSet() }

    override fun setPinned(relPath: String, pinned: Boolean) = synchronized(lock) {
        val clean = relPath.trim('/')
        if (pinned) data.pinnedPaths.add(clean) else data.pinnedPaths.remove(clean)
        persist()
    }

    override fun logEvent(kind: String, message: String) = synchronized(lock) {
        data.events.add(0, SyncEventRecord(System.currentTimeMillis(), kind, message))
        if (data.events.size > 100) data.events.subList(100, data.events.size).clear()
        persist()
    }

    override fun listEvents(): List<SyncEventRecord> = synchronized(lock) { data.events.toList() }
}
