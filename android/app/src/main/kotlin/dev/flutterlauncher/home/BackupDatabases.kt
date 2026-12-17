package dev.flutterlauncher.home

import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.json.JSONException
import org.json.JSONObject

/** The pins keep each referenced database immutable while the backup is being copied. */
internal class BackupDatabases(private val store: ProfileStore) : AutoCloseable {
    private val owner = "backup-" + UUID.randomUUID()
    private val files = mutableMapOf<String, String>()
    private val selected = mutableMapOf<String, String>()
    private var lease: DatabaseCatalog.Lease? = null

    @Throws(IOException::class) fun pin(project: String, options: BackupProfiles.Options) {
        if (!options.personal && !options.instances) return
        lease = DatabaseCatalog.Lease(store.context(), owner)
        val db = store.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            for (profile in store.forProject(project)) {
                DatabaseCatalog.Lease(store.context(), profile.id()).use {
                    DatabaseCatalog.migrate(store.context(), db, profile.id())
                    db.rawQuery("SELECT scope,file FROM db_refs WHERE profile=?", arrayOf(profile.id())).use { rows ->
                        while (rows.moveToNext()) {
                            if (!included(rows.getString(0), options)) continue
                            val file = rows.getString(1)
                            if (file !in files) {
                                db.execSQL("INSERT INTO db_backup_pins VALUES(?,?)", arrayOf(owner, file))
                                files[file] = UUID.randomUUID().toString()
                            }
                        }
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @Throws(IOException::class, JSONException::class)
    fun writeRows(db: SQLiteDatabase, profile: String, options: BackupProfiles.Options, out: BufferedWriter) {
        if (lease == null) return
        db.rawQuery("SELECT scope,name,file FROM db_refs WHERE profile=? ORDER BY scope,name", arrayOf(profile)).use { rows ->
            while (rows.moveToNext()) {
                val scope = rows.getString(0)
                if (!included(scope, options)) continue
                val file = rows.getString(2)
                val id = files[file] ?: throw HostError("busy", "备份开始时业务库已更改，请重试")
                selected[id] = file
                out.write(JSONObject().put("type", "database").put("scope", scope)
                    .put("name", rows.getString(1)).put("id", id).toString())
                out.newLine()
            }
        }
    }

    @Throws(IOException::class) fun save(archive: Path): Set<String> {
        if (selected.isNotEmpty()) Files.createDirectories(archive.resolve("databases"))
        for ((id, file) in selected) {
            val source = DatabaseCatalog.path(store.context(), file)
            if (!Files.isRegularFile(source)) throw IOException("备份所需的业务库丢失")
            val db = ScopedSql.open(source.toString())
            try {
                val target = archive.resolve(member(id)).toFile().canonicalPath
                val copy = ScopedSql.open(target)
                try { ScopedSql.snapshot(db, copy) } finally { ScopedSql.close(copy) }
            } finally { ScopedSql.close(db) }
        }
        return selected.keys.toSet()
    }

    @Throws(IOException::class) override fun close() {
        val guard = lease ?: return
        try { store.writableDatabase.delete("db_backup_pins", "owner=?", arrayOf(owner)) }
        finally { lease = null; guard.close() }
    }

    class Restore @Throws(IOException::class) constructor(private val store: ProfileStore) : AutoCloseable {
        private val owner = "restore-" + UUID.randomUUID()
        private val guard = DatabaseCatalog.Lease(store.context(), owner)
        @JvmField val files = mutableMapOf<String, String>()

        @Throws(IOException::class) fun prepare(ids: Set<String>, archive: Path) {
            for (id in ids) {
                val file = DatabaseCatalog.stage(store.writableDatabase, owner)
                files[id] = file
                Files.copy(archive.resolve(member(id)), DatabaseCatalog.path(store.context(), file))
            }
        }
        @Throws(IOException::class) override fun close() {
            try {
                val db = store.writableDatabase
                for (file in files.values) {
                    if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM db_staging WHERE file=?)", arrayOf(file)) != 0L) {
                        DatabaseCatalog.discardFile(store.context(), file)
                        db.delete("db_staging", "file=?", arrayOf(file))
                    }
                }
            } finally { guard.close() }
        }
    }

    companion object {
        private val profileScope = ScopedDatabases.component("")
        private fun included(scope: String, options: BackupProfiles.Options) =
            options.personal || options.instances && scope != profileScope

        @JvmStatic fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE db_backup_pins(owner TEXT NOT NULL,file TEXT NOT NULL REFERENCES db_files," +
                "PRIMARY KEY(owner,file)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX db_backup_file ON db_backup_pins(file)")
        }

        @JvmStatic fun member(id: String) = "databases/$id.sqlite"

        @JvmStatic @Throws(JSONException::class, IOException::class)
        fun readRow(row: JSONObject, profile: String?, db: SQLiteDatabase?, archive: Path,
                    ids: MutableSet<String>, restored: Map<String, String>?) {
            val id = row.getString("id")
            val scope = row.getString("scope")
            val name = row.getString("name")
            if (!id.matches(Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) ||
                !scope.matches(Regex("[0-9a-f]{64}")) || !name.matches(Regex("[A-Za-z0-9_-]{1,80}")))
                throw IOException("备份中的业务库引用无效")
            if (ids.add(id) && !Files.isRegularFile(archive.resolve(member(id)))) throw IOException("备份缺少所引用的业务库")
            if (db != null) {
                val file = restored?.get(id) ?: throw IOException("业务库还未准备好")
                DatabaseCatalog.set(db, requireNotNull(profile), scope, name, file)
            }
        }

        @JvmStatic @Throws(IOException::class) fun collectAbandoned(store: ProfileStore) {
            val db = store.writableDatabase
            val owners = db.rawQuery("SELECT DISTINCT owner FROM db_backup_pins", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            for (owner in owners) {
                try {
                    DatabaseCatalog.Lease(store.context(), owner).use { db.delete("db_backup_pins", "owner=?", arrayOf(owner)) }
                } catch (e: HostError) { if (e.code != "busy") throw e }
            }
        }
    }
}
