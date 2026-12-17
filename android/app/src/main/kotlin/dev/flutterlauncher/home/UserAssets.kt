package dev.flutterlauncher.home

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

/** References belong to a profile and placement. A digest alone never grants access to bytes. */
internal class UserAssets(context: Context, private val profile: String) {
    private val app = context.applicationContext
    private val objects = app.filesDir.toPath().resolve("asset-objects")

    data class Selection(val file: ImportedFile, val name: String, val mime: String) : AutoCloseable {
        override fun close() = file.close()
    }

    fun readSelection(uri: Uri, cancel: android.os.CancellationSignal? = null): Selection {
        val resolver = app.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, cancel)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "文件"
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val file = resolver.openAssetFileDescriptor(uri, "r", cancel)?.use { descriptor ->
            descriptor.createInputStream().use { input ->
                cancel?.setOnCancelListener { runCatching { input.close() } }
                try { ImportedFile.read(input, objects, 100L * 1024 * 1024) }
                finally { cancel?.setOnCancelListener(null) }
            }
        }
            ?: throw IOException("无法读取所选文件")
        return Selection(file, name, mime)
    }

    fun importFile(instance: String, uri: Uri): Map<String, Any> = readSelection(uri).use { attach(instance, it) }

    fun attach(instance: String, selection: Selection): Map<String, Any> {
        val (file, name, mime) = selection
        ProfileStore(app).use { store ->
            val db = store.writableDatabase
            val obj = arrayOf<Any>(file.digest, file.size)
            // A crash after publication still leaves a discoverable object for collection.
            db.execSQL("INSERT OR IGNORE INTO asset_objects VALUES(?,?)", obj)
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("INSERT OR IGNORE INTO asset_objects VALUES(?,?)", obj)
                file.publish()
                val same = db.rawQuery("SELECT name,mime FROM asset_refs WHERE profile=? AND instance=? AND asset=?",
                    arrayOf(profile, instance, file.digest)).use { it.moveToFirst() && it.getString(0) == name && it.getString(1) == mime }
                if (!same) {
                    db.execSQL("INSERT OR REPLACE INTO asset_refs VALUES(?,?,?,?,?)", arrayOf(profile, instance, file.digest, name, mime))
                    changed(db, profile)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return metadata(file.digest, name, mime, file.size)
    }

    fun list(instance: String, after: String?, limit: Int): List<Map<String, Any>> {
        if (limit !in 1..256) throw HostError("invalid_argument", "资产分页上限为 256")
        return ProfileStore(app).use { store ->
            store.readableDatabase.rawQuery("SELECT asset,name,mime,bytes FROM asset_refs JOIN asset_objects ON id=asset " +
                "WHERE profile=? AND instance=? AND asset>? ORDER BY asset LIMIT ?", arrayOf(profile, instance, after.orEmpty(), limit.toString())).use {
                buildList { while (it.moveToNext()) add(metadata(it.getString(0), it.getString(1), it.getString(2), it.getLong(3))) }
            }
        }
    }

    private fun requireAsset(db: SQLiteDatabase, instance: String, id: String?): String {
        if (id == null || !DIGEST.matches(id) || DatabaseUtils.longForQuery(db,
                "SELECT EXISTS(SELECT 1 FROM asset_refs WHERE profile=? AND instance=? AND asset=?)", arrayOf(profile, instance, id)) == 0L)
            throw HostError("asset_missing", "当前作用域没有此资产")
        return id
    }

    fun open(instance: String, id: String?, offset: Long, limit: Int): Map<String, Any> {
        if (offset < 0 || limit !in 1..1024 * 1024) throw HostError("invalid_argument", "资产读取范围无效")
        return ProfileStore(app).use { store ->
            val ref = requireAsset(store.readableDatabase, instance, id)
            RandomAccessFile(objects.resolve(ref).toFile(), "r").use { file ->
                val size = file.length()
                if (offset > size) throw HostError("invalid_argument", "偏移超过资产长度")
                val bytes = ByteArray(minOf(size - offset, limit.toLong()).toInt())
                file.seek(offset)
                file.readFully(bytes)
                mapOf("data" to bytes, "next" to offset + bytes.size, "more" to (offset + bytes.size < size))
            }
        }
    }

    fun remove(instance: String, id: String?) {
        ProfileStore(app).use { store ->
            val db = store.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                val ref = requireAsset(db, instance, id)
                db.delete("asset_refs", "profile=? AND instance=? AND asset=?", arrayOf(profile, instance, ref))
                changed(db, profile)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    companion object {
        private val DIGEST = Regex("[0-9a-f]{64}")
        private fun metadata(id: String, name: String, mime: String, bytes: Long) =
            mapOf("id" to id, "name" to name, "mime" to mime, "bytes" to bytes)

        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE asset_objects(id TEXT PRIMARY KEY,bytes INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE asset_refs(profile TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE," +
                "instance TEXT NOT NULL,asset TEXT NOT NULL REFERENCES asset_objects(id),name TEXT NOT NULL,mime TEXT NOT NULL," +
                "PRIMARY KEY(profile,instance,asset)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX asset_refcount ON asset_refs(asset)")
            db.execSQL("CREATE TABLE asset_versions(profile TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE,version INTEGER NOT NULL)")
            db.execSQL("ALTER TABLE previews ADD COLUMN asset_base INTEGER NOT NULL DEFAULT 0")
        }

        fun copy(db: SQLiteDatabase, from: String, to: String) {
            db.execSQL("INSERT INTO asset_refs SELECT ?,instance,asset,name,mime FROM asset_refs WHERE profile=?", arrayOf(to, from))
        }
        private fun version(db: SQLiteDatabase, profile: String) = DatabaseUtils.longForQuery(db,
            "SELECT COALESCE((SELECT version FROM asset_versions WHERE profile=?),0)", arrayOf(profile))
        fun changed(db: SQLiteDatabase, profile: String) {
            db.execSQL("INSERT OR REPLACE INTO asset_versions VALUES(?,?)", arrayOf<Any>(profile, version(db, profile) + 1))
        }
        fun snapshot(db: SQLiteDatabase, source: String, draft: String) {
            copy(db, source, draft)
            db.execSQL("UPDATE previews SET asset_base=? WHERE draft=?", arrayOf<Any>(version(db, source), draft))
        }
        fun adopt(db: SQLiteDatabase, draft: String, source: String) {
            if (version(db, draft) == 0L) return
            val base = DatabaseUtils.longForQuery(db, "SELECT asset_base FROM previews WHERE draft=?", arrayOf(draft))
            if (base != version(db, source)) throw HostError("revision_conflict", "线上配置的用户资产已经改变")
            db.delete("asset_refs", "profile=?", arrayOf(source))
            copy(db, draft, source)
            changed(db, source)
            db.delete("asset_versions", "profile=?", arrayOf(draft))
            db.execSQL("UPDATE previews SET asset_base=? WHERE draft=?", arrayOf<Any>(version(db, source), draft))
        }

        fun collect(context: Context): Long = ProfileStore(context).use { store ->
            val db = store.writableDatabase
            val objects = context.filesDir.toPath().resolve("asset-objects")
            val candidates = db.rawQuery("SELECT id FROM asset_objects WHERE NOT EXISTS(SELECT 1 FROM asset_refs WHERE asset=id)", null).use {
                buildList { while (it.moveToNext()) add(it.getString(0)) }
            }
            var bytes = 0L
            for (id in candidates) {
                db.beginTransactionNonExclusive()
                try {
                    if (db.delete("asset_objects", "id=? AND NOT EXISTS(SELECT 1 FROM asset_refs WHERE asset=?)", arrayOf(id, id)) != 0) {
                        val path = objects.resolve(id)
                        val size = path.toFile().length()
                        if (Files.deleteIfExists(path)) bytes += size
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            bytes
        }
    }
}
