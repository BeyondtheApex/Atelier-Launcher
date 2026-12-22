package dev.atelier.launcher

import io.flutter.plugin.common.MethodCall
import java.util.UUID

/** Project selections, archives and creation receipts for one simulated data source. */
internal class SampleProjects(private val current: String) {
    private val names = linkedMapOf<String, String>()
    private val requests = mutableMapOf<String, Pair<ProjectCreations.Request, String>>()
    private val profiles = linkedMapOf<String, String>()
    private data class Change(val method: String, val source: String?, val name: String?, val result: Any?)
    private val changes = mutableMapOf<String, Change>()
    init { reset() }

    fun reset() {
        profiles.clear()
        profiles[current] = "Preview profile"
        changes.clear()
        requests.clear()
        names.clear()
        names[current] = "Preview desktop"
    }

    private fun summary(id: String) = mapOf("id" to id, "name" to names.getValue(id), "entry" to "lib/main.dart", "builtin" to false)
    private fun add(name: String): String {
        if (names.size >= 128) throw HostError("storage_full", "模拟项目已达上限")
        return UUID.randomUUID().toString().also { names[it] = name }
    }

    private fun profile(call: MethodCall): Any? {
        if (call.method == "profiles.list") return profiles.map { (id, name) -> mapOf("id" to id, "name" to name) }
        val request = requireNotNull(call.argument<String>("requestId"))
        require(request.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val source = call.argument<String>("profile")
        val name = call.argument<String>("name")?.trim()
        changes[request]?.let {
            if (it.method != call.method || it.source != source || it.name != name)
                throw HostError("request_conflict", "请求 ID 已用于其他配置操作")
            return it.result
        }
        if (changes.size >= 256) throw HostError("busy", "模拟请求已达上限")
        if (source != null && source !in profiles) throw HostError("invalid_scope", "模拟配置不存在")
        val result = when (call.method) {
            "profiles.create", "profiles.clone" -> {
                require(name != null && name.length in 1..128)
                val id = UUID.randomUUID().toString()
                profiles[id] = name
                mapOf("id" to id)
            }
            "profiles.remove" -> {
                if (source == current) throw HostError("in_use", "当前配置正在使用")
                profiles.remove(source)
                null
            }
            "profiles.select" -> mapOf("requestId" to request, "operation" to call.method, "state" to "pending_user_action")
            else -> throw HostError("unsupported", call.method)
        }
        changes[request] = Change(call.method, source, name, result)
        return result
    }

    fun handle(call: MethodCall): Any? = when (call.method) {
        "profiles.list", "profiles.create", "profiles.clone", "profiles.remove", "profiles.select" -> profile(call)
        "projects.list" -> if (call.argument<Boolean>("choose") == true) names.keys.map(::summary) else listOf(summary(current))
        "projects.describe" -> summary(current) + mapOf("capabilities" to emptyMap<String, List<String>>(), "builds" to emptyList<String>())
        "packages.import" -> mapOf("name" to "sample_package", "version" to "1.0.0",
            "digest" to WorkspaceFiles.revision("sample_package-1.0.0".toByteArray()))
        "projects.inspectArchive" -> mapOf("name" to "Sample archive", "entry" to "lib/main.dart",
            "dependencies" to listOf("flutter"), "capabilities" to emptyMap<String, List<String>>())
        "projects.import" -> mapOf("id" to add("Sample archive"))
        "projects.replace" -> { names[current] = "Sample archive"; mapOf("id" to current) }
        "projects.remove" -> {
            val chosen = names.keys.lastOrNull { it != current } ?: throw HostError("cancelled", "没有其他模拟项目可删除")
            names.remove(chosen)
            mapOf("id" to chosen)
        }
        "projects.create", "projects.clone" -> {
            val request = ProjectCreations.Request(current, call.argument("requestId"), call.argument("name"), call.method == "projects.clone")
            val saved = requests[request.request()]
            if (saved != null && saved.first != request) throw HostError("request_conflict", "请求 ID 已绑定其他操作")
            if (saved == null && requests.size >= 256) throw HostError("busy", "模拟请求已达上限")
            val id = saved?.second ?: add(request.name()).also { requests[request.request()] = request to it }
            mapOf("id" to id)
        }
        else -> throw HostError("unsupported", call.method)
    }
}
