package dev.atelier.launcher

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase

/** Stored preference and the effective wallpaper intentionally have different lifetimes. */
internal object PaperPolicy {
    data class Live(val project: String, val build: String) {
        val builtin get() = project == ProfileStore.BUILTIN
        fun installed(c: Context) = runCatching {
            val expected = ComponentName(c, if (builtin) FolioWallpaperService::class.java else FlutterWallpaperService::class.java)
            WallpaperManager.getInstance(c).wallpaperInfo?.component == expected
        }.getOrDefault(false)
    }

    fun standalone(c: Context, project: String): Boolean = if (project == ProfileStore.BUILTIN) BuildConfig.STANDALONE_WALLPAPER else
        runCatching { ShellProjects(c).get(project).catalog?.optBoolean("standaloneWallpaper", true) != false }.getOrDefault(false)

    fun locked(c: Context, v: DesktopDeployment.Version): Boolean {
        if (v.project() == ProfileStore.BUILTIN) return !BuildConfig.ALLOW_OTHER_WALLPAPERS
        if (v.build().isEmpty()) return false
        return runCatching {
            val manifest = OfflinePub.json(FormalBuilds.directory(c, v.project(), v.build()).resolve(BuildManifest.NAME))
            !manifest.optBoolean("allowOtherWallpapers", true) && OutputTargets.read(manifest).has(OutputTargets.PAPER)
        }.getOrDefault(false)
    }

    fun forced(c: Context, db: SQLiteDatabase, id: String): Boolean {
        if (id.startsWith("common-") || id.startsWith("draft-")) return false
        val v = DesktopDeployment.get(db, "starting") ?: DesktopDeployment.active(db)
        return v.profile() == id && locked(c, v)
    }

    fun saved(store: ProfileStore, owner: String): Live? {
        val row = store.values().read(owner, CommonProfiles.PAPER, null, true).values()
        val project = row[CommonProfiles.LIVE] as? String ?: return null
        return Live(project, row[CommonProfiles.BUILD] as? String ?: "")
    }

    fun effective(store: ProfileStore, v: DesktopDeployment.Version): Live? {
        val id = CommonProfiles.ensure(store, v.project())
        return if (locked(store.context(), v)) Live(v.project(), v.build()) else saved(store, id)
    }

    fun prepare(store: ProfileStore, version: DesktopDeployment.Version, digest: String?): Live? {
        val c = store.context()
        val db = store.writableDatabase
        val paper = effective(store, version) ?: return null
        if (paper.builtin) return paper
        val notify = CommonProfiles.transaction(db) {
            if (locked(c, version) && digest != null)
                check(FormalBuilds.recordReview(db, version.project(), version.build(), digest))
            val directory = FormalBuilds.directory(c, paper.project, paper.build)
            if (paper.project != version.project())
                require(OfflinePub.json(directory.resolve(BuildManifest.NAME)).optBoolean("standaloneWallpaper", true))
            val profile = if (paper.project == version.project()) version.profile() else "wallpaper-" + paper.project
            db.execSQL("INSERT OR IGNORE INTO profiles VALUES(?,?,?)",
                arrayOf(profile, paper.project, CommonProfiles.projectName(c, paper.project) + " · 壁纸"))
            val next = DesktopDeployment.Version(profile, paper.project, paper.build)
            check(WallpaperDeployment.valid(c, db, next)) { "壁纸版本已失效，请重新选择已审核的 AOT 版本" }
            val current = DesktopDeployment.get(db, WallpaperDeployment.NEXT) ?: DesktopDeployment.get(db, WallpaperDeployment.ACTIVE)
            if (current == next) false else {
                DesktopDeployment.put(db, WallpaperDeployment.NEXT, next)
                true
            }
        }
        if (notify) c.sendBroadcast(Intent(WallpaperDeployment.CHANGED).setPackage(c.packageName))
        return paper
    }

    fun select(activity: Activity, requested: String?, project: String, build: String) {
        require(standalone(activity, project))
        ProfileStore(activity).use { store ->
            val v = DesktopDeployment.active(store.readableDatabase)
            val active = CommonProfiles.ensure(store, v.project())
            val owner = requested ?: active
            CommonProfiles.checkOwner(store.readableDatabase, owner)
            store.values().write(owner, CommonProfiles.PAPER, null, mapOf(
                CommonProfiles.LIVE to project, CommonProfiles.BUILD to build, "wallpaperMode" to "system"), WallpaperLayout.KEYS - "wallpaperMode")
            if (owner == active && !locked(activity, v)) {
                val shell = activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window)
                shell?.desktopSetup?.beforeLeaving(v, onlyPaper = true) {}
            }
        }
    }
}
