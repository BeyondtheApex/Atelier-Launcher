package dev.flutterlauncher.home

import io.flutter.plugin.common.MethodCall
import java.util.UUID

/** Project selections, archives and creation receipts for one simulated data source. */
internal class SampleProjects(private val current: String) {
    private val names = linkedMapOf<String, String>()
    private val requests = mutableMapOf<String, Pair<ProjectCreations.Request, String>>()
    private val profiles = linkedMapOf<String, String>()
    private val points = linkedMapOf<String, Map<String, Any>>()
    private val restores = mutableMapOf<Pair<String, String>, String>()
    private data class Change(val method: String, val source: String?, val name: String?, val result: Any?)
    private val changes = mutableMapOf<String, Change>()
    init { reset() }

    fun reset() {
        profiles.clear()
        profiles[current] = "Preview profile"
        points.clear()
        changes.clear()
        restores.clear()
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

    private fun backup(call: MethodCall): Any {
        return when (call.method) {
            "backups.list" -> points.values.toList().asReversed()
            "backups.create" -> {
                val mode = call.argument<String>("mode")
                require(mode == "personal" || mode == "template")
                if (points.size >= 128) throw HostError("storage_full", "模拟还原点已达上限")
                val id = UUID.randomUUID().toString()
                val point = mapOf("id" to id, "name" to names.getValue(current), "createdMs" to System.currentTimeMillis(),
                    "format" to BackupManifest.CURRENT, "mode" to requireNotNull(mode), "profiles" to profiles.size,
                    "widgets" to 0, "values" to 0, "photos" to 0, "assets" to 0, "databases" to 0,
                    "locked" to emptyMap<String, String>(), "missingPhotos" to emptyList<String>())
                points[id] = point
                point
            }
            "backups.restore" -> {
                val id = requireNotNull(call.argument<String>("id"))
                val point = points[id] ?: throw HostError("unavailable", "模拟还原点不存在")
                val nonce = call.argument<String>("requestId")
                require(nonce == null || nonce.length in 1..128)
                val title = point.getValue("name") as String
                val target = if (nonce == null) add(title) else restores.getOrPut(id to nonce) { add(title) }
                mapOf("project" to target, "name" to title, "format" to BackupManifest.CURRENT, "profiles" to point.getValue("profiles"),
                    "rebindWidgets" to 0, "locked" to emptyMap<String, String>())
            }
            else -> throw HostError("unsupported", call.method)
        }
    }

    fun handle(call: MethodCall): Any? = when (call.method) {
        "profiles.list", "profiles.create", "profiles.clone", "profiles.remove", "profiles.select" -> profile(call)
        "backups.create", "backups.list", "backups.restore" -> backup(call)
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
