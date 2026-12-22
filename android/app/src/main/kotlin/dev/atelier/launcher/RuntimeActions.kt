package dev.atelier.launcher

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.util.UUID

/** A repeat request for the same foreground action returns its original receipt. */
internal object RuntimeActions {
    data class Action(val project: String, val request: String, val operation: String, val mode: String,
                      val build: String?, val profile: String?, val baseline: String?, val state: String, val error: String?) {
        fun receipt() = buildMap {
            put("requestId", request.removePrefix("link:"))
            put("operation", operation)
            put("state", state)
            error?.let { put("error", it) }
        }
    }

    private val requestId = Regex("[A-Za-z0-9_-]{1,128}")
    private val manager = UUID.randomUUID().toString()
    private const val COLUMNS = "project,request,operation,mode,build,profile,baseline,state,error"

    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE runtime_actions(project TEXT NOT NULL,request TEXT NOT NULL,operation TEXT NOT NULL," +
            "mode TEXT NOT NULL,build TEXT,profile TEXT,baseline TEXT,state TEXT NOT NULL,error TEXT,owner TEXT," +
            "PRIMARY KEY(project,request))")
        db.execSQL("CREATE INDEX runtime_actions_state ON runtime_actions(state)")
    }

    fun submit(context: Context, project: String, call: ProjectOperation, remoteGrant: String? = null): Map<String, String> {
        val key = call.argument<String>("requestId")
        if (remoteGrant != null && call.method !in LinkPolicy.previews)
            throw HostError("undeclared", "Only previews can run remotely")
        val mode = call.argument<String>("mode") ?: "jit"
        val build = call.argument<String>("build")
        val role = call.argument<String>("target")
        val group = call.argument<String>("previewId")
        val session = call.argument<String>("session")
        val startOptions = if (call.method == "preview.start" && (role != null || group != null)) {
            if (role !in setOf(OutputTargets.HOME, OutputTargets.PAPER)) throw HostError("invalid_argument", "Specify target")
            if (group != null && runCatching { UUID.fromString(group).toString() }.getOrNull() != group)
                throw HostError("invalid_argument", "Invalid previewId")
            org.json.JSONObject().put("target",role).put("previewId",group).toString()
        } else null
        val profile = call.argument<String>("profile")
        if (key == null || !requestId.matches(key) || mode !in setOf("jit", "aot"))
            throw HostError("invalid_argument", "请求 ID 或预览模式无效")
        val request = if (remoteGrant == null) key else "link:$key"
        if (build != null && runCatching { UUID.fromString(build).toString() }.getOrNull() != build)
            throw HostError("invalid_argument", "构建 ID 无效")
        val action = ProfileStore(context).use { store ->
            val db = store.writableDatabase
            db.beginTransactionNonExclusive()
            try {
                val existing = get(db, project, request)
                if (existing != null) {
                    if (existing.operation != call.method || existing.mode != mode || existing.build != build || existing.profile != profile ||
                        call.method == "preview.start" && existing.baseline != startOptions)
                        throw HostError("request_conflict", "此 ID 已用于其他运行操作")
                    if (remoteGrant != null && existing.error != null) {
                        val message = if (existing.error == "preview_launch_blocked") context.getString(R.string.link_launch_blocked)
                            else "Previous preview request failed. Retry with a new requestId."
                        throw HostError(existing.error, message)
                    }
                    return existing.receipt()
                }
                if (remoteGrant == null && DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM runtime_actions WHERE project=? AND state='pending_user_action'", arrayOf(project)) >= 16)
                    throw HostError("busy", "请先处理本项目已有的待确认操作")
                if (call.method == "profiles.select" && profile != null) CommonProfiles.checkOwner(db,profile)
                else if (profile != null && store.forProject(project).none { it.id() == profile })
                    throw HostError("invalid_scope", "配置不属于本项目")
                val baseline = when (call.method) {
                    "runtime.rollback" -> rollbackBaseline(db, project)
                    "profiles.select" -> {
                        if (profile == null) throw HostError("invalid_argument", "需要指定配置")
                        null
                    }
                    "preview.start", "preview.restart", "preview.stop" -> {
                        if (project == ProfileStore.BUILTIN) throw HostError("workspace_missing", "请先复制内置项目")
                        if (call.method == "preview.start") {
                            if ((mode == "aot") != (build != null)) throw HostError("invalid_argument", "AOT 预览需要指定构建，JIT 预览使用工作副本")
                            startOptions
                        } else {
                            val live = PreviewLayers.list(context).filter {
                                it.getString("project") == project && it.getString("slot")!!.startsWith(mode) &&
                                    (session == null || it.getString("session") == session)
                            }
                            if (live.size > 1) throw HostError("invalid_argument", "Specify session")
                            live.singleOrNull()?.getString("draft") ?: if (session == null) previewDraft(db, project, mode)
                                ?: throw HostError("preview_unavailable", "本项目没有此预览")
                            else throw HostError("preview_unavailable", "预览已结束")
                        }
                    }
                    "runtime.activate" -> {
                        if (build == null || project == ProfileStore.BUILTIN) throw HostError("invalid_argument", "请选择本项目的 AOT 构建")
                        null
                    }
                    else -> throw HostError("unsupported", "未知的运行操作")
                }
                val action = Action(project, request, call.method, mode, build, profile, baseline,
                    if (remoteGrant == null) "pending_user_action" else "dispatching", null)
                db.execSQL("INSERT INTO runtime_actions(project,request,operation,mode,build,profile,baseline,state,owner) VALUES(?,?,?,?,?,?,?,?,?)",
                    arrayOf(project, request, call.method, mode, build, profile, baseline, action.state, manager))
                db.setTransactionSuccessful()
                action
            } finally { db.endTransaction() }
        }
        if (remoteGrant != null) {
            val dispatcher = RuntimeDispatch(context)
            try {
                dispatcher.remotePreview(action, remoteGrant)
                return action.copy(state = "submitted").receipt()
            } catch (error: Exception) {
                dispatcher.fail(action, "dispatching", error)
                throw error
            }
        }
        return action.receipt()
    }

    private fun previewDraft(db: SQLiteDatabase, project: String, mode: String): String? =
        db.rawQuery("SELECT draft FROM previews JOIN profiles ON draft=id WHERE project=? AND slot IN (?,?) ORDER BY previews.rowid DESC LIMIT 1",
            arrayOf(project, mode, mode + "2")).use { if (it.moveToFirst()) it.getString(0) else null }

    fun rollbackBaseline(db: SQLiteDatabase, project: String): String {
        val active = DesktopDeployment.get(db, "active")
        val previous = DesktopDeployment.get(db, "previous")
        if (active?.project() != project || previous == null) throw HostError("unavailable", "本项目当前没有可回退的桌面")
        return listOf(active, previous).joinToString("/") { "${it.profile()}/${it.project()}/${it.build()}" }
    }

    private fun Cursor.action() = Action(getString(0), getString(1), getString(2), getString(3), getString(4),
        getString(5), getString(6), getString(7), getString(8))

    fun get(db: SQLiteDatabase, project: String, request: String): Action? =
        db.rawQuery("SELECT $COLUMNS FROM runtime_actions WHERE project=? AND request=?", arrayOf(project, request)).use {
            if (it.moveToFirst()) it.action() else null
        }

    fun pending(db: SQLiteDatabase): List<Action> =
        db.rawQuery("SELECT $COLUMNS FROM runtime_actions WHERE state='pending_user_action' ORDER BY rowid", null).use {
            buildList { while (it.moveToNext()) add(it.action()) }
        }

    fun recoverManager(db: SQLiteDatabase) {
        db.execSQL("UPDATE runtime_actions SET state='interrupted',error='process_ended' WHERE state='dispatching' AND owner<>?", arrayOf(manager))
    }

    fun transition(db: SQLiteDatabase, action: Action, from: String, to: String, error: String?): Boolean {
        val row = ContentValues().apply { put("state", to); put("error", error); put("owner", manager) }
        return db.update("runtime_actions", row, "project=? AND request=? AND state=?", arrayOf(action.project, action.request, from)) == 1
    }
}
