package dev.flutterlauncher.home

import android.appwidget.AppWidgetHost
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.util.UUID

/** Portable placement metadata and device-specific Android IDs have separate lifetimes. */
internal class WidgetPlacements(store: ProfileStore, private val profile: String) {
    private val db = store.writableDatabase

    data class Item(@get:JvmName("key") val key: String, @get:JvmName("provider") val provider: String,
                    @get:JvmName("user") val user: Long, @get:JvmName("label") val label: String,
                    @get:JvmName("widgetId") val widgetId: Int, @get:JvmName("state") val state: String,
                    @get:JvmName("height") val height: Int)

    fun profileName(): String =
        DatabaseUtils.stringForQuery(db, "SELECT name FROM profiles WHERE id=?", arrayOf(profile))

    companion object {
        private const val COLUMNS = "placement,provider,user,label,widget,state,height"
        @JvmStatic fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE widget_layout(profile TEXT NOT NULL REFERENCES profiles(id) ON DELETE CASCADE," +
                    "placement TEXT NOT NULL,provider TEXT NOT NULL,user INTEGER NOT NULL,label TEXT NOT NULL," +
                    "host INTEGER,widget INTEGER UNIQUE,state TEXT NOT NULL,height INTEGER NOT NULL," +
                    "PRIMARY KEY(profile,placement))")
            db.execSQL("CREATE TABLE widget_releases(host INTEGER NOT NULL,widget INTEGER PRIMARY KEY)")
            db.execSQL("CREATE TRIGGER widget_deleted AFTER DELETE ON widget_layout WHEN OLD.widget IS NOT NULL " +
                    "BEGIN INSERT OR IGNORE INTO widget_releases VALUES(OLD.host,OLD.widget); END")
            db.execSQL("CREATE TRIGGER widget_unbound AFTER UPDATE OF widget ON widget_layout " +
                    "WHEN OLD.widget IS NOT NULL AND OLD.widget IS NOT NEW.widget " +
                    "BEGIN INSERT OR IGNORE INTO widget_releases VALUES(OLD.host,OLD.widget); END")
            db.execSQL(
                    "CREATE TABLE widget_revisions(profile TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE," +
                    "revision INTEGER NOT NULL)")
            db.execSQL("ALTER TABLE previews ADD COLUMN widget_base INTEGER NOT NULL DEFAULT 0")
        }

        @JvmStatic fun addOrdering(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE widget_layout ADD COLUMN sort_index INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE widget_layout SET sort_index=rowid")
        }

        private fun revision(db: SQLiteDatabase, profile: String): Long {
            return DatabaseUtils.longForQuery(db,
                    "SELECT COALESCE(MAX(revision),0) FROM widget_revisions WHERE profile=?", arrayOf(profile))
        }

        private fun changed(db: SQLiteDatabase, profile: String) {
            db.execSQL("INSERT OR IGNORE INTO widget_revisions VALUES(?,0)", arrayOf(profile))
            db.execSQL("UPDATE widget_revisions SET revision=revision+1 WHERE profile=?", arrayOf(profile))
        }

        @JvmStatic fun copy(db: SQLiteDatabase, from: String, to: String) {
            db.execSQL("INSERT INTO widget_layout(profile,placement,provider,user,label,state,height,sort_index) " +
                            "SELECT ?,placement,provider,user,label,'unbound',height,sort_index FROM widget_layout " +
                            "WHERE profile=? AND state!='bindingNew' ORDER BY sort_index,rowid",
                    arrayOf(to, from))
        }

        @JvmStatic fun snapshot(db: SQLiteDatabase, from: String, draft: String) {
            copy(db, from, draft)
            db.execSQL("UPDATE previews SET widget_base=? WHERE draft=?", arrayOf<Any>(revision(db, from), draft))
        }

