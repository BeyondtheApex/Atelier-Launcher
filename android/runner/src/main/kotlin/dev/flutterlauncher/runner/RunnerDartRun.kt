package dev.flutterlauncher.runner

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.flutterlauncher.contract.IDartRun
import dev.flutterlauncher.contract.RunnerPeer
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.WorkspaceFiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Compiles a frozen runner workspace and executes the script in its own process group. */
internal class RunnerDartRun private constructor(private val context: Context, private val owner: IBinder,
    val id: String, val project: String, val caller: String, val entry: String, val mode: String, val slot: Int, private val signature: String, private val started: Long = System.currentTimeMillis()) : IDartRun.Stub() {
    private data class Input(val text: String, val eof: Boolean)
    private data class Output(val cursor: Int, val stream: String, val text: String)
    private val render: RenderExperiment? = if (mode == "render") RenderExperiment(context, id, slot, { checkpoint() }, ::drain) else null
    @Volatile var finished = false
        private set
    @Synchronized fun summary() = JSONObject().put("run", id).put("project", project).put("caller", caller)
        .put("entry", entry).put("state", phase).put("mode", mode).put("pid", render?.rendererPid?.takeIf { it > 0 } ?: render?.compilerPid ?: group).put("started", started).put("eof", eof)
        .put("exitCode", exitCode ?: JSONObject.NULL)

    private val compiled = CountDownLatch(1)
    private var outputReady: CountDownLatch? = null

    private fun signalReader() {
        outputReady?.countDown()
        outputReady = null
    }
    private val inputs = ArrayBlockingQueue<Input>(8)
    private val output = ArrayDeque<Output>()
    private var next = 0
    private var buffered = 0
    private var phase = "compiling"
    private var exitCode: Int? = null
    private var stopped = false
    private var eof = false
    private var process: Process? = null
    @Volatile private var group = 0
    private val death = IBinder.DeathRecipient { stop("cancelled") }

    @Synchronized private fun checkpoint(terminal: Boolean = false) {
        val record = summary().put("signature", signature)
        if (terminal) {
            val events = JSONArray()
            for (event in output) events.put(JSONArray().put(event.cursor).put(event.stream).put(event.text))
            record.put("events", events).put("cursor", next)
        }
        journal.write(record, group, render?.compilerPid ?: 0, render?.rendererPid ?: 0)
    }

    private fun authenticate() = check(Binder.getCallingUid() == RunnerPeer.uid(context, RunnerPeer.HOME))

    override fun read(cursor: Int, awaitCompilation: Boolean): String {
        authenticate()
        if (awaitCompilation && synchronized(this) { phase == "compiling" && next == cursor })
            compiled.await(20, TimeUnit.SECONDS)
        if (awaitCompilation) {
            val signal = synchronized(this) {
                if (render == null && phase == "running" && cursor == next)
                    outputReady ?: CountDownLatch(1).also { outputReady = it }
                else null
            }
            signal?.await(1, TimeUnit.SECONDS)
        }
        return snapshot(cursor)
    }

    @Synchronized private fun snapshot(cursor: Int): String {
        require(cursor in 0..next)
        val first = output.peekFirst()?.cursor ?: next + 1
        val events = JSONArray()
        var last = maxOf(cursor, first - 1)
        for (entry in output) {
            if (entry.cursor <= cursor) continue
            events.put(JSONObject().put("stream", entry.stream).put("text", entry.text))
            last = entry.cursor
            if (events.length() == 4) break
        }
        return JSONObject().put("state", phase).put("cursor", last).put("more", last < next)
            .put("lost", cursor < first - 1).put("events", events).put("exitCode", exitCode ?: JSONObject.NULL).toString()
    }

    @Synchronized override fun input(text: String, close: Boolean) {
        authenticate()
        require(text.length <= 16384)
        check(!stopped && phase == "running" && render == null && !eof) { "not_running" }
        check(inputs.offer(Input(text, close))) { "busy" }
        text.chunked(2048).forEach { append("stdin", it) }
        eof = close
    }

    override fun capture(): ParcelFileDescriptor {
        authenticate()
        check(synchronized(this) { phase == "running" } && render != null) { "not_running" }
        return render.capture()
    }

    override fun frame(request: String): ParcelFileDescriptor {
        authenticate()
        check(synchronized(this) { phase == "running" } && render != null) { "not_running" }
        return render.frame(request)
    }

    override fun reload(source: String?): String {
        authenticate()
        check(synchronized(this) { phase == "running" } && render != null) { "not_running" }
        val bytes = if (source != null) {
            require(source.length <= 65536)
            source.toByteArray()
        } else if (project == "builtin") {
            val files = BuiltinSources(context).workspace()
            dev.flutterlauncher.home.SharedSources.requireLinkedEdits(files, listOf(mapOf("path" to entry)))
            requireNotNull(WorkspaceFiles.bytes(files.resolve(entry, false))).also { require(it.size <= 65536) }
        } else {
            require(project != "scratch" && entry != "<source>")
            val drafts = RunnerDrafts(context)
            val frozen = drafts.script(project, entry)
            java.util.zip.ZipInputStream(ParcelFileDescriptor.AutoCloseInputStream(frozen)).use { zip ->
                var item = zip.nextEntry
                while (item != null && item.name != entry) item = zip.nextEntry
                check(item != null) { "entry_missing" }
                val data = java.io.ByteArrayOutputStream()
                val block = ByteArray(8192)
                while (true) {
                    val n = zip.read(block)
                    if (n < 0) break
                    require(data.size() + n <= 65536)
                    data.write(block, 0, n)
                }
                data.toByteArray()
            }
        }
        return try { render.reload(bytes) } catch (failure: Exception) {
            val message = failure.message.orEmpty().take(2048)
            append("stderr", message)
            throw IllegalStateException(message)
        }
    }

    override fun finished(): Boolean { authenticate(); return finished }

    override fun cancel() { authenticate(); stop("cancelled") }

    @Synchronized private fun stop(reason: String) {
        if (stopped || phase !in setOf("compiling", "running")) return
        stopped = true
        phase = reason
        signalReader()
        render?.close()
        compiled.countDown()
        terminate()
    }

    @Synchronized private fun terminate() {
        if (group > 1) { runCatching { Os.kill(-group, OsConstants.SIGKILL) }; group = 0 }
        process?.destroyForcibly()
    }

    @Synchronized private fun append(stream: String, text: String) {
        output.addLast(Output(++next, stream, text))
        signalReader()
        buffered += text.length
        while (buffered > 131072 || output.size > 4096) buffered -= output.removeFirst().text.length
    }

    private fun drain(input: InputStream, stream: String) {
        input.reader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(2048)
            while (true) {
                val size = reader.read(buffer)
                if (size < 0) break
                append(stream, String(buffer, 0, size))
            }
        }
    }

    private fun stage(builder: ProcessBuilder, interactive: Boolean): Int {
        // The fixed prologue reports the group leader on a private pipe before executing any project code.
        val command = listOf("/system/bin/setsid", "/system/bin/sh", "-c", "echo \$\$; exec \"\$@\"", "dart") + builder.command()
        val child = synchronized(this) {
            check(!stopped)
            builder.command(command).redirectErrorStream(false).start().also { process = it }
        }
        val stdout = child.inputStream.buffered()
        var writer: Thread? = null
        try {
            val pid = StringBuilder()
            while (true) {
                val value = stdout.read()
                if (value == 10) break
                check(value in 48..57 && pid.length < 10)
                pid.append(value.toChar())
            }
            synchronized(this) {
                group = pid.toString().toInt()
                check(group > 1 && !stopped)
                if (interactive) {
                    phase = "running"
                    compiled.countDown()
                }
                checkpoint()
            }
            if (interactive) writer = thread(name = "dart-stdin", isDaemon = true) {
                try {
                    child.outputStream.bufferedWriter().use { sink ->
                        while (true) {
                            val request = inputs.take()
                            sink.write(request.text)
                            sink.flush()
                            if (request.eof) break
                        }
                    }
                } catch (_: InterruptedException) { } catch (_: java.io.IOException) { }
            } else child.outputStream.close()
            val errors = thread(name = "dart-stderr", isDaemon = true) {
                try { drain(child.errorStream, "stderr") } catch (_: java.io.IOException) { }
            }
            val normal = thread(name = "dart-stdout", isDaemon = true) {
                try { drain(stdout, "stdout") } catch (_: java.io.IOException) { }
            }
            val status = child.waitFor()
            terminate()
            normal.join(2000)
            errors.join(2000)
            return status
        } finally {
            synchronized(this) { terminate(); group = 0; process = null }
            writer?.interrupt()
            stdout.close()
            child.errorStream.close()
        }
    }

    private fun run(project: String, path: String?, source: String?, args: List<String>) {
        val directory = Files.createDirectories(context.cacheDir.toPath().resolve("dart-runs"))
        val scratch = Files.createDirectory(directory.resolve(id))
        var builtin: java.nio.file.Path? = null
        try {
            while (!compilers.tryAcquire(250, TimeUnit.MILLISECONDS)) synchronized(this) { check(!stopped) }
            var commands = emptyList<List<String>>()
            val root = scratch.resolve("project")
            val environment = mapOf("HOME" to root.toString(), "TMPDIR" to Files.createDirectory(scratch.resolve("tmp")).toString())
            val tools: CompilerTools
            try {
                synchronized(this) { check(!stopped) }
                Files.createDirectory(root)
                val packages = if (project == "scratch" || project == "builtin") {
                    DevelopmentCache.acquireBuiltin(context).also { builtin = it }
                } else {
                    val drafts = RunnerDrafts(context)
                    val frozen = drafts.script(project, path)
                    ParcelFileDescriptor.AutoCloseInputStream(frozen).use { ProjectArchive.extract(it, root) }
                    root
                }
                val entry = if (path != null && project == "builtin") {
                    val files = WorkspaceFiles(packages)
                    dev.flutterlauncher.home.SharedSources.requireLinkedEdits(files, listOf(mapOf("path" to path)))
                    files.resolve(path, false).also { require(path.endsWith(".dart") && Files.isRegularFile(it)) }
                } else if (path != null) WorkspaceFiles(root).resolve(path, false).also {
                    require(path.endsWith(".dart") && Files.isRegularFile(it))
                } else Files.createTempFile(root, "session-", ".dart").also { Files.write(it, requireNotNull(source).toByteArray()) }
                tools = CompilerTools.prepare(context, BuildConfig.DEVICE_COMPILER_ID, BuildConfig.LOCALIZATION_COMPILER_ID)
                if (render != null) {
                    RunnerProjectInputs.inspect(context, packages)
                    if (builtin == null && dev.flutterlauncher.home.LocalizedSources.enabled(root)) {
                        val code = stage(tools.builder(tools.localizations(), root.toFile(), environment), false)
                        if (code != 0) { complete(code); return }
                    }
                    render.compile(tools, packages, entry, scratch)
                } else {
                    commands = tools.scriptCommands(packages, entry, scratch, args)
                    for (command in commands.dropLast(1)) {
                        val code = stage(tools.builder(command, root.toFile(), environment), false)
                        if (code != 0) { complete(code); return }
                    }
                }
            } finally { compilers.release() }
            if (render == null) complete(stage(tools.builder(commands.last(), root.toFile(), environment), true))
            else {
                render.launch(args)
                synchronized(this) { check(!stopped); phase = "running"; compiled.countDown() }
                render.ended.get()
                check(stopped) { "renderer_exited" }
            }
        } finally {
            builtin?.let { DevelopmentCache.releaseBuiltin(it) }
            render?.close()
            removeWorkspace(scratch)
        }
    }

    @Synchronized private fun complete(code: Int) {
        if (!stopped) {
            phase = if (code == 0) "done" else "failed"
            exitCode = code
            signalReader()
        }
    }

    companion object {
        private val compilers = Semaphore(2, true)
        private val runs = LinkedHashMap<String, RunnerDartRun>()
        private fun prefs(context: Context) = context.getSharedPreferences("dart-processes", Context.MODE_PRIVATE)
        private fun limit(context: Context) = prefs(context).getInt("limit", 8)

        private lateinit var journal: RunnerDartJournal

        @Synchronized fun restore(context: Context) {
            if (::journal.isInitialized) return
            journal = RunnerDartJournal(context)
            for (row in journal.records()) {
                val run = RunnerDartRun(context.applicationContext, Binder(), row.getString("run"),
                    row.getString("project"), row.getString("caller"), row.getString("entry"),
                    row.getString("mode"), -1, row.optString("signature"), row.getLong("started"))
                run.phase = row.getString("state")
                if (!row.has("events")) {
                    journal.reap(row)
                    run.phase = "interrupted"
                    // A workspace can contain symlinks created by the program. Never traverse them during cleanup.
                    removeWorkspace(context.cacheDir.toPath().resolve("dart-runs").resolve(run.id))
                    run.checkpoint(true)
                } else {
                    run.eof = row.optBoolean("eof")
                    if (!row.isNull("exitCode")) run.exitCode = row.getInt("exitCode")
                    val events = row.getJSONArray("events")
                    for (i in 0 until events.length()) {
                        val event = events.getJSONArray(i)
                        val text = event.getString(2)
                        run.output.addLast(Output(event.getInt(0), event.getString(1), text))
                        run.buffered += text.length
                    }
                    run.next = row.getInt("cursor")
                }
                run.finished = true
                run.compiled.countDown()
                runs[run.id] = run
            }
            pruneHistory()
        }

        private fun removeWorkspace(root: java.nio.file.Path) {
            if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(path: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    Files.deleteIfExists(path)
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(path: java.nio.file.Path, error: java.io.IOException?): java.nio.file.FileVisitResult {
                    if (error != null) throw error
                    Files.deleteIfExists(path)
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
        }

        @Synchronized private fun pruneHistory() {
            val old = runs.values.filter { it.finished }.dropLast(32)
            for (run in old) {
                runs.remove(run.id)
                journal.remove(run.id)
            }
        }

        @Synchronized fun configure(context: Context, value: Int) {
            require(value in 1..64)
            check(prefs(context).edit().putInt("limit", value).commit())
        }

        @Synchronized fun find(id: String, project: String?, caller: String?) =
            runs[id]?.takeIf { (project == null || it.project == project) && (caller == null || it.caller == caller) }

        @Synchronized fun list(context: Context, project: String?, caller: String?): String {
            val rows = JSONArray()
            for (run in runs.values.toList().asReversed()) if (find(run.id, project, caller) != null) rows.put(run.summary())
            return JSONObject().put("limit", limit(context)).put("active", runs.values.count { !it.finished })
                .put("runs", rows).toString()
        }

        fun usage(context: Context, processes: Array<dev.flutterlauncher.contract.RunnerProcess>): Array<dev.flutterlauncher.contract.RunnerDartUsage> {
            val active = synchronized(this) { runs.values.filterNot { it.finished } }
            val groups = processes.associate { process ->
                process.pid to runCatching {
                    java.io.File(java.io.File("/proc", process.pid.toString()), "stat")
                        .readText().substringAfterLast(") ").split(' ', limit = 4)[2].toInt()
                }.getOrNull()
            }
            return active.map { session ->
                val group = session.group
                val owned = listOf(group, session.render?.compilerPid ?: 0, session.render?.rendererPid ?: 0)
                    .filter { it > 1 }.toSet()
                val sampled = processes.filter { it.pid in owned || group > 1 && groups[it.pid] == group }
                dev.flutterlauncher.contract.RunnerDartUsage().apply {
                    run = session.id
                    mode = session.mode
                    entry = session.entry
                    pids = (owned + sampled.map { it.pid }).toIntArray()
                    val values = pids.map { pid ->
                        val kb = sampled.firstOrNull { it.pid == pid }?.pssKb ?: 0
                        if (kb > 0 || pid != session.render?.rendererPid) kb else session.render?.pssKb() ?: -1L
                    }
                    partial = values.any { it <= 0 }
                    pssKb = if (partial && values.none { it > 0 }) -1 else values.filter { it > 0 }.sum()
                    diskBytes = runCatching { RunnerDisk().allocated(context.cacheDir.resolve("dart-runs/$run")) }.getOrDefault(-1)
                }
            }.toTypedArray()
        }

        private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }

        @Synchronized fun start(context: Context, owner: IBinder, id: String, caller: String, project: String, path: String?, source: String?, args: List<String>, mode: String): RunnerDartRun {
            require((if (project == "scratch") source != null && path == null else project == "builtin" || UUID.fromString(project).toString() == project) &&
                (path == null) != (source == null) && mode in setOf("console", "render"))
            require((path?.length ?: 0) <= 1024 && (source?.length ?: 0) <= 65536 &&
                args.size <= 64 && args.all { it.length <= 2048 && '\u0000' !in it })
            require(UUID.fromString(id).toString() == id && caller.length in 1..256)
            val signature = UUID.nameUUIDFromBytes(JSONArray(listOf(mode, path, source, args)).toString().toByteArray()).toString()
            runs[id]?.let { existing ->
                require(existing.project == project && existing.caller == caller && existing.signature == signature)
                return existing
            }
            check(runs.values.count { !it.finished } < limit(context)) { "busy" }
            pruneHistory()
            val used = runs.values.filterNot { it.finished }.map { it.slot }
            val slot = if (mode == "render") (0 until ExperimentSlots.COUNT).firstOrNull { it !in used } ?: error("render_busy") else -1
            val run = RunnerDartRun(context.applicationContext, owner, id, project, caller, path ?: "<source>", mode, slot, signature)
            runs[id] = run
            try {
                run.checkpoint()
                owner.linkToDeath(run.death, 0)
                thread(name = "dart-execution") {
                    val timeout = timer.schedule({ run.stop("timeout") }, 5, TimeUnit.MINUTES)
                    try { run.run(project, path, source, args) }
                    catch (failure: Exception) {
                        synchronized(run) {
                            if (!run.stopped) {
                                run.append("stderr", failure.message.orEmpty().take(2048))
                                run.phase = "failed"
                            }
                        }
                    } finally {
                        run.compiled.countDown()
                        timeout.cancel(false)
                        runCatching { owner.unlinkToDeath(run.death, 0) }
                        try { run.checkpoint(true) }
                        catch (failure: java.io.IOException) { android.util.Log.w("RunnerDart", "Could not save execution history", failure) }
                        finally { run.finished = true; pruneHistory() }
                    }
                }
            } catch (failure: Exception) { runs.remove(id); journal.remove(id); throw failure }
            return run
        }
    }
}
