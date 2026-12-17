package dev.flutterlauncher.home

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/** Stable profile IDs and transactionally isolated desktop settings. */
internal class ProfileStore(context: Context) : SQLiteOpenHelper(context, "launcher.db", null, 19), java.io.Closeable {
    private val app = context.applicationContext
    init { setWriteAheadLoggingEnabled(true) }

    data class Profile(private val id: String, private val name: String) {
        fun id() = id
        fun name() = name
        fun displayId() = id.removePrefix("project-").take(8)
        fun displayName(context: Context) = if (id == "default" && name == "默认桌面") context.getString(R.string.default_profile) else name
        fun label(context: Context) = displayName(context) + " · " + displayId()
    }

    companion object {
        const val BUILTIN = "builtin"
        @JvmStatic fun requireLive(db: SQLiteDatabase, id: String?): String {
            if (id.isNullOrEmpty()) throw HostError("invalid_argument", "缺少配置 ID")
            return db.rawQuery("SELECT project FROM formal_profiles WHERE id=?", arrayOf(id)).use {
                if (!it.moveToFirst()) throw HostError("profile_missing", "找不到桌面配置")
                it.getString(0)
            }
        }

        private fun validName(raw: String?): String {
            val name = raw.orEmpty().trim { it <= ' ' }
            if (name.length !in 1..128) throw HostError("invalid_argument", "配置名称需要 1 至 128 个字符")
            return name
        }
    }

    fun context(): Context = app
    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE profiles (id TEXT PRIMARY KEY, project TEXT NOT NULL, name TEXT NOT NULL)")
        ScopedValues.create(db)
        PreviewProfiles.create(db)
        db.execSQL("CREATE TABLE desktop (singleton INTEGER PRIMARY KEY CHECK(singleton=1), " +
                "active TEXT NOT NULL REFERENCES profiles(id))")
        db.execSQL("INSERT INTO profiles VALUES ('default', ?, '默认桌面')", arrayOf(BUILTIN))
        db.execSQL("INSERT INTO desktop VALUES (1, 'default')")
        DesktopDeployment.create(db)
        FormalBuilds.createReviews(db)
        WidgetPlacements.create(db)
        WidgetPlacements.addOrdering(db)
        PinnedShortcuts.create(db)
        PinnedShortcuts.createJournal(db)
        CapabilityReviews.create(db)
        RuntimeActions.create(db)
        ProfileCalls.createReceipts(db)
        ProjectCreations.createTable(db)
        ProjectRemoval.create(db)
        UserAssets.create(db)
        DatabaseCatalog.create(db)
        BackupDatabases.create(db)
        ProfileFormats.create(db)
        StudioSettings.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        if (from < 2) DesktopDeployment.create(db)
        if (from < 3) {
            ScopedValues.migratePreferences(db)
            PreviewProfiles.create(db)
        }
        if (from < 4) WidgetPlacements.create(db)
        if (from < 5) WidgetPlacements.addOrdering(db)
        if (from < 6) PinnedShortcuts.create(db)
        if (from < 7) PinnedShortcuts.createJournal(db)
        if (from < 8) CapabilityReviews.migrate(db)
        if (from < 9) RuntimeActions.create(db)
        if (from < 10) ProfileCalls.createReceipts(db)
        if (from < 11) ProjectCreations.createTable(db)
        if (from < 12) ProjectRemoval.create(db)
        if (from < 13) UserAssets.create(db)
        if (from < 14) DatabaseCatalog.create(db)
        if (from < 15) BackupDatabases.create(db)
        if (from < 16) ProfileFormats.create(db)
        if (from < 17) StudioSettings.create(db)
        if (from < 18) FormalBuilds.createReviews(db)
        if (from in 17..18) db.execSQL("ALTER TABLE studio_settings ADD COLUMN remote TEXT")
        if (from < 19) {
            // Carry forward only the previously shared project, once, in the upgrade transaction.
            val old = app.getSharedPreferences("launcher_link", Context.MODE_PRIVATE)
            if (old.contains("token")) old.getString("project", null)?.let { id ->
                if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false) &&
                    ShellProjects(app).installed(id)) StudioSettings.grantRemote(db, id)
            }
        }
    }

    fun active(): String = DatabaseUtils.stringForQuery(readableDatabase, "SELECT active FROM desktop WHERE singleton=1", null)

    fun list(): List<Profile> = profiles("SELECT id,name FROM profiles WHERE id IN (SELECT id FROM formal_profiles) ORDER BY rowid", null)
    fun forProject(project: String): List<Profile> = profiles("SELECT id,name FROM profiles WHERE project=? " +
        "AND id IN (SELECT id FROM formal_profiles WHERE project=?) ORDER BY rowid", arrayOf(project, project))

    private fun profiles(sql: String, args: Array<String>?): List<Profile> = readableDatabase.rawQuery(sql, args).use { rows ->
        buildList { while (rows.moveToNext()) add(Profile(rows.getString(0), rows.getString(1))) }
    }

    fun copy(source: String, name: String?): String {
        val id = UUID.randomUUID().toString()
        val db = writableDatabase
        db.beginTransaction()
        try {
            requireLive(db, source)
            db.execSQL("INSERT INTO profiles SELECT ?,project,? FROM profiles WHERE id=?", arrayOf(id, validName(name), source))
            ScopedValues.copy(db, source, id)
            UserAssets.copy(db, source, id)
            DatabaseCatalog.copy(this, source, id, false)
            WidgetPlacements.copy(db, source, id)
            ProfileFormats.set(db, id, ProfileFormats.current(db, source))
            db.execSQL("INSERT INTO profile_builds SELECT ?,build FROM profile_builds WHERE profile=?", arrayOf(id, source))
            db.setTransactionSuccessful()
            return id
        } finally { db.endTransaction() }
    }

    fun create(project: String, name: String?): String {
        val id = UUID.randomUUID().toString()
        writableDatabase.execSQL("INSERT INTO profiles(id,project,name) VALUES(?,?,?)", arrayOf(id, project, validName(name)))
        return id
    }

    fun rename(id: String, name: String?) {
        val fields = ContentValues().apply { put("name", validName(name)) }
        if (writableDatabase.update("profiles", fields, "id=? AND id IN (SELECT id FROM formal_profiles)", arrayOf(id)) != 1)
            throw HostError("profile_missing", "找不到桌面配置")
    }

    fun remove(project: String, id: String) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            if (project != requireLive(db, id)) throw HostError("invalid_scope", "配置不属于本项目")
            if (id == "default" || DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM deployment WHERE profile=? " +
                "UNION ALL SELECT 1 FROM previews WHERE source=? UNION ALL SELECT 1 FROM runtime_actions WHERE profile=? " +
                "AND state IN ('pending_user_action','dispatching'))", arrayOf(id, id, id)) != 0L)
                throw HostError("in_use", "默认配置、运行或回退版本、预览和待处理请求引用的配置需要保留")
            DatabaseCatalog.prepareRemoval(this, id)
            db.delete("profile_builds", "profile=?", arrayOf(id))
            db.delete("profiles", "id=?", arrayOf(id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun values() = ScopedValues(writableDatabase) { profile, instance, _, wallpaper -> StorageEvents.publish(app, profile, instance, wallpaper) }

    fun snapshot(profile: String): Map<String, String> =
        values().read(profile, "", null, true).values().mapValues { (_, value) -> value as String }

    fun set(profile: String, key: String, value: String) = setAll(profile, mapOf(key to value))
    fun setAll(profile: String, values: Map<String, String>) {
        values().write(profile, "", null, values, emptyList<String>())
    }
}
