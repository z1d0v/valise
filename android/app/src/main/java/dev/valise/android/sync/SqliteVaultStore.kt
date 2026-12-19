package dev.valise.android.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dev.valise.android.crypto.EncryptedFileStore
import java.io.File

/**
 * Hardware-key encrypted catalog database (schema v3).
 *
 * All user-identifying metadata — file paths, folder structure, file hashes, chunk maps,
 * pinned paths, peer names/IPs, and sync events — are stored as opaque SHA-256 keys with
 * AES-256-GCM ("VLS2") encrypted payloads via Android Keystore.
 *
 * Legacy v1/v2 plaintext tables are migrated automatically on upgrade and wiped via VACUUM.
 */
class SqliteVaultStore(
    context: Context,
    private val fileCrypto: EncryptedFileStore? = null
) : SQLiteOpenHelper(context, "valise_state.db", null, 3), VaultStoreApi {

    companion object {
        private val singletonLock = Any()
        @Volatile
        private var sharedInstance: SqliteVaultStore? = null

        fun getInstance(context: Context, fileCrypto: EncryptedFileStore?): SqliteVaultStore {
            sharedInstance?.let { return it }
            return synchronized(singletonLock) {
                sharedInstance ?: SqliteVaultStore(context.applicationContext, fileCrypto).also {
                    sharedInstance = it
                }
            }
        }
    }

    private val gson = Gson()
    private val chunkListType = object : TypeToken<List<ChunkMeta>>() {}.type
    private val vvMapType = object : TypeToken<Map<String, Long>>() {}.type
    private val cacheLock = Any()
    private val filesCache = mutableMapOf<String, MutableMap<String, FileRecord>>()
    private var pinnedCache: MutableSet<String>? = null
    private var trustedCache: MutableMap<String, TrustedPeer>? = null
    private var pendingCache: MutableMap<String, PendingPair>? = null
    private var eventsCache: MutableList<SyncEventRecord>? = null
    @Volatile
    private var needsVacuum = false

    val encryptedCatalog: Boolean
        get() = fileCrypto != null

    private fun enc(text: String): ByteArray =
        fileCrypto?.encryptString(text) ?: text.toByteArray(Charsets.UTF_8)

    private fun dec(blob: ByteArray): String =
        fileCrypto?.decryptString(blob) ?: String(blob, Charsets.UTF_8)

    private fun hashKey(value: String): String =
        FastCdc.sha256Hex(value.toByteArray(Charsets.UTF_8))

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (needsVacuum && !db.isReadOnly && !db.inTransaction()) {
            needsVacuum = false
            runCatching { db.execSQL("VACUUM") }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE folders (
                folder_id TEXT PRIMARY KEY,
                label TEXT NOT NULL,
                local_path TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                sync_mode TEXT NOT NULL DEFAULT 'send_receive'
            )
            """.trimIndent()
        )
        createEncryptedV3Tables(db)
    }

    private fun createEncryptedV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trusted_peers_v3 (
                device_id TEXT PRIMARY KEY,
                enc_payload BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_pairs_v3 (
                device_id TEXT PRIMARY KEY,
                seen_at INTEGER NOT NULL,
                enc_payload BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pinned_paths_v3 (
                path_hash TEXT PRIMARY KEY,
                enc_path BLOB NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS files_v3 (
                folder_id TEXT NOT NULL,
                path_hash TEXT NOT NULL,
                enc_payload BLOB NOT NULL,
                PRIMARY KEY (folder_id, path_hash)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_v3_folder ON files_v3(folder_id)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sync_events_v3 (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                enc_payload BLOB NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun tableExists(db: SQLiteDatabase, name: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
            arrayOf(name)
        ).use { c -> return c.moveToFirst() }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            createEncryptedV3Tables(db)

            if (tableExists(db, "trusted_peers")) {
                db.rawQuery(
                    "SELECT device_id, device_name, identity_pub_b64, last_addr, paired_at FROM trusted_peers",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val tp = TrustedPeer(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4))
                        val cv = ContentValues().apply {
                            put("device_id", tp.deviceId)
                            put("enc_payload", enc(gson.toJson(tp)))
                        }
                        db.insertWithOnConflict("trusted_peers_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS trusted_peers")
            }

            if (tableExists(db, "pending_pairs")) {
                db.rawQuery(
                    "SELECT device_id, device_name, identity_pub_b64, sas_code, remote_addr, seen_at FROM pending_pairs",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val p = PendingPair(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5))
                        val cv = ContentValues().apply {
                            put("device_id", p.deviceId)
                            put("seen_at", p.seenAt)
                            put("enc_payload", enc(gson.toJson(p)))
                        }
                        db.insertWithOnConflict("pending_pairs_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS pending_pairs")
            }

            if (tableExists(db, "pinned_paths")) {
                db.rawQuery("SELECT rel_path FROM pinned_paths", null).use { c ->
                    while (c.moveToNext()) {
                        val rel = c.getString(0).trim('/')
                        if (rel.isEmpty()) continue
                        val cv = ContentValues().apply {
                            put("path_hash", hashKey(rel))
                            put("enc_path", enc(rel))
                        }
                        db.insertWithOnConflict("pinned_paths_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS pinned_paths")
            }

            if (tableExists(db, "files")) {
                db.rawQuery(
                    """
                    SELECT folder_id, rel_path, size, mtime_ms, mode, deleted, file_hash, chunks_json, version_json, modified_by
                    FROM files
                    """.trimIndent(),
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        val folderId = c.getString(0)
                        val chunks: List<ChunkMeta> = gson.fromJson(c.getString(7), chunkListType) ?: emptyList()
                        val version: Map<String, Long> = gson.fromJson(c.getString(8), vvMapType) ?: emptyMap()
                        val rec = FileRecord(
                            relPath = c.getString(1),
                            size = c.getLong(2),
                            mtimeMs = c.getLong(3),
                            mode = c.getInt(4),
                            deleted = c.getInt(5) != 0,
                            fileHash = c.getString(6),
                            chunks = chunks,
                            version = version,
                            modifiedBy = c.getString(9)
                        )
                        val cv = ContentValues().apply {
                            put("folder_id", folderId)
                            put("path_hash", hashKey(rec.relPath))
                            put("enc_payload", enc(gson.toJson(rec)))
                        }
                        db.insertWithOnConflict("files_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS files")
            }

            if (tableExists(db, "sync_events")) {
                db.rawQuery("SELECT ts, kind, message FROM sync_events ORDER BY id ASC", null).use { c ->
                    while (c.moveToNext()) {
                        val ev = SyncEventRecord(c.getLong(0), c.getString(1), c.getString(2))
                        val cv = ContentValues().apply {
                            put("ts", ev.ts)
                            put("enc_payload", enc(gson.toJson(ev)))
                        }
                        db.insert("sync_events_v3", null, cv)
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS sync_events")
            }

            needsVacuum = true
        }
    }

    override fun listFolders(): List<FolderConfig> {
        val out = mutableListOf<FolderConfig>()
        readableDatabase.rawQuery(
            "SELECT folder_id, label, local_path, enabled, sync_mode FROM folders ORDER BY folder_id",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(FolderConfig(c.getString(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getString(4)))
            }
        }
        return out
    }

    override fun upsertFolder(folder: FolderConfig) {
        File(folder.localPath).mkdirs()
        val cv = ContentValues().apply {
            put("folder_id", folder.folderId)
            put("label", folder.label)
            put("local_path", folder.localPath)
            put("enabled", if (folder.enabled) 1 else 0)
            put("sync_mode", folder.syncMode)
        }
        writableDatabase.insertWithOnConflict("folders", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun toggleFolder(folderId: String, enabled: Boolean) {
        val cv = ContentValues().apply { put("enabled", if (enabled) 1 else 0) }
        writableDatabase.update("folders", cv, "folder_id = ?", arrayOf(folderId))
    }

    override fun <T> runInTransaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val res = block()
            db.setTransactionSuccessful()
            res
        } finally {
            db.endTransaction()
        }
    }

    override fun removeFolder(folderId: String) {
        writableDatabase.delete("files_v3", "folder_id = ?", arrayOf(folderId))
        writableDatabase.delete("folders", "folder_id = ?", arrayOf(folderId))
        synchronized(cacheLock) {
            filesCache.remove(folderId)
        }
    }

    private fun loadTrustedMapLocked(): MutableMap<String, TrustedPeer> {
        trustedCache?.let { return it }
        val map = linkedMapOf<String, TrustedPeer>()
        readableDatabase.rawQuery("SELECT enc_payload FROM trusted_peers_v3", null).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    gson.fromJson(dec(c.getBlob(0)), TrustedPeer::class.java)
                }.getOrNull()?.let { map[it.deviceId] = it }
            }
        }
        trustedCache = map
        return map
    }

    override fun listTrustedPeers(): List<TrustedPeer> = synchronized(cacheLock) {
        loadTrustedMapLocked().values.sortedBy { it.deviceName.lowercase() }
    }

    override fun getTrustedPeer(deviceId: String): TrustedPeer? = synchronized(cacheLock) {
        loadTrustedMapLocked()[deviceId]
    }

    override fun upsertTrustedPeer(peer: TrustedPeer) {
        val cv = ContentValues().apply {
            put("device_id", peer.deviceId)
            put("enc_payload", enc(gson.toJson(peer)))
        }
        writableDatabase.insertWithOnConflict("trusted_peers_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        writableDatabase.delete("pending_pairs_v3", "device_id = ?", arrayOf(peer.deviceId))
        synchronized(cacheLock) {
            trustedCache?.set(peer.deviceId, peer)
            pendingCache?.remove(peer.deviceId)
        }
    }

    override fun removeTrustedPeer(deviceId: String) {
        writableDatabase.delete("trusted_peers_v3", "device_id = ?", arrayOf(deviceId))
        synchronized(cacheLock) {
            trustedCache?.remove(deviceId)
        }
    }

    private fun loadPendingMapLocked(): MutableMap<String, PendingPair> {
        pendingCache?.let { return it }
        val map = linkedMapOf<String, PendingPair>()
        readableDatabase.rawQuery("SELECT enc_payload FROM pending_pairs_v3 ORDER BY seen_at DESC", null).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    gson.fromJson(dec(c.getBlob(0)), PendingPair::class.java)
                }.getOrNull()?.let { map[it.deviceId] = it }
            }
        }
        pendingCache = map
        return map
    }

    override fun listPendingPairs(): List<PendingPair> = synchronized(cacheLock) {
        loadPendingMapLocked().values.sortedByDescending { it.seenAt }
    }

    override fun recordPendingPair(p: PendingPair) {
        val cv = ContentValues().apply {
            put("device_id", p.deviceId)
            put("seen_at", p.seenAt)
            put("enc_payload", enc(gson.toJson(p)))
        }
        writableDatabase.insertWithOnConflict("pending_pairs_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        synchronized(cacheLock) {
            pendingCache?.set(p.deviceId, p)
        }
    }

    override fun approvePendingPair(deviceId: String): TrustedPeer? {
        val p = listPendingPairs().firstOrNull { it.deviceId == deviceId } ?: return null
        val tp = TrustedPeer(p.deviceId, p.deviceName, p.identityPubB64, p.remoteAddr)
        upsertTrustedPeer(tp)
        return tp
    }

    override fun rejectPendingPair(deviceId: String) {
        writableDatabase.delete("pending_pairs_v3", "device_id = ?", arrayOf(deviceId))
        synchronized(cacheLock) {
            pendingCache?.remove(deviceId)
        }
    }

    override fun listFiles(folderId: String): List<FileRecord> {
        synchronized(cacheLock) {
            filesCache[folderId]?.let { cached ->
                return cached.values.sortedBy { it.relPath }
            }
        }

        val loaded = linkedMapOf<String, FileRecord>()
        val legacyUpgrade = mutableListOf<Pair<String, FileRecord>>()
        readableDatabase.rawQuery(
            "SELECT path_hash, enc_payload FROM files_v3 WHERE folder_id = ?",
            arrayOf(folderId)
        ).use { c ->
            while (c.moveToNext()) {
                val pathHash = c.getString(0)
                val blob = c.getBlob(1)
                val rec = runCatching {
                    gson.fromJson(dec(blob), FileRecord::class.java)
                }.getOrNull() ?: continue
                loaded[rec.relPath] = rec
                if (fileCrypto?.isLegacyVls2(blob) == true) {
                    legacyUpgrade.add(pathHash to rec)
                }
            }
        }

        // Transparent one-time upgrade of legacy VLS2 (TEE-per-row) entries to fast VLS3 (hardware-wrapped DEK)
        if (legacyUpgrade.isNotEmpty()) {
            runCatching {
                runInTransaction {
                    val db = writableDatabase
                    for ((ph, rec) in legacyUpgrade) {
                        val cv = ContentValues().apply {
                            put("enc_payload", enc(gson.toJson(rec)))
                        }
                        db.update("files_v3", cv, "folder_id = ? AND path_hash = ?", arrayOf(folderId, ph))
                    }
                }
            }
        }

        return synchronized(cacheLock) {
            val map = filesCache.getOrPut(folderId) { loaded }
            map.values.sortedBy { it.relPath }
        }
    }

    override fun upsertFile(folderId: String, rec: FileRecord) {
        val cv = ContentValues().apply {
            put("folder_id", folderId)
            put("path_hash", hashKey(rec.relPath))
            put("enc_payload", enc(gson.toJson(rec)))
        }
        writableDatabase.insertWithOnConflict("files_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        synchronized(cacheLock) {
            filesCache[folderId]?.set(rec.relPath, rec)
        }
    }

    override fun listPinnedPaths(): Set<String> {
        synchronized(cacheLock) {
            pinnedCache?.let { return it.toSet() }
        }
        val out = linkedSetOf<String>()
        readableDatabase.rawQuery("SELECT enc_path FROM pinned_paths_v3", null).use { c ->
            while (c.moveToNext()) {
                runCatching { dec(c.getBlob(0)) }.getOrNull()?.let { out.add(it) }
            }
        }
        synchronized(cacheLock) {
            pinnedCache = out
            return out.toSet()
        }
    }

    override fun setPinned(relPath: String, pinned: Boolean) {
        val clean = relPath.trim('/')
        if (clean.isEmpty()) return
        val key = hashKey(clean)
        if (pinned) {
            val cv = ContentValues().apply {
                put("path_hash", key)
                put("enc_path", enc(clean))
            }
            writableDatabase.insertWithOnConflict("pinned_paths_v3", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } else {
            writableDatabase.delete("pinned_paths_v3", "path_hash = ?", arrayOf(key))
        }
        synchronized(cacheLock) {
            pinnedCache?.let { set ->
                if (pinned) set.add(clean) else set.remove(clean)
            }
        }
    }

    override fun logEvent(kind: String, message: String) {
        val ev = SyncEventRecord(System.currentTimeMillis(), kind, message)
        val cv = ContentValues().apply {
            put("ts", ev.ts)
            put("enc_payload", enc(gson.toJson(ev)))
        }
        writableDatabase.insert("sync_events_v3", null, cv)
        writableDatabase.execSQL(
            "DELETE FROM sync_events_v3 WHERE id NOT IN (SELECT id FROM sync_events_v3 ORDER BY id DESC LIMIT 200)"
        )
        synchronized(cacheLock) {
            eventsCache?.let { list ->
                list.add(0, ev)
                if (list.size > 100) list.subList(100, list.size).clear()
            }
        }
    }

    override fun listEvents(): List<SyncEventRecord> {
        synchronized(cacheLock) {
            eventsCache?.let { return it.toList() }
        }
        val out = mutableListOf<SyncEventRecord>()
        readableDatabase.rawQuery(
            "SELECT enc_payload FROM sync_events_v3 ORDER BY id DESC LIMIT 100",
            null
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    gson.fromJson(dec(c.getBlob(0)), SyncEventRecord::class.java)
                }.getOrNull()?.let { out.add(it) }
            }
        }
        synchronized(cacheLock) {
            eventsCache = out
            return out.toList()
        }
    }
}
