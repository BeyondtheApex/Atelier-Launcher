package dev.atelier.launcher

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** Shared owners never participate in formal builds, rollback, or project removal. */
internal object CommonProfiles {
    const val ICONS = "@artwork"
    const val OWNER = "@common"
    const val LIBRARY = "launcher.library/v1"
    const val PAPER = "launcher.wallpaper/v1"
    const val THEME = "launcher.theme/v1"
    const val FONTS = "launcher.fonts/v1"
    const val LIVE = "liveProject"
    const val BUILD = "liveBuild"

    fun shared(scope: String) = scope == LIBRARY || scope == THEME || scope == PAPER || scope == FONTS ||
        IconSets.owns(scope) || AppNames.owns(scope)

    // Validate both SDK batches and edits made in the host, including preview copies.
    fun validate(scope: String, updates: Map<*, *>) {
        if (scope != THEME && scope != LIBRARY && scope != FONTS) return
        fun ids(input: Any?) = input is List<*> && input.all { it is String && it.isNotBlank() } &&
            input.toSet().size == input.size
        for ((field, value) in updates) {
            val valid = when (scope) {
                THEME -> value is String && when (field) {
                    "mode" -> value in ProfileTheme.modes
                    "seed" -> value == "auto" || value.matches(Regex("[0-9a-fA-F]{6}"))
                    "style" -> value in SystemPalette.styles
                    else -> false
                }
                FONTS -> field in setOf("title", "numbers", "body") && value is String &&
                    (value == "system" || value.matches(Regex("[0-9a-f]{64}")))
                else -> when (field) {
                    "pins", "dock", "hidden", "outsideIndex" -> ids(value)
                    "iconSource" -> value is String && IconRoutes.source(value) == value
                    "folders" -> {
                        val seen = hashSetOf<String>()
                        value is List<*> && value.all { row ->
                            if (row !is Map<*, *>) return@all false
                            val id = row["id"] as? String ?: return@all false
                            id.startsWith("folder:") && id.length > 7 && seen.add(id) &&
                                !(row["name"] as? String).isNullOrBlank() &&
                                (row["group"] == null || row["group"] is String) && ids(row["members"])
                        }
                    }
                    else -> false
                }
            }
            if (!valid) throw HostError("invalid_argument", "无效的 Profile 字段 $field")
        }
    }

    fun create(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO profiles VALUES('@artwork','@common','图标库')")
        db.execSQL("""CREATE TABLE profile_bindings(project TEXT PRIMARY KEY, owner TEXT NOT NULL
            REFERENCES profiles(id) ON DELETE RESTRICT)""")
        db.execSQL("CREATE INDEX profile_owner ON profile_bindings(owner)")
        db.execSQL("""CREATE TABLE preview_binding(draft TEXT PRIMARY KEY REFERENCES previews(draft)
            ON DELETE CASCADE, owner TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE preview_shared(draft TEXT REFERENCES previews(draft) ON DELETE CASCADE,
            instance TEXT, revision INTEGER, PRIMARY KEY(draft,instance))""")
    }

    fun <T> transaction(db: SQLiteDatabase, action: () -> T): T {
        db.beginTransactionNonExclusive()
        try { return action().also { db.setTransactionSuccessful() } }
        finally { db.endTransaction() }
    }

    data class Item(val id: String, val name: String, val uses: Int)
    fun list(db: SQLiteDatabase) = db.rawQuery("""SELECT p.id,p.name,count(b.project) FROM profiles p
        LEFT JOIN profile_bindings b ON b.owner=p.id WHERE p.project=? AND p.id!='@artwork' GROUP BY p.id ORDER BY p.rowid""", arrayOf(OWNER)).use { rows ->
        buildList { while (rows.moveToNext()) add(Item(rows.getString(0), rows.getString(1), rows.getInt(2))) }
    }

