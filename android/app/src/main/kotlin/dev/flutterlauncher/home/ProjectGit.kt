package dev.flutterlauncher.home

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

internal data class GitInfo(val branch: String, val url: String, val head: String, val tip: String, val ahead: Int, val behind: Int,
    val remote: String, val remotes: List<String>, val keyId: String, val accountId: String)
internal data class GitChange(val file: String, val patch: String)
internal data class GitPage(val info: GitInfo, val snapshot: String, val changes: List<GitChange>, val history: List<List<String>>,
    val staged: List<GitChange>, val shelves: List<List<String>>, val conflicts: List<String>) {
    val dirty get() = changes.isNotEmpty() || staged.isNotEmpty()
}
internal data class GitChoice(val mode: String, val text: String = "")
internal data class GitReview(val id: String, val revision: String? = null, val source: String? = null)

internal class ProjectGit(private val app: Context, project: String) {
    companion object {
        fun validRemote(name: String) = name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}"))
    }

    private val id = UUID.fromString(project).toString()
    private val projects = ShellProjects(app)
    private val state = app.noBackupFilesDir.toPath().resolve("changes/$id")
    private val repo = state.resolve("repository")
    private val pending = state.resolve("git-pending")
    private val checkpoints = state.resolve("git-checkpoints")
    val exists get() = Files.isRegularFile(repo.resolve(".git/HEAD"))

    // Gallery metadata must not freeze or unpack the whole working copy.
    fun summary(): String = info().let { info ->
        buildString {
            append(info.branch.ifBlank { info.head.take(8) })
            if (info.ahead > 0) append("  ↑${info.ahead}")
            if (info.behind > 0) append("  ↓${info.behind}")
        }
    }

    private fun info(): GitInfo {
        val data = GitNative.call("info", repo).split('\u0000')
        val binding = state.resolve("auth-" + data[6])
        val saved = if (Files.exists(binding)) Files.readAllLines(binding) else emptyList()
        val valid = saved.size == 3 && saved.first() == data[1]
        return GitInfo(data[0], data[1], data[2], data[3], data[4].toInt(), data[5].toInt(), data[6], data.drop(7),
            if (valid) saved[1] else "", if (valid) saved[2] else "")
    }

    private fun bind(name: String, url: String, auth: GitAuth) {
        val file = state.resolve("auth-$name")
        if (url.isBlank()) { Files.deleteIfExists(file); return }
        val endpoint = GitEndpoint.parse(url)
        val tmp = state.resolve("auth-next.tmp")
        Files.write(tmp, listOf(url, if (endpoint.ssh) auth.keyId else "", if (endpoint.githubPath != null) auth.accountId else ""))
        Files.move(tmp, file, ATOMIC_MOVE)
    }

    private fun changes(raw: String) = raw.split('\u0000').dropLast(1).chunked(2).map { GitChange(it[0], it[1]) }

    private fun <T> scratch(task: (Path) -> T): T {
        val folder = Files.createTempDirectory(app.cacheDir.toPath(), "git-")
        return try { task(folder) } finally { ShellProjects.removeTree(folder) }
    }

    // Rebuild a disposable worktree from the same runner snapshot that the agent edits.
    private fun <T> draft(transfer: DraftTransfer, task: (Path) -> T) = scratch { root ->
        if (Files.exists(pending)) finish(transfer)
        ParcelFileDescriptor.AutoCloseInputStream(transfer.freeze()).use { ProjectArchive.extract(it, root) }
        if (Files.exists(root.resolve(".git"))) throw IOException("tree")
        task(root)
    }

    fun initialize(branch: String) = DraftTransfer.locked(app, id) {
        require(projects.installed(id) && !exists)
        GitNative.call("init", repo, branch.ifBlank { "main" })
    }

    fun page(limit: Int) = DraftTransfer.locked(app, id) { transfer ->
        draft(transfer) { root ->
            val scan = GitNative.call("scan", repo, root.toString())
            val info = info()
            val history = if (limit > 0) GitNative.call("history", repo, limit.toString()).split('\u0000').dropLast(1).chunked(6) else emptyList()
            val shelves = if (limit > 0) GitNative.call("shelves", repo).split('\u0000').dropLast(1).chunked(2) else emptyList()
            val count = scan.substringAfter('\u0000').substringBefore('\u0000').toInt() / 2
            val all = changes(scan.substringAfter('\u0000').substringAfter('\u0000'))
            val conflicts = if (info.ahead > 0 && info.behind > 0)
                GitNative.call("conflicts", repo, info.head, info.tip).split('\u0000').dropLast(1) else emptyList()
            GitPage(info, scan.substringBefore('\u0000'), all.take(count), history, all.drop(count), shelves, conflicts)
        }
    }

    private fun savePoint(page: GitPage, name: String): GitCheckpoint {
        val point = GitCheckpoint(UUID.randomUUID().toString(), System.currentTimeMillis(), name, page.info.branch, page.snapshot)
        GitNative.call("pin-trees", repo, point.id, point.index, point.work)
        point.save(checkpoints)
        return point
    }

    fun checkpoint(page: GitPage, name: String) = DraftTransfer.locked(app, id) { transfer ->
        draft(transfer) { local ->
            checkPage(page, local)
            savePoint(page, name)
        }
    }

    fun checkpoint(id: String): GitCheckpoint = GitCheckpoint.list(checkpoints).single { it.id == id }

    fun removeCheckpoint(pointId: String) = DraftTransfer.locked(app, id) {
        val point = checkpoint(pointId)
        if (exists) GitNative.call("unpin-trees", repo, point.id, point.index, point.work)
        Files.deleteIfExists(checkpoints.resolve(point.id))
    }

    fun published(review: String) = DraftTransfer.locked(app, id) { transfer ->
        finish(transfer)
        transfer.generation() == review
    }

    private fun checkPage(page: GitPage, local: Path) {
        if (info().branch != page.info.branch ||
            GitNative.call("scan", repo, local.toString()).substringBefore('\u0000') != page.snapshot) throw IOException("stale")
    }

    fun checkpointPlan(page: GitPage, point: GitCheckpoint) = DraftTransfer.locked(app, id) {
        point.plan(page.info.branch, page.snapshot) {
            GitNative.call("head-tree", repo, page.info.branch, page.info.head)
        }
    }

    fun checkpointChanges(plan: CheckpointPlan): Pair<List<GitChange>, List<GitChange>> =
        DraftTransfer.locked(app, id) {
            val current = plan.snapshot.split(':')
            changes(GitNative.call("tree-diff", repo, current[2], plan.work)) to
                changes(GitNative.call("tree-diff", repo, current[1], plan.index))
        }

    fun restorePoint(page: GitPage, plan: CheckpointPlan, label: String, backup: String) =
        DraftTransfer.locked(app, id) { transfer ->
            draft(transfer) { local ->
                checkPage(page, local)
                if (!plan.matches(page.info.branch, page.snapshot) || !plan.changed) throw IOException("stale")
                val revision = transfer.metadata("project.revision").getString("digest")
                val review = UUID.randomUUID().toString()
                try {
                    savePoint(page, backup)
                    stage(review, plan.work, local, page.snapshot.substringAfterLast(':'), true)
                    Files.write(state.resolve("receive-$review"), listOf(revision, page.snapshot.substringBeforeLast(':'),
                        "local", plan.index, "", plan.branch))
                    GitReview(review, revision, label)
                } catch (failure: Exception) {
                    projects.discardReview(review)
                    throw failure
                }
            }
        }

    fun stageFiles(snapshot: String, paths: List<String>, remove: Boolean) = DraftTransfer.locked(app, id) { transfer ->
        draft(transfer) { root ->
            GitNative.call(if (remove) "unstage" else "stage", repo, root.toString(), snapshot, *paths.toTypedArray())
        }
    }

    fun side(info: GitInfo, path: String, side: String) = DraftTransfer.locked(app, id) {
        GitNative.call("side", repo, info.head, info.tip, path, side)
    }

    fun drop(hash: String) = DraftTransfer.locked(app, id) { transfer ->
        finish(transfer)
        GitNative.call("drop", repo, hash)
    }

    fun diff(hash: String) = DraftTransfer.locked(app, id) { changes(GitNative.call("diff", repo, hash)) }

    fun incoming(info: GitInfo) = DraftTransfer.locked(app, id) {
        changes(GitNative.call("diff", repo, info.tip, info.head))
    }

    fun commit(snapshot: String, name: String, email: String, message: String) = DraftTransfer.locked(app, id) { transfer ->
        draft(transfer) { root -> GitNative.call("commit", repo, root.toString(), snapshot, name, email, message) }
    }

    fun remote(name: String, address: String, auth: GitAuth, expected: GitInfo) = DraftTransfer.locked(app, id) { transfer ->
        finish(transfer)
        if (info() != expected || (name != expected.remote && name in expected.remotes)) throw IOException("stale")
        if (!validRemote(name)) throw RemoteFailure(R.string.remote_bad_name)
        val url = if (address.isBlank()) "" else GitEndpoint.parse(address).url
        GitNative.call("remote", repo, url, name)
        bind(name, url, auth)
    }

    fun select(name: String) = DraftTransfer.locked(app, id) { transfer ->
        finish(transfer)
        if (name !in info().remotes) throw IOException("stale")
        GitNative.call("select", repo, name)
    }

    fun network(push: Boolean, expected: GitInfo, auth: GitAuth) = DraftTransfer.locked(app, id) { transfer ->
        finish(transfer)
        val current = info()
        if (current != expected) throw IOException("stale")
        GitConnection(app).run(if (push) "push" else "fetch", repo, current.url, current.branch, auth)
        bind(current.remote, current.url, auth)
    }

    fun clone(url: String, branch: String, auth: GitAuth): GitReview {
        val endpoint = GitEndpoint.parse(url)
        Files.createDirectories(state)
        try {
            GitConnection(app).run("clone", repo, endpoint.url, branch, auth)
            bind("origin", endpoint.url, auth)
            val head = info().head
            if (head.isEmpty()) throw IOException("tree")
            stage(id, head)
            return GitReview(id)
        } catch (failure: Exception) {
            discard()
            throw failure
        }
    }

    private fun stage(review: String, hash: String, local: Path? = null, previous: String? = null, trees: Boolean = false) = scratch { dir ->
        val source = Files.createDirectory(dir.resolve("source"))
        val export = if (trees) "export-tree" else "export"
        GitNative.call(export, repo, hash, source.toString())
        WorkspaceManifest.read(source)
        if (local != null && previous != null) {
            // Carry ignored local files through a fast-forward. Never overwrite a local
            // file that has just become tracked upstream.
            val base = Files.createDirectory(dir.resolve("base"))
            GitNative.call(export, repo, previous, base.toString())
            Files.walk(local).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach { file ->
                    val relative = local.relativize(file)
                    if (!Files.exists(base.resolve(relative)) && !relative.startsWith(".launcher") &&
                        !relative.startsWith(".dart_tool") && !relative.startsWith("packages/launcher_sdk") &&
                        !relative.startsWith("vendor") && relative.toString() !in setOf("pubspec.lock", "pubspec_overrides.yaml")) {
                        val target = source.resolve(relative)
                        Files.createDirectories(target.parent)
                        Files.copy(file, target)
                    }
                }
            }
        }
        val zip = dir.resolve("project.zip")
        Files.newOutputStream(zip).use { ProjectArchive.writeImportedTree(source, it) }
        projects.stageArchive(review, zip)
    }

    fun localReview(page: GitPage, op: String, argument: String, label: String): GitReview =
        DraftTransfer.locked(app, id) { transfer ->
            require(op in setOf("stash", "restore", "apply"))
            draft(transfer) { local ->
                val revision = transfer.metadata("project.revision").getString("digest")
                val extra = if (argument.isEmpty()) emptyArray() else arrayOf(argument)
                val result = GitNative.call(op, repo, local.toString(), page.snapshot, *extra).split(':')
                val review = UUID.randomUUID().toString()
                try {
                    stage(review, result[0], local, page.snapshot.substringAfterLast(':'), true)
                    Files.write(state.resolve("receive-$review"), listOf(revision, page.snapshot.substringBeforeLast(':'),
                        "local", result[1], result[2]))
                    GitReview(review, revision, label)
                } catch (e: Exception) {
                    projects.discardReview(review)
                    throw e
                }
            }
        }

    fun receive(page: GitPage, resolutions: Map<String, GitChoice> = emptyMap()): GitReview =
        DraftTransfer.locked(app, id) { transfer ->
            draft(transfer) { local ->
                val current = info()
                if (page.info != current || page.dirty || current.behind == 0 ||
                    GitNative.call("scan", repo, local.toString()).substringBefore('\u0000') != page.snapshot)
                    throw IOException("stale")
                val target = if (current.ahead == 0) current.tip else {
                    val prefs = app.getSharedPreferences("git-author", Context.MODE_PRIVATE)
                    val args = page.conflicts.flatMap { path ->
                        val choice = resolutions[path] ?: throw IOException("conflicts")
                        listOf(path, choice.mode, choice.text)
                    }
                    GitNative.call("merge", repo, current.head, current.tip, prefs.getString("name", "Launcher")!!,
                        prefs.getString("email", "launcher@localhost")!!, "Merge " + current.remote + "/" + current.branch,
                        *args.toTypedArray())
                }
                val review = UUID.randomUUID().toString()
                val revision = transfer.metadata("project.revision").getString("digest")
                try {
                    stage(review, target, local, current.head)
                    Files.write(state.resolve("receive-$review"), listOf(revision, page.snapshot.substringBeforeLast(':'),
                        "advance", target, current.tip, current.url, current.remote))
                    GitReview(review, revision, current.url)
                } catch (e: Exception) {
                    projects.discardReview(review)
                    throw e
                }
            }
        }

    fun publishForAgent(review: GitReview) {
        try {
            val source = ShellProjects.inspect(ProjectWorkspace.projects(app).resolve(".review-" + review.id).toFile())
            val caps = source.capabilities(ProjectCompiler.packageConfig(source))
            val before = DraftTransfer(app, id).capabilities()
            if (caps.scope() != before.scope()) throw HostError("review_required", "请在同步页面核对权限变化")
            ProjectReplacement(app, id, review.id).publish(review.revision, caps, this)
        } finally { discard(review.id) }
    }

    fun prepare(review: String, revision: String, transfer: DraftTransfer) {
        finish(transfer)
        val expected = Files.readAllLines(state.resolve("receive-$review"))
        if (expected[0] != revision || expected[1] != GitNative.call("index", repo, repo.toString())) throw IOException("stale")
        if (expected[2] == "local" && expected.size > 5 && expected[5] != info().branch)
            throw IOException("stale")
        if (expected[2] == "advance") {
            val current = info()
            if (expected.drop(4) != listOf(current.tip, current.url, current.remote)) throw IOException("stale")
        }
        val temp = state.resolve("git-next")
        Files.write(temp, listOf(review) + expected)
        Files.move(temp, pending, ATOMIC_MOVE)
    }

    fun finish(transfer: DraftTransfer) {
        if (!Files.exists(pending)) return
        val record = Files.readAllLines(pending)
        if (transfer.generation() == record[0]) {
            val (head, staged) = record[2].split(':')
            if (record[3] == "local") GitNative.call("finish-local", repo, repo.toString(), record[4], record[5])
            else GitNative.call("advance", repo, head, record[4], staged, record[5])
        }
        Files.deleteIfExists(pending)
    }

    fun discard(review: String = id) {
        if (review == id && !projects.installed(id)) ShellProjects.removeTree(repo)
        Files.deleteIfExists(state.resolve("receive-$review"))
        projects.discardDocument(review)
    }
}
