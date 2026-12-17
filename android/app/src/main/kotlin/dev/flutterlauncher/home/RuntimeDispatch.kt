package dev.flutterlauncher.home

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase

/** Frozen identity displayed during review, including the exact rollback deployment. */
internal data class RuntimeTarget(val project: String, val build: String?, val version: DesktopDeployment.Version?)

internal class RuntimeDispatch(private val context: Context) {
    private fun conflict(message: Int): Nothing = throw HostError("revision_conflict", context.getString(message))

    private fun preview(store: ProfileStore, row: RuntimeActions.Action): ActivityManager.AppTask? {
        val task = PreviewTask.find(context, row.mode == "jit", row.project, row.baseline.takeUnless { row.operation == "preview.start" })
        if (row.operation == "preview.start") {
            val options = row.baseline?.let { org.json.JSONObject(it) }
            if (options?.has("previewId") == true) {
                val group = options.getString("previewId")
                val layers = PreviewLayers.list(context).filter { it.getString(PreviewLayers.GROUP) == group }
                if (layers.any { it.getString("project") != row.project &&
                        (!row.request.startsWith("link:") || StudioSettings.remoteGrant(store.readableDatabase, it.getString("project")!!) == null) })
                    throw HostError("invalid_scope", "跨项目组合请在预览工具中添加，或为两个项目开启电脑访问")
                if (layers.isEmpty() || layers.any { it.getString(PreviewLayers.ROLE) == options.getString("target") })
                    throw HostError("preview_unavailable", "组合已结束或目标已被占用")
                return null
            }
            if (task != null) throw HostError("busy", context.getString(R.string.ui_preview_in_use_close_the_existing_preview))
        } else if (task == null || row.baseline != task.taskInfo?.baseIntent?.getStringExtra("draft")
            || !PreviewProfiles.owns(store, row.baseline, row.project, PreviewTask.slot(task))) {
            conflict(R.string.ui_original_preview_ended_or_changed)
        }
        return task
    }

    fun inspect(row: RuntimeActions.Action): RuntimeTarget = ProfileStore(context).use { store ->
        val db = store.readableDatabase
        if (RuntimeActions.get(db, row.project, row.request) != row)
            conflict(R.string.ui_request_already_handled)
        if (row.operation.startsWith("preview.")) {
            val task = preview(store, row)
            val build = if (task != null && row.mode == "aot" && row.operation != "preview.stop")
                task.taskInfo?.baseIntent?.getStringExtra(AotPreviewActivity.BUILD) ?: throw HostError("preview_unavailable", context.getString(R.string.ui_could_not_identify_the_preview_build))
            else row.build
            RuntimeTarget(row.project, build, null)
        } else {
            val version = deployment(db, row)
            RuntimeTarget(version.project(), version.build(), version)
        }
    }

    private fun deployment(db: SQLiteDatabase, row: RuntimeActions.Action): DesktopDeployment.Version {
        if (row.operation == "runtime.rollback") {
            if (row.baseline != RuntimeActions.rollbackBaseline(db, row.project)) conflict(R.string.ui_the_desktop_to_restore_has_changed)
            return DesktopDeployment.get(db, "previous") ?: conflict(R.string.ui_the_desktop_to_restore_has_changed)
        }
        val profile = row.profile ?: "project-" + row.project
        var build = row.build
        if (row.profile != null) {
            val version = DesktopDeployment.forProfile(db, profile)
            if (version.project() != row.project) throw HostError("invalid_scope", context.getString(R.string.ui_profile_belongs_to_a_different_project))
            if (row.operation == "profiles.select") {
                build = version.build()
                if (build.isEmpty() && row.project != ProfileStore.BUILTIN)
                    build = ProjectCompiler(context).latest(ShellProjects(context).get(row.project))?.id()
                        ?: throw HostError("build_missing", context.getString(R.string.ui_compile_this_project_first))
            }
        }
        return DesktopDeployment.Version(profile, row.project, build ?: throw HostError("build_missing", context.getString(R.string.ui_compile_this_project_first)))
    }

    fun dismiss(row: RuntimeActions.Action) = transition(row, "pending_user_action", "dismissed", null)

    fun fail(row: RuntimeActions.Action, prior: String, error: Exception) =
        transition(row, prior, "failed", (error as? HostError)?.code ?: "unavailable")

    private fun transition(row: RuntimeActions.Action, from: String, to: String, error: String?) =
        ProfileStore(context).use { RuntimeActions.transition(it.writableDatabase, row, from, to, error) }

    fun remotePreview(row: RuntimeActions.Action, grant: String) {
        require(row.operation in LinkPolicy.previews && row.state == "dispatching")
        val target = inspect(row)
        ProfileStore(context).use { store ->
            if (StudioSettings.remoteGrant(store.readableDatabase, row.project) != grant)
                throw HostError("project_not_shared", context.getString(R.string.link_denied))
            dispatchPreview(store, context, row, target.build, grant)
        }
        transition(row, "dispatching", "submitted", null)
    }

    private fun dispatchPreview(store: ProfileStore, activity: Context, row: RuntimeActions.Action, build: String?, grant: String?) {
        val db = store.readableDatabase
        val task = preview(store, row)
        if (row.operation == "preview.stop") {
            PreviewTask.stop(context, row.mode == "jit", task)
            PreviewProfiles.discard(store, row.baseline)
        } else {
            val original = task?.let { DatabaseUtils.stringForQuery(db, "SELECT source FROM previews WHERE draft=?", arrayOf(row.baseline)) }
            val source = original?.takeIf { id -> store.forProject(row.project).any { it.id() == id } } ?: row.profile
            val options = row.baseline?.takeIf { row.operation == "preview.start" }?.let { org.json.JSONObject(it) }
            val base = task?.taskInfo?.baseIntent
            val target = options?.getString("target") ?: base?.getStringExtra(PreviewLayers.ROLE)
            val group = options?.optString("previewId")?.takeIf { it.isNotEmpty() } ?: base?.getStringExtra(PreviewLayers.GROUP)
            PreviewTask.replace(activity, row.project, build, source, task, remoteGrant = grant, output = target, previewId = group)
        }
    }

    fun submit(activity: Activity, row: RuntimeActions.Action, target: RuntimeTarget, reviewedDigest: String? = null): Int = ProfileStore(context).use { store ->
        val db = store.writableDatabase
        if (!RuntimeActions.transition(db, row, "pending_user_action", "dispatching", null)) return R.string.ui_request_already_handled
        try {
            if (target.version == null) {
                dispatchPreview(store, activity, row, target.build, null)
            } else {
                if (row.operation != "runtime.rollback" && row.profile == null)
                    DesktopDeployment.projectProfile(db, ShellProjects(context).get(row.project))
                if (deployment(db, row) != target.version) conflict(R.string.ui_profile_changed)
                if (!DesktopDeployment.activateReviewed(activity, target.version, row, reviewedDigest))
                    throw HostError("unavailable", context.getString(R.string.ui_cannot_activate_this_build))
            }
            RuntimeActions.transition(db, row, "dispatching", "submitted", null)
            R.string.ui_action_submitted
        } catch (error: Exception) {
            fail(row, "dispatching", error)
            throw error
        }
    }
}
