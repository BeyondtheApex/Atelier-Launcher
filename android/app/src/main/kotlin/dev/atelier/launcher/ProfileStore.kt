package dev.atelier.launcher

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Stable profile IDs and transactionally isolated desktop settings. */
internal class ProfileStore(context: Context) : SQLiteOpenHelper(context, "launcher-profiles.db", null, 1), java.io.Closeable {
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
        ProfileFormats.create(db)
        CommonProfiles.create(db)
        StudioSettings.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {
        error("Unsupported Profile database upgrade $from -> $to")
    }

    fun active(): String = DatabaseUtils.stringForQuery(readableDatabase, "SELECT active FROM desktop WHERE singleton=1", null)

    fun list(): List<Profile> = profiles("SELECT id,name FROM profiles WHERE id IN (SELECT id FROM formal_profiles) ORDER BY rowid", null)
    fun forProject(project: String): List<Profile> = profiles("SELECT id,name FROM profiles WHERE project=? " +
        "AND id IN (SELECT id FROM formal_profiles WHERE project=?) ORDER BY rowid", arrayOf(project, project))

    private fun profiles(sql: String, args: Array<String>?): List<Profile> = readableDatabase.rawQuery(sql, args).use { rows ->
        buildList { while (rows.moveToNext()) add(Profile(rows.getString(0), rows.getString(1))) }
    }

    fun values() = ScopedValues(writableDatabase) { profile, instance, _, wallpaper -> CommonProfiles.notify(app, writableDatabase, profile, instance, wallpaper) }

    fun snapshot(profile: String): Map<String, String> =
        values().read(profile, "", null, true).values().mapValues { (_, value) -> value as String }

    fun set(profile: String, key: String, value: String) = setAll(profile, mapOf(key to value))
    fun setAll(profile: String, values: Map<String, String>) {
        values().write(profile, "", null, values, emptyList<String>())
    }
}
