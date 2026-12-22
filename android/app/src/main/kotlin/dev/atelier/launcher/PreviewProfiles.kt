package dev.atelier.launcher

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/** Each preview slot owns a profile snapshot and the revisions used for a later user-approved apply. */
internal object PreviewProfiles {
    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE previews(draft TEXT PRIMARY KEY REFERENCES profiles(id) ON DELETE CASCADE, " +
            "slot TEXT NOT NULL UNIQUE,source TEXT NOT NULL)")
        db.execSQL("CREATE TABLE preview_base(draft TEXT NOT NULL REFERENCES previews(draft) ON DELETE CASCADE," +
            "instance TEXT NOT NULL,revision INTEGER NOT NULL,PRIMARY KEY(draft,instance)) WITHOUT ROWID")
    }

    @JvmStatic fun owns(store: ProfileStore, draft: String?, project: String, slot: String): Boolean =
        draft != null && DatabaseUtils.longForQuery(store.readableDatabase,
            "SELECT EXISTS(SELECT 1 FROM previews JOIN profiles ON id=draft WHERE draft=? AND project=? AND slot=?)",
            arrayOf(draft, project, slot)) != 0L

    @JvmStatic fun open(store: ProfileStore, project: String, requested: String?, slot: String, format: Int): String {
        val db = store.writableDatabase
        val draft = "draft-" + UUID.randomUUID()
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("DELETE FROM profiles WHERE id IN (SELECT draft FROM previews WHERE slot=?)", arrayOf(slot))
            val profiles = store.forProject(project).filterNot { it.id().startsWith("wallpaper-") }
            val source = if (requested == null) {
                val active = store.active()
                profiles.firstOrNull { it.id() == active }?.id() ?: profiles.firstOrNull()?.id() ?: "project-$project"
            } else {
                if (profiles.none { it.id() == requested }) throw HostError("invalid_scope", "预览配置不属于本项目")
                requested
            }
            db.execSQL("INSERT INTO profiles VALUES(?,?,?)", arrayOf(draft, project, "预览草稿"))
            db.execSQL("INSERT INTO previews(draft,slot,source) VALUES(?,?,?)", arrayOf(draft, slot, source))
            val current = ProfileFormats.current(db, source)
            val base = if (current == format) source else ProfileFormats.snapshot(db, source, format) ?: source.takeIf { format > current }
            if (base != null) {
                ScopedValues.copy(db, base, draft)
                UserAssets.snapshot(db, base, draft)
                DatabaseCatalog.copy(store, base, draft, true)
                WidgetPlacements.snapshot(db, base, draft)
                saveBase(db, draft, base)
            }
            val owner = CommonProfiles.ensure(store,project)
            db.execSQL("INSERT INTO preview_binding VALUES(?,?)",arrayOf(draft,owner))
            ScopedValues.copy(db,owner,draft)
            ScopedValues.copy(db,CommonProfiles.ICONS,draft)
            baseline(db,draft,owner)
            db.execSQL("UPDATE previews SET format_epoch=?,data_format=? WHERE draft=?",
                arrayOf<Any>(ProfileFormats.epoch(db, source), format, draft))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return draft
    }

    private fun baseline(db: SQLiteDatabase, draft: String, owner: String) {
        db.delete("preview_shared","draft=?",arrayOf(draft))
        db.execSQL("INSERT INTO preview_shared SELECT ?,instance,revision FROM scope_revisions WHERE profile IN (?,?)",
            arrayOf(draft,owner,CommonProfiles.ICONS))
    }

    private fun applyShared(db: SQLiteDatabase, project: String, draft: String, source: String) {
        val owner = DatabaseUtils.stringForQuery(db,"SELECT owner FROM preview_binding WHERE draft=?",arrayOf(draft))
        if (CommonProfiles.find(db,project) != owner) throw HostError("revision_conflict","已切换 Profile，请重新打开预览")
        val changed = db.rawQuery("""SELECT s.instance,b.revision FROM scope_revisions s LEFT JOIN preview_shared b
            ON b.draft=s.profile AND b.instance=s.instance WHERE s.profile=? AND (b.revision IS NULL OR b.revision!=s.revision)""",
            arrayOf(draft)).use { rows -> buildList {
                while (rows.moveToNext()) add(rows.getString(0) to rows.getLong(1))
            } }
        for ((scope,prior) in changed) {
            if (!CommonProfiles.shared(scope)) continue
            val destination = if (scope.startsWith(IconSets.PREFIX)) CommonProfiles.ICONS else owner
            val latest = DatabaseUtils.longForQuery(db,"SELECT coalesce(max(revision),0) FROM scope_revisions WHERE profile=? AND instance=?",
                arrayOf(destination,scope))
            if (latest != prior) throw HostError("revision_conflict","Profile 或图标库已变更，请重新打开预览")
            db.delete("scope_revisions","profile=? AND instance=?",arrayOf(destination,scope))
            db.execSQL("INSERT INTO scope_revisions SELECT ?,instance,revision FROM scope_revisions WHERE profile=? AND instance=?",arrayOf(destination,draft,scope))
            db.execSQL("INSERT INTO scope_values SELECT ?,instance,name,value,kind FROM scope_values WHERE profile=? AND instance=?",arrayOf(destination,draft,scope))
        }
        val scopes = db.rawQuery("SELECT instance FROM scope_revisions WHERE profile=?",arrayOf(source)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        for (scope in scopes) if (CommonProfiles.shared(scope)) db.delete("scope_revisions","profile=? AND instance=?",arrayOf(source,scope))
        // Keep the original baseline for untouched draft keys so later edits cannot overwrite newer values.
        for ((scope,_) in changed) if (CommonProfiles.shared(scope))
            db.execSQL("INSERT OR REPLACE INTO preview_shared SELECT profile,instance,revision FROM scope_revisions WHERE profile=? AND instance=?",arrayOf(draft,scope))
    }

    private fun saveBase(db: SQLiteDatabase, draft: String, source: String) {
        db.delete("preview_base", "draft=?", arrayOf(draft))
        db.execSQL("INSERT INTO preview_base SELECT ?,instance,revision FROM scope_revisions WHERE profile=?", arrayOf(draft, source))
    }

    @JvmStatic fun apply(context: Context, store: ProfileStore, draft: String, project: ShellProjects.Project) {
        val db = store.writableDatabase
        val source: String
        db.beginTransactionNonExclusive()
        try {
            source = DatabaseUtils.stringForQuery(db, "SELECT source FROM previews JOIN profiles ON draft=id WHERE draft=? AND project=?",
                arrayOf(draft, project.id()))
            db.rawQuery("SELECT data_format,format_epoch FROM previews WHERE draft=?", arrayOf(draft)).use { row ->
                if (!row.moveToFirst() || row.getInt(0) != ProfileFormats.current(db, source))
                    throw HostError("revision_conflict", "请先采用相同数据版本的桌面代码，再重新打开预览")
                if (row.getLong(1) != ProfileFormats.epoch(db, source))
                    throw HostError("revision_conflict", "配置的数据版本已经切换，请重新打开预览")
            }
            val live = "SELECT instance,revision FROM scope_revisions WHERE profile=?"
            val base = "SELECT instance,revision FROM preview_base WHERE draft=?"
            if (differs(db, live, source, base, draft) || differs(db, base, draft, live, source))
                throw HostError("revision_conflict", "线上配置在预览期间发生变化，请重新打开预览后合并修改")
            db.execSQL("INSERT OR IGNORE INTO profiles VALUES(?,?,?)", arrayOf(source, project.id(), project.name()))
            db.delete("scope_revisions", "profile=?", arrayOf(source))
            ScopedValues.copy(db, draft, source)
            applyShared(db, project.id(), draft, source)
            UserAssets.adopt(db, draft, source)
            DatabaseCatalog.adopt(store, draft, source)
            WidgetPlacements.apply(db, draft, source)
            saveBase(db, draft, source)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        CommonProfiles.notify(context, db, CommonProfiles.owner(db,source), null, true)
    }

    private fun differs(db: SQLiteDatabase, left: String, a: String, right: String, b: String) =
        DatabaseUtils.longForQuery(db, "SELECT EXISTS($left EXCEPT $right)", arrayOf(a, b)) != 0L

    @JvmStatic fun discard(store: ProfileStore, draft: String?) {
        if (draft != null) store.writableDatabase.execSQL("DELETE FROM profiles WHERE id IN (SELECT draft FROM previews WHERE draft=?)", arrayOf(draft))
    }
}
