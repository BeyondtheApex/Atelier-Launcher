package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONObject
import java.io.IOException

/** Management and paired project sessions. Callers cannot supply a URL or credentials. */
internal object GitAgentTools {
    val read = setOf("git.status", "git.diff", "git.conflict")
    val names = read + listOf("git.stage", "git.unstage", "git.commit", "git.fetch", "git.pull", "git.resolve", "git.push")

    fun allowed(name: String, grant: String) = name in names && (grant == "edit" || grant == "read" && name in read)

    fun describeLink(name: String): Map<String, Any> {
        require(name in LinkPolicy.git)
        if (name != "git.init") return describe(name)
        return mapOf("description" to "Enable local version control on main for a shared project without a repository. No commit or remote is created.",
            "parameters" to mapOf("type" to "object", "properties" to emptyMap<String, Any>(), "additionalProperties" to false))
    }

    fun invokeLink(app: Context, project: String, name: String, args: JSONObject): Map<String, Any> {
        if (name !in LinkPolicy.git) throw HostError("undeclared", "Unavailable through Launcher Link")
        if (name != "git.init") return invoke(app, project, name, args)
        OperationSchema.arguments(describeLink(name), HostOperations.value(args))
        val git = ProjectGit(app, project)
        if (!git.exists) git.initialize("main")
        return invoke(app, project, "git.status", JSONObject())
    }

    fun describe(name: String): Map<String, Any> {
        val props = linkedMapOf<String, Any>()
        val required = mutableListOf<String>()
        fun field(key: String, type: String = "string", optional: Boolean = false) {
            props[key] = mapOf("type" to type)
            if (!optional) required += key
        }
        require(name in names)
        if (name !in read) field("snapshot")
        if (name == "git.conflict" || name == "git.diff") field("offset", "integer", optional = true)
        if (name in setOf("git.fetch", "git.pull", "git.push", "git.resolve", "git.conflict")) field("target")
        val description = when (name) {
            "git.status" -> "List staged and working changes, branch, current remote, conflicts and snapshot/target tokens. Refresh before each mutation."
            "git.diff" -> {
                field("path"); field("staged", "boolean")
                "Read a file diff by relative path. staged=true compares the index with HEAD. Continue with offset=nextOffset when present."
            }
            "git.conflict" -> {
                field("path"); field("side")
                "Read one conflicting file at base, ours or theirs. Returns text:, binary or deleted. Continue with offset=nextOffset when present."
            }
            "git.stage", "git.unstage" -> {
                props["paths"] = mapOf("type" to "array", "items" to mapOf("type" to "string"))
                required += "paths"
                "Stage or unstage the specified nonempty list of exact file paths. Use snapshot from git.status."
            }
            "git.commit" -> { field("message"); "Commit only the staged versions with a short message." }
            "git.fetch" -> "Check the configured remote without replacing project files."
            "git.pull" -> "Fetch and integrate into a clean project. On conflicts use git.conflict and git.resolve."
            "git.resolve" -> {
                props["resolutions"] = mapOf("type" to "array", "items" to mapOf("type" to "object",
                    "properties" to listOf("path", "mode", "text").associateWith { mapOf("type" to "string") },
                    "required" to listOf("path", "mode"), "additionalProperties" to false))
                required += "resolutions"
                "Resolve every listed conflict in one merge. mode ours/theirs selects a whole file or deletion. mode text requires full merged text."
            }
            "git.push" -> "Push the checked local branch to its configured remote only when requested by the user. No force push."
            else -> error(name)
        }
        return mapOf("description" to description, "parameters" to mapOf("type" to "object", "properties" to props,
            "required" to required, "additionalProperties" to false), "modelOutput" to mapOf("snapshot" to "metadata",
            "target" to "metadata", "branch" to "metadata", "remote" to "metadata", "head" to "metadata", "tip" to "metadata",
            "ahead" to "metadata", "behind" to "metadata", "working" to "metadata", "staged" to "metadata",
            "conflicts" to "metadata", "content" to "source", "nextOffset" to "source", "state" to "metadata"))
    }

    fun chunk(text: String, offset: Long): Map<String, Any> {
        if (offset !in 0L..text.length.toLong() || offset < text.length && text[offset.toInt()].isLowSurrogate())
            throw HostError("invalid_argument", "无效的读取位置")
        val start = offset.toInt()
        var end = minOf(start + 30000, text.length)
        if (end < text.length && text[end].isLowSurrogate()) end--
        return buildMap {
            put("content", text.substring(start, end))
            if (end < text.length) put("nextOffset", end)
        }
    }

