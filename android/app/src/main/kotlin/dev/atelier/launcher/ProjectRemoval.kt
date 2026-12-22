package dev.atelier.launcher

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

/** Retirement and reference checks share one transaction. Storage cleanup can resume after restart. */
internal object ProjectRemoval {
    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE retired_projects(project TEXT PRIMARY KEY,cleaned INTEGER NOT NULL DEFAULT 0)")
        for (table in listOf("profiles", "runtime_actions", "deployment")) {
            db.execSQL("CREATE TRIGGER retired_$table BEFORE INSERT ON $table " +
                "WHEN EXISTS(SELECT 1 FROM retired_projects WHERE project=NEW.project) " +
                "BEGIN SELECT RAISE(ABORT,'project_removed'); END")
        }
    }

    @JvmStatic fun requireAvailable(db: SQLiteDatabase, project: String) {
        if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM retired_projects WHERE project=?)", arrayOf(project)) != 0L)
            throw HostError("workspace_missing", "项目已删除")
    }

    @JvmStatic @Throws(IOException::class)
    fun remove(context: Context, project: String) {
        if (project == ProfileStore.BUILTIN) throw HostError("in_use", "内置项目需要保留")
        val id = UUID.fromString(project).toString()
        val jobs = BuildJobs.get(context)
        ProfileStore(context).use { store ->
            val db = store.writableDatabase
            synchronized(jobs) {
                if (jobs.hasPending(id)) throw HostError("in_use", "请先完成或取消该项目的构建任务")
                db.beginTransactionNonExclusive()
                try {
                    if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM scope_values " +
                            "WHERE instance=? AND name=? AND value=?)",
                            arrayOf(CommonProfiles.PAPER, CommonProfiles.LIVE, id)) != 0L)
                        throw HostError("in_use", "Profile 或预览正在使用此项目的动态壁纸，请先更换。")
                    val inUse = DatabaseUtils.longForQuery(db,
                        "SELECT EXISTS(SELECT 1 FROM deployment WHERE project=? " +
                            "UNION ALL SELECT 1 FROM previews JOIN profiles ON id=draft WHERE project=? " +
                            "UNION ALL SELECT 1 FROM runtime_actions WHERE project=? AND state IN ('dispatching','pending_user_action'))",
                        arrayOf(id, id, id))
                    if (inUse != 0L)
                        throw HostError("in_use", "活动、回退、预览或待处理操作正在引用此项目")
                    db.execSQL("INSERT OR IGNORE INTO retired_projects(project) VALUES(?)", arrayOf(id))
                    for (profile in store.forProject(id)) DatabaseCatalog.prepareRemoval(store, profile.id())
                    db.execSQL("DELETE FROM profile_builds WHERE profile IN (SELECT id FROM profiles WHERE project=?)", arrayOf(id))
                    for (table in listOf("profiles", "runtime_actions", "profile_requests", "capability_reviews",
                        "legacy_capability_builds", "formal_build_reviews", "studio_settings", "profile_bindings"))
                        db.delete(table, "project=?", arrayOf(id))
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            LauncherLink.disconnectProject(id)
            clean(store, id)
        }
    }

    @JvmStatic @Throws(IOException::class)
    fun recover(context: Context) {
        ProfileStore(context).use { store ->
            val pending = store.writableDatabase.rawQuery("SELECT project FROM retired_projects WHERE cleaned=0", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            for (id in pending) clean(store, id)
        }
    }

    private fun clean(store: ProfileStore, id: String) {
        val context = store.context()
        ProjectWorkspace.exclusive(context, id) { workspace ->
            DraftTransfer(context, id).remove()
            ShellProjects.removeTree(workspace.files.root)
            for (parent in listOf("builds", "jit-builds", "logs/builds", "formal-builds"))
                ShellProjects.removeTree(context.filesDir.toPath().resolve(parent).resolve(id))
            // Queued operations in other processes still reference the lock inode.
            val history = context.noBackupFilesDir.toPath().resolve("changes").resolve(id)
            Files.newDirectoryStream(history).use { children ->
                for (child in children) if (child.fileName.toString() != "lock") ShellProjects.removeTree(child)
            }
        }
        AccessStore(context).use { it.writableDatabase.delete("selections", "project=?", arrayOf(id)) }
        PreviewDiagnostics(context).use { it.writableDatabase.delete("events", "project=?", arrayOf(id)) }
        BuildJobs.get(context).forgetRetired(id)
        UserAssets.collect(context)
        DatabaseCatalog.collect(store)
        store.writableDatabase.execSQL("UPDATE retired_projects SET cleaned=1 WHERE project=?", arrayOf(id))
    }
}
