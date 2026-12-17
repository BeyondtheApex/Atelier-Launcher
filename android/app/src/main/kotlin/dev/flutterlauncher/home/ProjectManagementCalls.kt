package dev.flutterlauncher.home

import android.app.Activity
import android.content.Intent
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel.Result
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executor

/** A foreground user selects foreign projects and archives. The engine supplies no path. */
internal class ProjectManagementCalls(
    private val activity: Activity,
    private val project: String,
    private val workspaceWorker: Executor,
    private val background: Background
) {
    fun interface Background { fun run(executor: Executor, result: Result, operation: Callable<*>) }

    private companion object {
        const val PROJECT_ARCHIVE = 7445
        const val PROJECT_REVIEW = 7446
        const val PROJECT_CHANGE = 7447
    }

    private var archiveResult: Result? = null
    private var creationResult: Result? = null
    private var archiveOperation = ""
    private var importId = ""
    private var closed = false

    private fun foreground(message: String) {
        if (!activity.hasWindowFocus()) throw HostError("foreground_required", message)
    }

    fun handle(call: MethodCall, result: Result): Boolean {
        when (call.method) {
            "projects.create", "projects.clone" -> {
                if (creationResult != null) throw HostError("busy", "已有项目创建窗口")
                val request = ProjectCreations.Request(project, call.argument("requestId"), call.argument("name"), call.method == "projects.clone")
                creationResult = result
                workspaceWorker.execute { checkCreation(request, result) }
            }
            "projects.remove" -> {
                if (creationResult != null) throw HostError("busy", "已有项目管理窗口")
                foreground("请在前台选择要删除的项目")
                activity.startActivityForResult(Intent(activity, ProjectRemovalActivity::class.java), PROJECT_CHANGE)
                creationResult = result
            }
            "projects.list", "projects.describe" -> queryProjects(call, result)
            "projects.inspectArchive", "projects.import", "projects.replace", "packages.import" -> {
                if (call.method == "projects.replace" && project == ProfileStore.BUILTIN)
                    throw HostError("workspace_missing", "请先复制内置桌面源码")
                if (archiveResult != null) throw HostError("busy", "已有项目归档窗口")
                foreground("请在前台选择项目文件")
                activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/zip"), PROJECT_ARCHIVE)
                archiveResult = result
                archiveOperation = call.method
            }
            else -> return false
        }
        return true
    }

    private fun checkCreation(request: ProjectCreations.Request, result: Result) {
        val existing = try {
            ProjectCreations.completed(activity, request)
        } catch (failure: RuntimeException) {
            activity.runOnUiThread {
                if (!closed) {
                    creationResult = null
                    ShellGateway.fail(result, failure)
                }
            }
            return
        }
        activity.runOnUiThread {
            if (closed) return@runOnUiThread
            if (existing != null) {
                creationResult = null
                result.success(mapOf("id" to existing))
                return@runOnUiThread
            }
            try {
                foreground("请在前台创建项目")
                val intent = Intent(activity, ProjectCreationActivity::class.java)
                    .putExtra("caller", project).putExtra("name", request.name())
                    .putExtra("request", request.request()).putExtra("clone", request.cloneSource())
                activity.startActivityForResult(intent, PROJECT_CHANGE)
            } catch (failure: RuntimeException) {
                creationResult = null
                ShellGateway.fail(result, failure)
            }
        }
    }

    private fun queryProjects(call: MethodCall, result: Result) {
        val list = call.method == "projects.list"
        if (call.argument<Boolean>("choose") != true) {
            background.run(workspaceWorker, result) {
                if (list) listOf(ProjectMetadata.summary(activity, project)) else ProjectMetadata.describe(activity, project)
            }
            return
        }
        foreground("请在前台选择项目")
        workspaceWorker.execute {
            try {
                val rows = listOf(ProjectMetadata.summary(activity, ProfileStore.BUILTIN)) +
                    ShellProjects(activity).list().map(ProjectMetadata::summary)
                activity.runOnUiThread {
                    if (closed) return@runOnUiThread
                    if (!activity.hasWindowFocus()) {
                        result.error("foreground_required", "请在前台选择项目", null)
                        return@runOnUiThread
                    }
                    val labels = rows.map { "${it["name"]} · ${(it["id"] as String).take(8)}" }
                    HostDialogs.choose(activity, if (list) R.string.share_names else R.string.share_builds,
                        labels, list, R.string.share_selected,
                        { result.error("cancelled", activity.getString(R.string.ui_cancel), null) }) { selection ->
                        if (list) result.success(selection.map(rows::get))
                        else background.run(workspaceWorker, result) { ProjectMetadata.describe(activity, rows[selection.first()]["id"] as String) }
                    }
                }
            } catch (failure: Exception) {
                activity.runOnUiThread { if (!closed) ShellGateway.fail(result, failure) }
            }
        }
    }

    fun activityResult(request: Int, code: Int, data: Intent?): Boolean {
        if (request == PROJECT_CHANGE) {
            val result = creationResult ?: return false
            creationResult = null
            when {
                code == Activity.RESULT_OK && data != null -> result.success(mapOf("id" to data.getStringExtra("id")))
                code == Activity.RESULT_FIRST_USER && data != null -> result.error(data.getStringExtra("error") ?: "host_failure", "项目管理操作失败", null)
                else -> result.error("cancelled", "已取消项目操作", null)
            }
            return true
        }
        if (request != PROJECT_ARCHIVE && request != PROJECT_REVIEW) return false
        val result = archiveResult ?: return false
        archiveResult = null
        val uri = data?.data
        when {
            request == PROJECT_REVIEW && code == ProjectAccessActivity.REVIEW_FAILED ->
                result.error(data?.getStringExtra("error") ?: "invalid_archive", "项目归档未通过管理页检查", null)
            code != Activity.RESULT_OK -> result.error("cancelled", "已取消项目归档操作", null)
            request == PROJECT_REVIEW -> result.success(mapOf("id" to if (archiveOperation == "projects.replace") project else importId))
            uri == null -> result.error("unavailable", "没有收到项目文件", null)
            archiveOperation == "packages.import" -> background.run(workspaceWorker, result) {
                HostOperations.value(LocalPackages(activity).importZip(uri).info())
            }
            archiveOperation == "projects.inspectArchive" -> background.run(workspaceWorker, result) { ProjectMetadata.inspectArchive(activity, uri) }
            else -> try {
                importId = UUID.randomUUID().toString()
                val review = Intent(activity, ProjectAccessActivity::class.java).setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra("review", importId)
                if (archiveOperation == "projects.replace") review.putExtra("replace", project)
                activity.startActivityForResult(review, PROJECT_REVIEW)
                archiveResult = result
            } catch (failure: RuntimeException) {
                ShellGateway.fail(result, failure)
            }
        }
        return true
    }

    fun cancelWindows() {
        activity.finishActivity(PROJECT_ARCHIVE)
        activity.finishActivity(PROJECT_REVIEW)
        activity.finishActivity(PROJECT_CHANGE)
    }

    fun close() {
        closed = true
        SystemEffects.windowClosed(creationResult)
        SystemEffects.windowClosed(archiveResult)
        creationResult = null
        archiveResult = null
    }
}