    fun invoke(app: Context, project: String, name: String, args: JSONObject): Map<String, Any> {
        OperationSchema.arguments(describe(name), HostOperations.value(args))
        val git = ProjectGit(app, project)
        if (!git.exists) throw HostError("repository_missing", "请先启用版本管理")
        fun target(i: GitInfo) = WorkspaceFiles.revision(listOf(i.remote, i.url, i.branch, i.head, i.tip, i.keyId, i.accountId)
            .joinToString("\u0000").toByteArray())
        fun status(page: GitPage): Map<String, Any> = with(page) {
            mapOf("snapshot" to snapshot, "target" to target(info), "branch" to info.branch, "remote" to info.remote,
                "head" to info.head, "tip" to info.tip, "ahead" to info.ahead, "behind" to info.behind,
                "working" to changes.map { it.file.drop(1) }, "staged" to staged.map { it.file.drop(1) },
                "conflicts" to conflicts, "state" to if (conflicts.isEmpty()) "ok" else "conflicts")
        }
        fun invalid(): Nothing = throw HostError("invalid_argument", "请检查 Git 参数")
        try {
            val page = git.page(0)
            val info = page.info
            if (args.has("snapshot") && page.snapshot != args.getString("snapshot") ||
                args.has("target") && target(info) != args.getString("target")) throw IOException("stale")
            if (name in setOf("git.fetch", "git.pull", "git.push") && info.url.isBlank())
                throw HostError("remote_missing", "请先在手机的版本管理中配置远端")
            val auth = GitAuth(info.keyId, info.accountId, "", "")
            when (name) {
                "git.status" -> return status(page)
                "git.diff" -> {
                    val entries = if (args.getBoolean("staged")) page.staged else page.changes
                    val patch = entries.find { it.file.drop(1) == args.getString("path") }?.patch ?: invalid()
                    return chunk(patch, args.optLong("offset", 0L))
                }
                "git.stage", "git.unstage" -> {
                    val remove = name == "git.unstage"
                    val paths = args.getJSONArray("paths").let { list -> List(list.length()) { list.getString(it) } }
                    val allowed = (if (remove) page.staged else page.changes).map { it.file.drop(1) }.toSet()
                    if (paths.isEmpty() || !allowed.containsAll(paths)) invalid()
                    git.stageFiles(page.snapshot, paths, remove)
                }
                "git.commit" -> {
                    val message = args.getString("message").trim()
                    if (page.staged.isEmpty() || message.isEmpty()) invalid()
                    val prefs = app.getSharedPreferences("git-author", 0)
                    git.commit(page.snapshot, prefs.getString("name", "Launcher")!!, prefs.getString("email", "launcher@localhost")!!, message)
                }
                "git.push", "git.fetch" -> git.network(name == "git.push", info, auth)
                "git.conflict" -> {
                    val path = args.getString("path")
                    val side = args.getString("side")
                    if (path !in page.conflicts || side !in setOf("ours", "theirs", "base")) invalid()
                    return chunk(git.side(info, path, side), args.optLong("offset", 0L))
                }
                "git.pull", "git.resolve" -> {
                    if (page.dirty) throw HostError("dirty_worktree", "请先提交或贮藏改动")
                    if (name == "git.resolve" && page.conflicts.isEmpty()) invalid()
                    val current = if (name == "git.pull") {
                        git.network(false, info, auth)
                        git.page(0).also {
                            if (it.snapshot != page.snapshot || it.info.url != info.url || it.info.remote != info.remote)
                                throw IOException("stale")
                        }
                    } else page
                    if (current.info.behind == 0 || name == "git.pull" && current.conflicts.isNotEmpty()) return status(current)
                    val choices = mutableMapOf<String, GitChoice>()
                    if (name == "git.resolve") {
                        val rows = args.getJSONArray("resolutions")
                        for (i in 0 until rows.length()) {
                            val row = rows.getJSONObject(i)
                            val path = row.getString("path")
                            val mode = row.getString("mode")
                            if (mode !in setOf("ours", "theirs", "text") || mode == "text" && !row.has("text") || path in choices) invalid()
                            choices[path] = GitChoice(mode, row.optString("text"))
                        }
                        if (choices.keys != current.conflicts.toSet()) invalid()
                    }
                    git.publishForAgent(git.receive(current, choices))
                }
                else -> invalid()
            }
            return status(git.page(0))
        } catch (e: IOException) {
            throw HostError(when {
                e.message == "stale" -> "revision_conflict"
                e.message?.startsWith("pin ") == true -> "ssh_trust_required"
                e.message == "auth" -> "authentication_required"
                else -> "git_failed"
            }, "检查版本管理页中的最新状态")
        }
    }
}