        @JvmStatic fun restoreFormat(db: SQLiteDatabase, from: String, to: String) {
            if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM widget_layout WHERE profile IN (?,?) " +
                    "AND state IN ('bindingNew','binding'))", arrayOf(from, to)) != 0L)
                throw HostError("busy", "请先完成系统小组件绑定")
            // Keep the target device ID only when the placement, provider and Android user still match.
            val match = "s.profile=? AND s.placement=widget_layout.placement " +
                    "AND s.provider=widget_layout.provider AND s.user=widget_layout.user"
            db.execSQL("DELETE FROM widget_layout WHERE profile=? AND NOT EXISTS(SELECT 1 FROM widget_layout s WHERE " +
                    match + ")", arrayOf(to, from))
            db.execSQL("UPDATE widget_layout SET height=(SELECT height FROM widget_layout s WHERE " + match +
                    "),sort_index=(SELECT sort_index FROM widget_layout s WHERE " + match + ") WHERE profile=?",
                    arrayOf(from, from, to))
            db.execSQL("INSERT OR IGNORE INTO widget_layout(profile,placement,provider,user,label,state,height,sort_index) " +
                    "SELECT ?,placement,provider,user,label,'unbound',height,sort_index FROM widget_layout WHERE profile=?",
                    arrayOf(to, from))
            changed(db, to)
        }

        @JvmStatic fun apply(db: SQLiteDatabase, draft: String, source: String) {
            if (revision(db, draft) == 0L)
                return
            if (DatabaseUtils.longForQuery(db,
                        "SELECT COUNT(*) FROM widget_layout WHERE profile IN (?,?) " +
                                "AND state IN ('bindingNew','binding')",
                        arrayOf(draft, source))
                    != 0L)
                throw HostError("busy", "请先完成系统小组件绑定")
            val base = DatabaseUtils.longForQuery(
                    db, "SELECT widget_base FROM previews WHERE draft=?", arrayOf(draft))
            if (base != revision(db, source))
                throw HostError("revision_conflict", "线上小组件布局已更新，请重新打开预览")
            db.execSQL("DELETE FROM widget_layout WHERE profile=? AND placement NOT IN " +
                            "(SELECT placement FROM widget_layout WHERE profile=?)",
                    arrayOf(source, draft))
            db.execSQL("UPDATE widget_layout SET height=(SELECT d.height FROM widget_layout d WHERE d.profile=? " +
                            "AND d.placement=widget_layout.placement), sort_index=(SELECT d.sort_index FROM " +
                              "widget_layout d " +
                            "WHERE d.profile=? AND d.placement=widget_layout.placement) WHERE profile=?",
                    arrayOf(draft, draft, source))
            db.execSQL("INSERT OR IGNORE INTO " +
                       "widget_layout(profile,placement,provider,user,label,state,height,sort_index) " +
                            "SELECT ?,placement,provider,user,label,'unbound',height,sort_index FROM widget_layout " +
                              "WHERE profile=? " +
                            "AND state IN ('ready','unbound') ORDER BY sort_index,rowid",
                    arrayOf(source, draft))
            changed(db, source)
            db.delete("widget_revisions", "profile=?", arrayOf(draft))
            db.execSQL("UPDATE previews SET widget_base=? WHERE draft=?", arrayOf<Any>(revision(db, source), draft))
        }


        @JvmStatic @JvmOverloads
        fun drain(context: Context, db: SQLiteDatabase, activeHostId: Int = 0, activeHost: AppWidgetHost? = null) {
            val pending = db.rawQuery("SELECT host,widget FROM widget_releases", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getInt(0) to rows.getInt(1)) }
            }
            for ((hostId, widgetId) in pending) {
                try {
                    val host = if (activeHostId == hostId && activeHost != null) activeHost else AppWidgetHost(context, hostId)
                    host.deleteAppWidgetId(widgetId)
                } catch (failure: RuntimeException) {
                    if (failure !is SecurityException && failure !is IllegalStateException) throw failure
                    Log.w("LauncherWidgets", "系统小组件 ID 等待下次释放", failure)
                    continue
                }
                db.delete("widget_releases", "host=? AND widget=?", arrayOf(hostId.toString(), widgetId.toString()))
            }
        }
    }

    private fun Cursor.item() = Item(getString(0), getString(1), getLong(2), getString(3), getInt(4), getString(5), getInt(6))

    fun list(): List<Item> = db.rawQuery("SELECT $COLUMNS FROM widget_layout WHERE profile=? ORDER BY sort_index,rowid",
        arrayOf(profile)).use { rows -> buildList { while (rows.moveToNext()) add(rows.item()) } }

    fun get(key: String): Item = db.rawQuery("SELECT $COLUMNS FROM widget_layout WHERE profile=? AND placement=?",
        arrayOf(profile, key)).use { rows ->
        if (!rows.moveToFirst()) throw HostError("invalid_scope", "此配置没有对应的小组件")
        rows.item()
    }

    private inline fun <T> transaction(block: () -> T): T {
        db.beginTransactionNonExclusive()
        try {
            val value = block()
            db.setTransactionSuccessful()
            return value
        } finally {
            db.endTransaction()
        }
    }

    fun begin(key: String?, provider: String, user: Long, label: String, height: Int, host: Int, widget: Int): String = transaction {
        val placement = key ?: UUID.randomUUID().toString()
        if (key == null) {
            db.execSQL("INSERT INTO widget_layout(profile,placement,provider,user,label,host,widget,state,height,sort_index) " +
                "SELECT ?,?,?,?,?,?,?,'bindingNew',?,COALESCE(MAX(sort_index),-1)+1 FROM widget_layout WHERE profile=?",
                arrayOf<Any>(profile, placement, provider, user, label, host, widget, height, profile))
        } else {
            val item = get(key)
            if (item.provider != provider || (item.user != -1L && item.user != user) || item.widgetId != 0)
                throw HostError("invalid_argument", "请重新选择要绑定的组件")
            db.execSQL("UPDATE widget_layout SET host=?,widget=?,user=?,state='binding' WHERE profile=? AND placement=?",
                arrayOf<Any>(host, widget, user, profile, key))
        }
        changed(db, profile)
        placement
    }

    fun finishBinding(key: String) = mutate("UPDATE widget_layout SET state='ready' WHERE profile=? AND placement=?", profile, key)

    fun cancelBinding(item: Item) {
        if (item.state == "bindingNew") remove(item.key)
        else mutate("UPDATE widget_layout SET widget=NULL,host=NULL,state='unbound' WHERE profile=? AND placement=?", profile, item.key)
    }

    fun cancelRequest(key: String, widgetId: Int, newPin: Boolean) = transaction {
        val args = arrayOf(profile, key, widgetId.toString())
        val match = "profile=? AND placement=? AND widget=?"
        val condition = if (newPin) match else "$match AND state='bindingNew'"
        var removed = db.delete("widget_layout", condition, args)
        if (removed == 0) {
            val row = ContentValues().apply {
                putNull("widget")
                putNull("host")
                put("state", "unbound")
            }
            removed = db.update("widget_layout", row, "$match AND state='binding'", args)
        }
        if (removed != 0) changed(db, profile)
    }

    fun move(key: String, position: Long) = transaction {
        val items = list().filterNot { it.state.startsWith("binding") }.toMutableList()
        val current = get(key)
        if (!items.remove(current) || position < 0 || position > items.size)
            throw HostError("invalid_argument", "小组件目标位置无效")
        items.add(position.toInt(), current)
        items.forEachIndexed { index, item ->
            db.execSQL("UPDATE widget_layout SET sort_index=? WHERE profile=? AND placement=?", arrayOf<Any>(index, profile, item.key))
        }
        changed(db, profile)
    }

    fun resize(key: String, height: Int) = mutate("UPDATE widget_layout SET height=? WHERE profile=? AND placement=?", height, profile, key)
    fun remove(key: String) = mutate("DELETE FROM widget_layout WHERE profile=? AND placement=?", profile, key)

    private fun mutate(sql: String, vararg args: Any) = transaction {
        db.execSQL(sql, args)
        changed(db, profile)
    }
}
