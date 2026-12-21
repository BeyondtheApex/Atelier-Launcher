package dev.flutterlauncher.runner

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.ResidentWire
import dev.flutterlauncher.home.LocalizedSources
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.WorkspaceFiles
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** The slot owns its frontend, accepted component and stable source URIs until the client disconnects. */
internal class ResidentFrontend(private val context: Context, private val slot: Int, private val project: String, private val session: String,
                                private val revision: String, private val entry: String) {
    private class CompileFailure(message: String) : IOException(message)

    fun run(sources: ParcelFileDescriptor, channel: ParcelFileDescriptor) {
        require(slot in 0..1 && UUID.fromString(project).toString() == project && revision.matches(Regex("[0-9a-f]{64}")))
        require(UUID.fromString(session).toString() == session)
        val parent = context.noBackupFilesDir.toPath().resolve("jit-sessions").resolve(slot.toString())
        if (!parent.toFile().deleteRecursively()) throw IOException("Cannot clean JIT slot")
        val work = Files.createDirectories(parent.resolve(project))
        try {
            if (sources.statSize !in 1L..IRunner.MAX_AOT_BYTES.toLong()) throw IOException("Invalid source archive")
            val root = work.resolve("sources")
            val cache = PreviewKernelCache(context, project, slot, revision)
            DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(channel.dup()).buffered()).use { input ->
                DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(channel.dup()).buffered(65536)).use { output ->
                    val hit = cache.restore(work)
                    ResidentWire.message(output, ResidentWire.LOG, if (hit) "JIT cache hit" else "JIT cache miss")
                    output.flush()
                    var process: Process? = null
                    var frontend: Frontend? = null
                    fun startFrontend(): Frontend {
                        Files.createDirectory(root)
                        ParcelFileDescriptor.AutoCloseInputStream(sources.dup()).use { ProjectArchive.extract(it, root) }
                        val manifest = RunnerProjectInputs.inspect(context, root)
                        require(entry == manifest.entry) { "Preview entry differs from project manifest" }
                        val tools = CompilerTools.prepare(context, BuildConfig.DEVICE_COMPILER_ID, BuildConfig.LOCALIZATION_COMPILER_ID)
                        if (LocalizedSources.enabled(root)) generate(tools, root, if (hit) null else output)
                        val graph = root.resolve(".dart_tool/package_config.json")
                        val graphHash = WorkspaceFiles.revision(WorkspaceFiles.bytes(graph))
                        val seedKey = "$entry/$graphHash"
                        val args = tools.frontend(false, graph, work, portable = true)
                        args.addAll(listOf("--incremental", "--enable-asserts", "--output-dill=" + work.resolve("frontend.dill")))
                        if (hit) args.addAll(listOf("--initialize-from-dill=" + work.resolve("initial.dill"),
                            "--assume-initialize-from-dill-up-to-date"))
                        else {
                            val seed = work.resolve("seed.dill")
                            val local = cache.previous(seedKey, seed)
                            val bundled = if (local) false else context.assets.open("preview-seed/graph.sha256")
                                .bufferedReader().use { it.readText().trim() == graphHash } && entry == "lib/main.dart"
                            if (bundled) context.assets.open("preview-seed/kernel.dill").use { Files.copy(it, seed) }
                            if (local || bundled) {
                                args.add("--initialize-from-dill=$seed")
                                ResidentWire.message(output, ResidentWire.LOG, if (local) "Checking previous Kernel sources" else "Checking bundled Kernel sources")
                                output.flush()
                            }
                        }
                        val child = tools.start(args, work.toFile())
                        process = child
                        automationEntry(context, work, root, sourceUri(entry), manifest.targets)
                        val compiler = Frontend(work, "org-dartlang-preview:///launcher_entry.dart",
                            child.inputStream.bufferedReader(), child.outputStream.bufferedWriter())
                        compiler.send("compile " + compiler.entryUri)
                        val full = compiler.kernel()
                        compiler.send("accept")
                        if (!hit) {
                            Files.move(full, work.resolve("initial.dill"))
                            FlutterAssetBundle.build(context, root, work.resolve("assets.apk"))
                            try { cache.save(work, seedKey) }
                            catch (error: IOException) { ResidentWire.message(output, ResidentWire.LOG, "JIT cache: " + error.message) }
                        }
                        return compiler
                    }
                    try {
                        if (!hit) frontend = startFrontend()
                        Files.write(work.resolve("session"), session.toByteArray())
                        output.writeByte(ResidentWire.ACK)
                        output.flush()
                        // Rehydrate the exact accepted component before applying the first change to its source tree.
                        commands(input, output, WorkspaceFiles(root)) {
                            frontend ?: startFrontend().also { frontend = it }
                        }
                    } finally { process?.destroyForcibly() }
                }
            }
        } finally { work.toFile().deleteRecursively() }
    }

    private fun generate(tools: CompilerTools, root: Path, output: DataOutputStream?) {
        val generator = tools.start(tools.localizations(), root.toFile())
        try {
            generator.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) if (output != null) ResidentWire.message(output, ResidentWire.LOG, line)
            }
            if (generator.waitFor() != 0) throw IOException("Translation generation failed")
        } finally { generator.destroyForcibly() }
    }

    private fun commands(input: DataInputStream, output: DataOutputStream, files: WorkspaceFiles, compiler: () -> Frontend) {
        var awaitingDecision = false
        while (true) {
            val command = input.read()
            if (command == -1) return
            when (command) {
                ResidentWire.ACCEPT, ResidentWire.REJECT -> {
                    check(awaitingDecision)
                    compiler().decide(command == ResidentWire.ACCEPT)
                    awaitingDecision = false
                    output.writeByte(ResidentWire.ACK)
                }
                ResidentWire.WINDOW_DELTA -> {
                    check(!awaitingDecision)
                    val frontend = compiler()
                    val changes = receiveChanges(input, files)
                    val boundary = UUID.randomUUID().toString()
                    frontend.send((listOf("recompile " + frontend.entryUri + " " + boundary) + changes + boundary).joinToString("\n"))
                    try {
                        val kernel = frontend.kernel()
                        Files.copy(kernel, frontend.work.resolve("delta.dill"), REPLACE_EXISTING)
                        awaitingDecision = true
                        output.writeByte(ResidentWire.ACK)
                    } catch (invalid: CompileFailure) {
                        frontend.decide(false)
                        ResidentWire.message(output, ResidentWire.RELOAD_ERROR, invalid.message.orEmpty())
                    }
                }
                else -> throw IOException("Invalid resident command")
            }
            output.flush()
        }
    }

    private fun receiveChanges(input: DataInputStream, files: WorkspaceFiles): List<String> {
        val count = input.readInt()
        require(count in 1..128)
        var total = 0L
        return (0 until count).map {
            val name = input.readUTF()
            require(name.endsWith(".dart"))
            val path = files.resolve(name, false)
            val size = input.readInt()
            require(size in -1..WorkspaceFiles.MAX_BYTES)
            total += maxOf(0, size)
            require(total <= IRunner.MAX_AOT_BYTES)
            if (size < 0) Files.deleteIfExists(path) else {
                Files.createDirectories(path.parent)
                Files.newOutputStream(path).use { ResidentWire.copy(input, it, size.toLong()) }
            }
            sourceUri(name)
        }
    }

    private fun sourceUri(name: String) = "org-dartlang-preview:///sources/" + Uri.encode(name, "/")

    internal class Frontend(val work: Path, val entryUri: String, val output: BufferedReader, val input: BufferedWriter) {
        fun send(text: String) {
            input.write(text)
            input.newLine()
            input.flush()
        }

        private fun line(): String = output.readLine() ?: throw EOFException("Resident Dart frontend stopped")

        private fun marker(): String {
            val header = line()
            if (!header.startsWith("result ")) throw IOException("Invalid frontend reply: " + header.take(256))
            return header.substring(7)
        }

        fun kernel(): Path {
            val marker = marker()
            val diagnostic = StringBuilder()
            while (true) {
                val line = line()
                if (line.startsWith("$marker ")) {
                    val status = line.substring(marker.length + 1)
                    if (status.substringAfterLast(' ') != "0") throw CompileFailure(diagnostic.toString().ifBlank { status })
                    val file = work.resolve(status.substringBeforeLast(' ')).normalize()
                    if (!file.startsWith(work) || !Files.isRegularFile(file)) throw IOException("Invalid frontend Kernel")
                    return file
                }
                if (line != marker && diagnostic.length < ResidentWire.MAX_DIAGNOSTIC)
                    diagnostic.appendLine(line.take(ResidentWire.MAX_DIAGNOSTIC - diagnostic.length))
            }
        }

        fun decide(accept: Boolean) {
            send(if (accept) "accept" else "reject")
            if (!accept) {
                val end = marker()
                while (line() != end) { /* Drain the rejection acknowledgement. */ }
            }
        }
    }
}
