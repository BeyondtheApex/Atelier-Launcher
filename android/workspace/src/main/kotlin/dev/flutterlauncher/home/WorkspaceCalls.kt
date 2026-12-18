package dev.flutterlauncher.home

import java.io.IOException
import org.json.JSONException

object WorkspaceCalls {
    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun invoke(workspace: ProjectWorkspace, call: ProjectOperation): Map<String, Any?> {
        val path = call.argument<String>("path")
        val cursor = call.argument<String>("after").orEmpty()
        val checkpoint = call.argument<String>("checkpoint")
        return when (call.method) {
            "files.read" -> workspace.files.read(path ?: throw HostError("invalid_argument", "缺少文件路径"))
            "files.list" -> workspace.files.list(path.orEmpty(), cursor, limit(call), call.argument<Boolean>("includeRevision") == true)
            "files.search" -> workspace.files.search(path.orEmpty(), call.argument<String>("query").orEmpty(), cursor, limit(call))
            "files.applyPatch" -> workspace.history.apply(checkpoint,
                call.argument<List<*>>("edits") ?: throw HostError("invalid_argument", "缺少修改内容"), call.argument("_agentReceipt"))
            "changes.agentUndo" -> workspace.history.undoAgent(requireNotNull(call.argument("receipts")), call.argument("token"))
            "files.diff" -> if (call.argument<Boolean>("hunks") == true)
                workspace.history.hunks(checkpoint, path, integer(call, "offset", 0), integer(call, "chars", 8192))
                else workspace.history.diff(checkpoint, path)
            "changes.checkpoint" -> workspace.history.checkpoint(call.argument("label"))
            "changes.list" -> workspace.history.list(cursor, limit(call))
            "changes.restore" -> workspace.history.restore(checkpoint)
            else -> throw HostError("unsupported", "没有此工作副本操作")
        }
    }

    private fun integer(call: ProjectOperation, key: String, fallback: Int): Int {
        val value = call.argument<Number>(key)?.toLong() ?: return fallback
        if (value !in 0..Int.MAX_VALUE.toLong()) throw HostError("invalid_argument", "分页数值超出范围")
        return value.toInt()
    }

    private fun limit(call: ProjectOperation): Int {
        val limit = integer(call, "limit", 40)
        if (limit !in 1..200) throw HostError("invalid_argument", "每页需要 1 至 200 项")
        return limit
    }
}
