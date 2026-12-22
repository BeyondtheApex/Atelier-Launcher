package dev.atelier.launcher

import android.content.ContentValues
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Profile and instance are separate columns. The empty instance denotes profile-wide settings. */
internal class ScopedValues(private val db: SQLiteDatabase, private val onCommit: OnCommit) {
    class Snapshot(private val revision: Long, private val values: MutableMap<String, Any?>) {
        fun revision() = revision
        fun values() = values
        fun result(): MutableMap<String, Any?> = linkedMapOf("revision" to revision, "values" to values)
    }

    fun interface OnCommit {
        fun changed(profile: String, instance: String, revision: Long, wallpaper: Boolean)
    }

    private data class Value(val name: String, val text: String, val kind: Int)

    fun read(source: String, instance: String, keys: List<String>?, stringsOnly: Boolean): Snapshot {
        val profile = if (CommonProfiles.shared(instance)) CommonProfiles.owner(db, source) else source
        // Android may execute a multi-window cursor query more than once. Pin the snapshot across windows.
        if (keys != null && keys.size <= 1) return readSnapshot(profile, instance, keys, stringsOnly)
        if (Build.VERSION.SDK_INT >= 35) db.beginTransactionReadOnly() else db.beginTransactionNonExclusive()
        return try {
            readSnapshot(profile, instance, keys, stringsOnly).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    private fun readSnapshot(profile: String, instance: String, keys: List<String>?, stringsOnly: Boolean): Snapshot {
        val args = mutableListOf<String>()
        var filter = if (stringsOnly) " AND v.kind=0" else ""
        if (keys != null) {
            if (keys.size > 256) throw HostError("invalid_argument", "每次最多读取 256 个指定键")
            filter += if (keys.isEmpty()) " AND 0" else " AND v.name IN (" + keys.joinToString(",") { "?" } + ")"
            keys.mapTo(args, ::key)
        }
        args.add(profile)
        args.add(instance)
        val values = linkedMapOf<String, Any?>()
        var revision = 0L
        var characters = 0L
        db.rawQuery("SELECT r.revision,v.name,v.value,v.kind FROM scope_revisions r " +
            "LEFT JOIN scope_values v ON r.profile=v.profile AND r.instance=v.instance" + filter +
            " WHERE r.profile=? AND r.instance=?", args.toTypedArray()).use { rows ->
            while (rows.moveToNext()) {
                revision = rows.getLong(0)
                if (rows.isNull(1)) continue
                val text = rows.getString(2)
                characters += text.length
                if (characters > 4L * 1024 * 1024) throw HostError("result_too_large", "请按键分批读取")
                values[rows.getString(1)] = decode(text, rows.getInt(3))
            }
        }
        return Snapshot(revision, values)
    }

    fun write(source: String, instance: String, expected: Number?, updates: Map<*, *>, deletes: List<String>): Long {
        if (updates.size + deletes.size > 256) throw HostError("invalid_argument", "每批最多更改 256 个键")
        CommonProfiles.validate(instance, updates)
        val entries = updates.map { encode(it.key, it.value) }
        for (name in deletes) {
            if (updates.containsKey(key(name))) throw HostError("invalid_argument", "同一批不能写入并删除同一键")
        }
        var changed = false
        val profile: String
        var revision: Long
        db.beginTransactionNonExclusive()
        try {
            profile = if (CommonProfiles.shared(instance)) CommonProfiles.owner(db, source) else source
            val scope = arrayOf(profile, instance)
            revision = DatabaseUtils.longForQuery(db, "SELECT COALESCE(MAX(revision),0) FROM scope_revisions " +
                "WHERE profile=? AND instance=?", scope)
            if (expected != null && expected.toLong() != revision)
                throw HostError("revision_conflict", "存储已更新，当前修订为 $revision")
            if (entries.isNotEmpty()) {
                db.execSQL("INSERT OR IGNORE INTO scope_revisions VALUES(?,?,0)", scope)
                val row = ContentValues().apply {
                    put("profile", profile)
                    put("instance", instance)
                }
                for (entry in entries) {
                    row.put("name", entry.name)
                    row.put("value", entry.text)
                    row.put("kind", entry.kind)
                    db.replaceOrThrow("scope_values", null, row)
                }
                changed = true
            }
            for (name in deletes) {
                if (db.delete("scope_values", "profile=? AND instance=? AND name=?", arrayOf(profile, instance, name)) > 0)
                    changed = true
            }
            if (changed) {
                revision++
                db.execSQL("UPDATE scope_revisions SET revision=? WHERE profile=? AND instance=?", arrayOf<Any>(revision, profile, instance))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (changed) onCommit.changed(profile, instance, revision, instance == CommonProfiles.PAPER ||
            instance.isEmpty() && WallpaperLayout.KEYS.any { it in updates || it in deletes })
        return revision
    }

    companion object {
        @JvmStatic fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE scope_revisions(profile TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE," +
                "instance TEXT NOT NULL,revision INTEGER NOT NULL,PRIMARY KEY(profile,instance)) WITHOUT ROWID")
            db.execSQL("CREATE TABLE scope_values(profile TEXT NOT NULL,instance TEXT NOT NULL,name TEXT NOT NULL," +
                "value TEXT NOT NULL,kind INTEGER NOT NULL,PRIMARY KEY(profile,instance,name)," +
                "FOREIGN KEY(profile,instance) REFERENCES scope_revisions ON DELETE CASCADE) WITHOUT ROWID")
        }

        @JvmStatic fun migratePreferences(db: SQLiteDatabase) {
            create(db)
            db.execSQL("INSERT INTO scope_revisions SELECT DISTINCT profile,'',1 FROM preferences")
            db.execSQL("INSERT INTO scope_values SELECT profile,'',name,value,0 FROM preferences")
            db.execSQL("DROP TABLE preferences")
        }

        @JvmStatic fun instance(id: String?): String {
            if (id == null) return ""
            if (id.isEmpty() || id.length > 160 || '\u0000' in id) throw HostError("invalid_argument", "组件实例 ID 无效")
            return id
        }

        private fun key(name: Any?): String {
            if (name !is String || name.isEmpty() || name.length > 256 || '\u0000' in name)
                throw HostError("invalid_argument", "存储键无效")
            return name
        }

        private fun jsonValue(raw: Any?, depth: Int): Any {
            if (depth > 32) throw HostError("invalid_argument", "值的嵌套超过 32 层")
            return when (raw) {
                null -> JSONObject.NULL
                is String, is Boolean, is Int, is Long -> raw
                is Double -> if (raw.isFinite()) raw else throw HostError("invalid_argument", "存储值必须可以用 JSON 表示")
                is List<*> -> JSONArray().apply { raw.forEach { put(jsonValue(it, depth + 1)) } }
                is Map<*, *> -> JSONObject().apply {
                    for ((name, value) in raw) {
                        if (name !is String) throw HostError("invalid_argument", "对象键必须为字符串")
                        put(name, jsonValue(value, depth + 1))
                    }
                }
                else -> throw HostError("invalid_argument", "存储值必须可以用 JSON 表示")
            }
        }

        @JvmStatic @Throws(JSONException::class)
        fun encodedJson(raw: Any?) = jsonValue(raw, 0).toString()

        private fun encode(name: Any?, raw: Any?): Value {
            val text = try { if (raw is String) raw else encodedJson(raw) }
                catch (_: JSONException) { throw HostError("invalid_argument", "存储值无效") }
            if (text.length > 262144) throw HostError("invalid_argument", "单个键值超过大小限制")
            return Value(key(name), text, if (raw is String) 0 else 1)
        }

        private fun decode(text: String, kind: Int): Any? {
            if (kind == 0) return text
            return try { HostOperations.value(JSONTokener(text).nextValue()) }
                catch (_: JSONException) { throw HostError("storage_corrupt", "无法解码存储值") }
        }

        @JvmStatic fun copy(db: SQLiteDatabase, from: String, to: String) {
            db.execSQL("INSERT INTO scope_revisions SELECT ?,instance,revision FROM scope_revisions WHERE profile=?", arrayOf(to, from))
            db.execSQL("INSERT INTO scope_values SELECT ?,instance,name,value,kind FROM scope_values WHERE profile=?", arrayOf(to, from))
        }

        @JvmStatic fun restoreFormat(db: SQLiteDatabase, from: String, to: String) {
            // Preserve revision tombstones so compare-and-set still detects a round trip through older data.
            db.execSQL("UPDATE scope_revisions SET revision=revision+1 WHERE profile=?", arrayOf(to))
            db.delete("scope_values", "profile=?", arrayOf(to))
            db.execSQL("INSERT OR IGNORE INTO scope_revisions SELECT ?,instance,revision+1 FROM scope_revisions WHERE profile=?", arrayOf(to, from))
            db.execSQL("INSERT INTO scope_values SELECT ?,instance,name,value,kind FROM scope_values WHERE profile=?", arrayOf(to, from))
        }
    }
}
