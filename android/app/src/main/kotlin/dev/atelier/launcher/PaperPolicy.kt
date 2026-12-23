package dev.atelier.launcher

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase

/** Stored preference and the effective wallpaper intentionally have different lifetimes. */
internal object PaperPolicy {
    data class Live(val project: String, val build: String) {
        val builtin get() = project == ProfileStore.BUILTIN
        private fun component(c: Context) =
            ComponentName(c, if (builtin) FolioWallpaperService::class.java else FlutterWallpaperService::class.java)

        fun support(c: Context): Support {
            if (builtin) return Support(BuildConfig.PAPER_HOME, BuildConfig.PAPER_LOCK)
            val manifest = OfflinePub.json(FormalBuilds.directory(c, project, build).resolve(BuildManifest.NAME))
            val flags = OutputTargets.wallpaperSupport(manifest)
            return Support(flags.getBoolean("home"), flags.getBoolean("lock"))
        }

        fun placement(c: Context): Placement = runCatching {
            val wm = WallpaperManager.getInstance(c)
            val expected = component(c)
            val home = wm.wallpaperInfo?.component == expected
            val lockId = wm.getWallpaperId(WallpaperManager.FLAG_LOCK)
            val lock = when {
                android.os.Build.VERSION.SDK_INT < 34 -> null
                wm.getWallpaperInfo(WallpaperManager.FLAG_LOCK)?.component == expected -> true
                lockId < 0 && home -> true // Shared engine, no separate lock wallpaper.
                else -> null
            }
            Placement(home, lock, wm.getWallpaperId(WallpaperManager.FLAG_SYSTEM), lockId)
        }.getOrDefault(Placement(false, null, -1, -1))
    }

    data class Placement(val home: Boolean, val lock: Boolean?, val homeId: Int, val lockId: Int)
    data class Support(val home: Boolean, val lock: Boolean) {
        fun mismatch(p: Placement) = when {
            p.lock == true && !lock -> R.string.paper_lock_warning
            p.home && !home -> R.string.paper_home_warning
            else -> null
        }
        fun installed(p: Placement) = if (home) p.home else lock && p.lock == true
    }

    fun warnIfNeeded(activity: ComponentActivity, live: Live, support: Support, placement: Placement, next: () -> Unit) {
        val warning = support.mismatch(placement)
        val prefs = activity.getSharedPreferences("paper_warnings", Context.MODE_PRIVATE)
        val key = "${live.project}/${live.build}/$warning/${placement.homeId}/${placement.lockId}"
        if (warning == null || prefs.getString("accepted", null) == key) return next()
        android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.paper_warning_title)
            .setMessage(activity.getString(warning, CommonProfiles.projectName(activity, live.project)))
            .setPositiveButton(R.string.paper_change_target) { _, _ ->
                if (!WallpaperDeployment.open(activity, live.builtin, next)) next()
            }
            .setNegativeButton(R.string.paper_continue) { _, _ ->
                prefs.edit().putString("accepted", key).apply()
                next()
            }
            .setOnCancelListener { next() }
            .show()
    }

    fun checkAfterPicker(activity: ComponentActivity, live: Live) {
        activity.lifecycleScope.launch {
            val support = withContext(Dispatchers.IO) { runCatching { live.support(activity) }.getOrNull() }
            if (support != null && !activity.isFinishing) {
                warnIfNeeded(activity, live, support, live.placement(activity)) {}
            }
        }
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

    fun select(activity: android.app.Activity, requested: String?, project: String, build: String) {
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
