package dev.flutterlauncher.home

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Profiles and snapshots share immutable files until a writer detaches its own copy. */
internal object DatabaseCatalog {
    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE db_migrated(profile TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE)")
        db.execSQL("CREATE TABLE db_files(file TEXT PRIMARY KEY)")
        db.execSQL("CREATE TABLE db_refs(profile TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE," +
            "scope TEXT NOT NULL,name TEXT NOT NULL,file TEXT NOT NULL REFERENCES db_files," +
            "PRIMARY KEY(profile,scope,name)) WITHOUT ROWID")
        db.execSQL("CREATE INDEX db_refs_file ON db_refs(file)")
        db.execSQL("CREATE TABLE preview_db_base(draft TEXT NOT NULL REFERENCES previews(draft) ON DELETE CASCADE," +
            "scope TEXT NOT NULL,name TEXT NOT NULL,file TEXT NOT NULL REFERENCES db_files," +
            "PRIMARY KEY(draft,scope,name)) WITHOUT ROWID")
        db.execSQL("CREATE INDEX db_base_file ON preview_db_base(file)")
        db.execSQL("CREATE TABLE db_staging(file TEXT PRIMARY KEY,profile TEXT NOT NULL)")
    }

    class Lease @Throws(IOException::class) constructor(context: Context, profile: String) : AutoCloseable {
        private val channel: FileChannel
        private val lock: java.nio.channels.FileLock
        init {
            val dir = Files.createDirectories(context.noBackupFilesDir.toPath().resolve("database-locks"))
            channel = FileChannel.open(dir.resolve(ScopedDatabases.component(profile)),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            try {
                lock = channel.tryLock() ?: throw HostError("busy", "配置中的业务库正在使用")
            } catch (_: OverlappingFileLockException) {
                channel.close()
                throw HostError("busy", "配置中的业务库正在使用")
            } catch (failure: Exception) {
                channel.close()
                throw failure
            }
        }
        @Throws(IOException::class) override fun close() {
            try { lock.release() } finally { channel.close() }
        }
    }

    @JvmStatic @Throws(IOException::class) fun migrate(context: Context, db: SQLiteDatabase, profile: String) {
        if (exists(db, "SELECT EXISTS(SELECT 1 FROM db_migrated WHERE profile=?)", profile)) return
        db.beginTransactionNonExclusive()
        try {
            val key = ScopedDatabases.component(profile)
            val root = context.filesDir.toPath().resolve("profile-databases").resolve(key)
            if (Files.isDirectory(root)) Files.newDirectoryStream(root).use { scopes ->
                for (scope in scopes) {
                    val instance = scope.fileName.toString()
                    if (!instance.matches(Regex("[a-f0-9]{64}")) || !Files.isDirectory(scope)) continue
                    Files.newDirectoryStream(scope, "*.sqlite").use { files ->
                        for (path in files) {
                            val name = path.fileName.toString()
                            if (name.matches(Regex("[A-Za-z0-9_-]{1,80}[.]sqlite")))
                                set(db, profile, instance, name.removeSuffix(".sqlite"), "profile-databases/$key/$instance/$name")
                        }
                    }
                }
            }
            db.execSQL("INSERT OR IGNORE INTO db_migrated VALUES(?)", arrayOf(profile))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    @JvmStatic fun prepareRemoval(store: ProfileStore, profile: String) {
        try { migrate(store.context(), store.writableDatabase, profile) }
        catch (_: IOException) { throw HostError("storage_unavailable", "无法读取待移除配置的业务库目录") }
    }

    fun lookup(db: SQLiteDatabase, profile: String, scope: String, name: String): String? =
        db.rawQuery("SELECT file FROM db_refs WHERE profile=? AND scope=? AND name=?", arrayOf(profile, scope, name)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    @JvmStatic fun stage(db: SQLiteDatabase, profile: String): String {
        val file = "business-objects/${UUID.randomUUID()}.sqlite"
        db.execSQL("INSERT INTO db_staging VALUES(?,?)", arrayOf(file, profile))
        return file
    }
    @JvmStatic @Throws(IOException::class) fun path(context: Context, file: String): Path =
        context.filesDir.toPath().toRealPath().resolve(file).also { Files.createDirectories(it.parent) }

    @JvmStatic fun set(db: SQLiteDatabase, profile: String, scope: String, name: String, file: String) {
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("INSERT OR IGNORE INTO db_files VALUES(?)", arrayOf(file))
            db.execSQL("INSERT OR REPLACE INTO db_refs VALUES(?,?,?,?)", arrayOf(profile, scope, name, file))
            db.delete("db_staging", "file=?", arrayOf(file))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun shared(db: SQLiteDatabase, file: String) = exists(db, "SELECT (SELECT COUNT(*) FROM db_refs WHERE file=?)>1 OR " +
        "EXISTS(SELECT 1 FROM preview_db_base WHERE file=?) OR EXISTS(SELECT 1 FROM db_backup_pins WHERE file=?)", file, file, file)

    private fun exists(db: SQLiteDatabase, sql: String, vararg args: String) = DatabaseUtils.longForQuery(db, sql, args) != 0L

    @JvmStatic @Throws(IOException::class) fun discardFile(context: Context, file: String) {
        val path = context.filesDir.toPath().resolve(file)
        Files.deleteIfExists(path)
        for (suffix in listOf("-journal", "-wal", "-shm")) Files.deleteIfExists(path.resolveSibling("${path.fileName}$suffix"))
    }

    @JvmStatic @Throws(IOException::class) fun collect(store: ProfileStore): Long {
        BackupDatabases.collectAbandoned(store)
        val db = store.writableDatabase
        val stages = db.rawQuery("SELECT file,profile FROM db_staging", null).use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getString(0), rows.getString(1)) }
        }
        for ((file, profile) in stages) {
            try {
                Lease(store.context(), profile).use {
                    if (exists(db, "SELECT EXISTS(SELECT 1 FROM db_staging WHERE file=?)", file)) {
                        discardFile(store.context(), file)
                        db.delete("db_staging", "file=?", arrayOf(file))
                    }
                }
            } catch (e: HostError) { if (e.code != "busy") throw e }
        }

        val unreferenced = "NOT EXISTS(SELECT 1 FROM db_refs r WHERE r.file=db_files.file) AND " +
            "NOT EXISTS(SELECT 1 FROM preview_db_base b WHERE b.file=db_files.file) AND " +
            "NOT EXISTS(SELECT 1 FROM db_backup_pins p WHERE p.file=db_files.file)"
        val files = db.rawQuery("SELECT file FROM db_files WHERE $unreferenced", null).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        var freed = 0L
        for (file in files) {
            db.beginTransactionNonExclusive()
            try {
                if (db.delete("db_files", "file=? AND $unreferenced", arrayOf(file)) != 0) {
                    freed += store.context().filesDir.toPath().resolve(file).toFile().length()
                    discardFile(store.context(), file)
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        return freed
    }

    @JvmStatic fun copy(store: ProfileStore, source: String, target: String, preview: Boolean) {
        try { Lease(store.context(), source).use { copyLocked(store, source, target, preview) } }
        catch (_: IOException) { throw HostError("storage_unavailable", "无法建立业务库快照") }
    }

    @JvmStatic @Throws(IOException::class) fun copyLocked(store: ProfileStore, source: String, target: String, preview: Boolean) {
        val db = store.writableDatabase
        if (exists(db, "SELECT EXISTS(SELECT 1 FROM profiles WHERE id=?)", source)) migrate(store.context(), db, source)
        db.execSQL("INSERT INTO db_refs SELECT ?,scope,name,file FROM db_refs WHERE profile=?", arrayOf(target, source))
        db.execSQL("INSERT OR IGNORE INTO db_migrated VALUES(?)", arrayOf(target))
        if (preview) db.execSQL("INSERT INTO preview_db_base SELECT ?,scope,name,file FROM db_refs WHERE profile=?", arrayOf(target, source))
    }

    private fun differs(db: SQLiteDatabase, profile: String, draft: String): Boolean {
        val live = "SELECT scope,name,file FROM db_refs WHERE profile=?"
        val base = "SELECT scope,name,file FROM preview_db_base WHERE draft=?"
        return exists(db, "SELECT EXISTS($live EXCEPT $base) OR EXISTS($base EXCEPT $live)", profile, draft, draft, profile)
    }

    @JvmStatic fun adopt(store: ProfileStore, draft: String, source: String) {
        val db = store.writableDatabase
        try {
            Lease(store.context(), draft).use {
                Lease(store.context(), source).use {
                    migrate(store.context(), db, draft)
                    migrate(store.context(), db, source)
                    if (!differs(db, draft, draft)) return
                    if (differs(db, source, draft)) throw HostError("revision_conflict", "线上业务库在预览期间已修改")
                    db.delete("db_refs", "profile=?", arrayOf(source))
                    db.execSQL("INSERT INTO db_refs SELECT ?,scope,name,file FROM db_refs WHERE profile=?", arrayOf(source, draft))
                    db.delete("preview_db_base", "draft=?", arrayOf(draft))
                    db.execSQL("INSERT INTO preview_db_base SELECT ?,scope,name,file FROM db_refs WHERE profile=?", arrayOf(draft, source))
                }
            }
        } catch (_: IOException) { throw HostError("storage_unavailable", "无法采用业务库快照") }
    }
}