    fun find(db: SQLiteDatabase, project: String): String? =
        db.rawQuery("SELECT owner FROM profile_bindings WHERE project=?", arrayOf(project)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun projectName(c: Context, project: String) = if (project == ProfileStore.BUILTIN)
        c.getString(R.string.folio_wallpaper)
    else runCatching { ShellProjects(c).get(project).let { it.themeName ?: it.name() } }.getOrDefault(project)

    fun add(db: SQLiteDatabase, name: String, source: String? = null): String = transaction(db) {
        require(name.trim().length in 1..128)
        val id = "common-" + UUID.randomUUID()
        db.execSQL("INSERT INTO profiles VALUES(?,?,?)", arrayOf(id, OWNER, name.trim()))
        if (source != null) {
            checkOwner(db, source)
            ScopedValues.copy(db, source, id)
        }
        id
    }

    fun checkOwner(db: SQLiteDatabase, id: String) {
        require(id != ICONS)
        require(DatabaseUtils.longForQuery(db, "SELECT count(*) FROM profiles WHERE id=? AND project=?", arrayOf(id, OWNER)) == 1L)
    }

    fun ensureForHome(c: Context) = ProfileStore(c).use { ensure(it, DesktopDeployment.active(it.readableDatabase).project()) }

    fun ensure(store: ProfileStore, project: String): String {
        val db = store.writableDatabase
        find(db, project)?.let { return it }
        val name = projectName(store.context(), project).take(128)
        return transaction(db) {
            find(db, project) ?: add(db, name).also {
                db.execSQL("INSERT INTO profile_bindings VALUES(?,?)", arrayOf(project, it))
            }
        }
    }

    fun bind(store: ProfileStore, project: String, id: String, confirm: (SQLiteDatabase) -> Unit = {}) {
        val db = store.writableDatabase
        transaction(db) {
            checkOwner(db, id)
            confirm(db)
            db.execSQL("INSERT OR REPLACE INTO profile_bindings VALUES(?,?)", arrayOf(project, id))
        }
        notify(store.context(), db, id, null, true)
        if (DesktopDeployment.active(db).project() == project) ProfileTheme.apply(store.context())
    }

    // Preview drafts have private copies. They never write through to a live binding.
    fun owner(db: SQLiteDatabase, profile: String): String =
        if (db.path == ":memory:" || profile.startsWith("draft-") || profile.startsWith("common-") || profile == ICONS) profile else db.rawQuery("SELECT b.owner FROM formal_profiles p JOIN profile_bindings b ON b.project=p.project WHERE p.id=?",
            arrayOf(profile)).use { if (it.moveToFirst()) it.getString(0) else profile }

    fun notify(c: Context, db: SQLiteDatabase, id: String, scope: String?, wallpaper: Boolean) {
        if (id == ICONS) {
            db.rawQuery("SELECT id FROM formal_profiles", null).use { rows ->
                while (rows.moveToNext()) StorageEvents.publish(c, rows.getString(0), scope, false)
            }
            return
        }
        if (!id.startsWith("common-")) {
            StorageEvents.publish(c, id, scope, wallpaper)
            return
        }
        db.rawQuery("SELECT p.id FROM formal_profiles p JOIN profile_bindings b ON b.project=p.project WHERE b.owner=?",
            arrayOf(id)).use { rows ->
            while (rows.moveToNext()) StorageEvents.publish(c, rows.getString(0), scope, wallpaper)
        }
    }

    fun export(store: ProfileStore, id: String, stream: java.io.OutputStream) {
        val db = store.readableDatabase
        val c = store.context()
        ZipOutputStream(stream.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("profile.jsonl"))
            fun line(row: JSONObject) = zip.write((row.toString() + "\n").toByteArray())
            transaction(db) {
                checkOwner(db, id)
                val name = DatabaseUtils.stringForQuery(db, "SELECT name FROM profiles WHERE id=?", arrayOf(id))
                line(JSONObject().put("format","launcher-profile-v1").put("name",name))
                db.rawQuery("SELECT instance,name,value,kind FROM scope_values WHERE profile=? ORDER BY instance,name",arrayOf(id)).use { rows ->
                    while (rows.moveToNext()) {
                        val scope = rows.getString(0)
                        val key = rows.getString(1)
                        val value = rows.getString(2)
                        if (!shared(scope)) continue
                        line(JSONObject().put("scope",scope).put("key",key).put("value",value).put("kind",rows.getInt(3)))
                    }
                }
            }
            zip.closeEntry()
        }
    }
}
