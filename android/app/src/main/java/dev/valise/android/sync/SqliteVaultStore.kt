package dev.valise.android.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

class SqliteVaultStore(context: Context) :
    SQLiteOpenHelper(context, "valise_state.db", null, 2), VaultStoreApi {

    private val gson = Gson()
    private val chunkListType = object : TypeToken<List<ChunkMeta>>() {}.type
    private val vvMapType = object : TypeToken<Map<String, Long>>() {}.type

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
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
        db.execSQL(
            """
            CREATE TABLE trusted_peers (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                identity_pub_b64 TEXT NOT NULL,
                last_addr TEXT,
                paired_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE pending_pairs (
                device_id TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                identity_pub_b64 TEXT NOT NULL,
                sas_code TEXT NOT NULL,
                remote_addr TEXT NOT NULL,
                seen_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE pinned_paths (
                rel_path TEXT PRIMARY KEY
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE files (
                folder_id TEXT NOT NULL,
                rel_path TEXT NOT NULL,
                size INTEGER NOT NULL,
                mtime_ms INTEGER NOT NULL,
                mode INTEGER NOT NULL,
                deleted INTEGER NOT NULL DEFAULT 0,
                file_hash TEXT NOT NULL,
                chunks_json TEXT NOT NULL,
                version_json TEXT NOT NULL,
                modified_by TEXT NOT NULL,
                PRIMARY KEY (folder_id, rel_path)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_files_folder ON files(folder_id)")
        db.execSQL(
            """
            CREATE TABLE sync_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts INTEGER NOT NULL,
                kind TEXT NOT NULL,
                message TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS pending_pairs (
                    device_id TEXT PRIMARY KEY,
                    device_name TEXT NOT NULL,
                    identity_pub_b64 TEXT NOT NULL,
                    sas_code TEXT NOT NULL,
                    remote_addr TEXT NOT NULL,
                    seen_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS pinned_paths (rel_path TEXT PRIMARY KEY)")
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

    override fun removeFolder(folderId: String) {
        writableDatabase.delete("files", "folder_id = ?", arrayOf(folderId))
        writableDatabase.delete("folders", "folder_id = ?", arrayOf(folderId))
    }

    override fun listTrustedPeers(): List<TrustedPeer> {
        val out = mutableListOf<TrustedPeer>()
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, identity_pub_b64, last_addr, paired_at FROM trusted_peers ORDER BY device_name",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(TrustedPeer(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return out
    }

    override fun getTrustedPeer(deviceId: String): TrustedPeer? {
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, identity_pub_b64, last_addr, paired_at FROM trusted_peers WHERE device_id = ?",
            arrayOf(deviceId)
        ).use { c ->
            if (c.moveToFirst()) {
                return TrustedPeer(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4))
            }
        }
        return null
    }

    override fun upsertTrustedPeer(peer: TrustedPeer) {
        val cv = ContentValues().apply {
            put("device_id", peer.deviceId)
            put("device_name", peer.deviceName)
            put("identity_pub_b64", peer.identityPubB64)
            put("last_addr", peer.lastAddr)
            put("paired_at", peer.pairedAt)
        }
        writableDatabase.insertWithOnConflict("trusted_peers", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        writableDatabase.delete("pending_pairs", "device_id = ?", arrayOf(peer.deviceId))
    }

    override fun removeTrustedPeer(deviceId: String) {
        writableDatabase.delete("trusted_peers", "device_id = ?", arrayOf(deviceId))
    }

    override fun listPendingPairs(): List<PendingPair> {
        val out = mutableListOf<PendingPair>()
        readableDatabase.rawQuery(
            "SELECT device_id, device_name, identity_pub_b64, sas_code, remote_addr, seen_at FROM pending_pairs ORDER BY seen_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(PendingPair(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5)))
            }
        }
        return out
    }

    override fun recordPendingPair(p: PendingPair) {
        val cv = ContentValues().apply {
            put("device_id", p.deviceId)
            put("device_name", p.deviceName)
            put("identity_pub_b64", p.identityPubB64)
            put("sas_code", p.sasCode)
            put("remote_addr", p.remoteAddr)
            put("seen_at", p.seenAt)
        }
        writableDatabase.insertWithOnConflict("pending_pairs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun approvePendingPair(deviceId: String): TrustedPeer? {
        val p = listPendingPairs().firstOrNull { it.deviceId == deviceId } ?: return null
        val tp = TrustedPeer(p.deviceId, p.deviceName, p.identityPubB64, p.remoteAddr)
        upsertTrustedPeer(tp)
        return tp
    }

    override fun rejectPendingPair(deviceId: String) {
        writableDatabase.delete("pending_pairs", "device_id = ?", arrayOf(deviceId))
    }

    override fun listFiles(folderId: String): List<FileRecord> {
        val out = mutableListOf<FileRecord>()
        readableDatabase.rawQuery(
            """
            SELECT rel_path, size, mtime_ms, mode, deleted, file_hash, chunks_json, version_json, modified_by
            FROM files WHERE folder_id = ? ORDER BY rel_path
            """.trimIndent(),
            arrayOf(folderId)
        ).use { c ->
            while (c.moveToNext()) {
                val chunks: List<ChunkMeta> = gson.fromJson(c.getString(6), chunkListType) ?: emptyList()
                val version: Map<String, Long> = gson.fromJson(c.getString(7), vvMapType) ?: emptyMap()
                out.add(
                    FileRecord(
                        relPath = c.getString(0),
                        size = c.getLong(1),
                        mtimeMs = c.getLong(2),
                        mode = c.getInt(3),
                        deleted = c.getInt(4) != 0,
                        fileHash = c.getString(5),
                        chunks = chunks,
                        version = version,
                        modifiedBy = c.getString(8)
                    )
                )
            }
        }
        return out
    }

    override fun upsertFile(folderId: String, rec: FileRecord) {
        val cv = ContentValues().apply {
            put("folder_id", folderId)
            put("rel_path", rec.relPath)
            put("size", rec.size)
            put("mtime_ms", rec.mtimeMs)
            put("mode", rec.mode)
            put("deleted", if (rec.deleted) 1 else 0)
            put("file_hash", rec.fileHash)
            put("chunks_json", gson.toJson(rec.chunks))
            put("version_json", gson.toJson(rec.version))
            put("modified_by", rec.modifiedBy)
        }
        writableDatabase.insertWithOnConflict("files", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun listPinnedPaths(): Set<String> {
        val out = linkedSetOf<String>()
        readableDatabase.rawQuery("SELECT rel_path FROM pinned_paths", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    override fun setPinned(relPath: String, pinned: Boolean) {
        val clean = relPath.trim('/')
        if (pinned) {
            val cv = ContentValues().apply { put("rel_path", clean) }
            writableDatabase.insertWithOnConflict("pinned_paths", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        } else {
            writableDatabase.delete("pinned_paths", "rel_path = ?", arrayOf(clean))
        }
    }

    override fun logEvent(kind: String, message: String) {
        val cv = ContentValues().apply {
            put("ts", System.currentTimeMillis())
            put("kind", kind)
            put("message", message)
        }
        writableDatabase.insert("sync_events", null, cv)
        writableDatabase.execSQL(
            "DELETE FROM sync_events WHERE id NOT IN (SELECT id FROM sync_events ORDER BY id DESC LIMIT 200)"
        )
    }

    override fun listEvents(): List<SyncEventRecord> {
        val out = mutableListOf<SyncEventRecord>()
        readableDatabase.rawQuery(
            "SELECT ts, kind, message FROM sync_events ORDER BY id DESC LIMIT 100",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(SyncEventRecord(c.getLong(0), c.getString(1), c.getString(2)))
            }
        }
        return out
    }
}
