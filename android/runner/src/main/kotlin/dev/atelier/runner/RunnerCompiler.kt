package dev.atelier.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.StructPollfd
import android.util.Log
import dev.flutterlauncher.contract.IRunner
import dev.atelier.launcher.WorkspaceFiles
import java.io.DataOutputStream
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import dev.atelier.launcher.LocalizedSources
import dev.atelier.launcher.ProjectArchive

internal class RunnerCompiler(private val context: Context) {
    fun compile(project: String, build: String, sources: ParcelFileDescriptor, entry: String, aot: Boolean, reply: ParcelFileDescriptor) {
        withInputs(sources) { stage, root ->
            val manifest = RunnerProjectInputs.inspect(context, root)
            if (entry != manifest.entry) throw IOException("Build entry differs from project manifest")
            val main = root.resolve(manifest.entry)
            val kernel = stage.resolve("application.dill")
            val tools = CompilerTools.prepare(context, BuildConfig.DEVICE_COMPILER_ID, BuildConfig.LOCALIZATION_COMPILER_ID)
            val candidates = RunnerCandidates(context, project)
            val log = candidates.log(build)
            Files.createDirectories(log.parentFile!!.toPath())
            Files.newOutputStream(log.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { diagnostics ->
                compileCandidate(stage, root, tools, main, kernel, aot, build, candidates, BuildOutput(reply, diagnostics))
            }
        }
    }

    private fun compileCandidate(stage: Path, root: Path, tools: CompilerTools, main: Path, kernel: Path,
                                 aot: Boolean, build: String, candidates: RunnerCandidates, stream: BuildOutput) {
        if (LocalizedSources.enabled(root)) stream.run(IRunner.LOCALIZATIONS, tools, tools.localizations(), root, stage)
        val frontend = tools.frontend(aot, root.resolve(".dart_tool/package_config.json"), stage)
        if (aot) frontend.addAll(listOf("--aot", "--tfa", "--target-os=android", "-Ddart.vm.product=true"))
        else frontend.add("--enable-asserts")
        frontend.add("--output-dill=$kernel")
        val entry = automationEntry(context, stage, root, main.toUri().toASCIIString(),
            dev.atelier.launcher.WorkspaceManifest.read(root).targets)
        frontend.add(entry.toUri().toASCIIString())
        stream.run(IRunner.FRONTEND, tools, frontend, stage, stage)
        val artifact = if (aot) {
            val lib = stage.resolve("libapp.so")
            stream.run(IRunner.SNAPSHOT, tools, tools.snapshot(kernel, lib), stage, stage)
            lib
        } else kernel
        val assets = stage.resolve("assets.apk")
        FlutterAssetBundle.build(context, root, assets)
        val policy = JSONObject(String(Files.readAllBytes(root.resolve("launcher.json")), Charsets.UTF_8))
        val hashes = JSONObject().put("targets", dev.atelier.launcher.WorkspaceManifest.read(root).targets)
            .put("allowOtherWallpapers", policy.optBoolean("allowOtherWallpapers", true))
            .put("standaloneWallpaper", policy.optBoolean("standaloneWallpaper", true))
            .put("wallpaperSupport", dev.atelier.launcher.OutputTargets.wallpaperSupport(policy))
        for (file in listOf(artifact, assets)) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    md.update(buffer, 0, n)
                }
            }
            hashes.put(file.fileName.toString(), md.digest().joinToString("") { "%02x".format(it) })
        }
        candidates.publish(build, aot, artifact.toFile(), assets.toFile())
        val receipt = Files.write(stage.resolve("result.json"), hashes.toString().toByteArray())
        stream.finished()
        stream.artifact(receipt)
    }

    fun solve(metadata: ParcelFileDescriptor, operation: String, name: String?, constraint: String?, reply: ParcelFileDescriptor) {
        withInputs(metadata) { stage, root ->
            val project = root.resolve("project")
            val tools = CompilerTools.prepare(context, BuildConfig.DEVICE_COMPILER_ID, BuildConfig.LOCALIZATION_COMPILER_ID)
            val command = tools.pub(context)
            if (name != null && !Regex("[a-z_][a-z0-9_]{0,99}").matches(name)) throw IOException("Invalid package name")
            if (constraint != null && !Regex("[A-Za-z0-9.+*^<>= -]{1,200}").matches(constraint))
                throw IOException("Invalid package constraint")
            when (operation) {
                "packages.resolve" -> command.add("get")
                "packages.addShared" -> {
                    requireNotNull(name)
                    command.addAll(listOf("add", """$name:{"path":"packages/$name"}"""))
                }
                "packages.update", "packages.add", "packages.remove" -> {
                    if (name == null) throw IOException("Missing package name")
                    command.add(when {
                        operation == "packages.remove" -> "remove"
                        operation == "packages.update" && constraint == null -> "upgrade"
                        else -> "add"
                    })
                    command.add(if (constraint == null) name else "$name:$constraint")
                }
                else -> throw IOException("Unknown Pub operation")
            }
            command.addAll(listOf("--offline", "--no-example"))
            val environment = mapOf("PUB_CACHE" to root.resolve("cache").toString(), "FLUTTER_ROOT" to root.resolve("flutter").toString(),
                "HOME" to root.toString(), "DART_SUPPRESS_ANALYTICS" to "true")
            val stream = BuildOutput(reply)
            stream.run(IRunner.PUB, tools, command, project, stage, environment)
            val config = project.resolve(".dart_tool/package_config.json")
            fun read(path: Path) = WorkspaceFiles.decode(WorkspaceFiles.bytes(path) ?: throw IOException("Missing Pub output"))
            val graph = JSONObject(read(config))
            val packages = graph.getJSONArray("packages")
            for (i in 0 until packages.length()) {
                val item = packages.getJSONObject(i)
                val dir = File(config.toUri().resolve(item.getString("rootUri"))).toPath().normalize()
                if (!dir.startsWith(root)) throw IOException("Unrecognized Pub package root")
                item.put("rootUri", URI(null, null, config.parent.relativize(dir).toString() + "/", null).toASCIIString())
            }
            val data = JSONObject().put("graph", graph).put("manifest", read(project.resolve("pubspec.yaml")))
                .put("lock", read(project.resolve("pubspec.lock")))
            val result = stage.resolve("result.json")
            Files.write(result, data.toString().toByteArray())
            stream.artifact(result)
        }
    }

    private fun withInputs(sources: ParcelFileDescriptor, work: (Path, Path) -> Unit) {
        if (sources.statSize !in 1L..IRunner.MAX_AOT_BYTES.toLong()) throw IOException("Invalid source archive size")
        // Android may trim cacheDir while the frontend is still writing its output.
        // Only the compiler executor owns this directory and recovers an interrupted build on retry.
        val parent = Files.createDirectories(context.noBackupFilesDir.toPath().resolve("compilation"))
        val stage = parent.resolve("stage")
        if (Files.exists(stage) && !stage.toFile().deleteRecursively()) throw IOException("Cannot reclaim compiler staging")
        Files.createDirectory(stage)
        try {
            val root = Files.createDirectory(stage.resolve("project"))
            ProjectArchive.extract(ParcelFileDescriptor.AutoCloseInputStream(sources), root)
            work(stage, root)
        } finally {
            stage.toFile().deleteRecursively()
        }
    }


}

/** Each record carries a compiler stage, bounded diagnostic bytes, or the final length-prefixed artifact. */
internal class BuildOutput(private val pipe: ParcelFileDescriptor, private val diagnostics: OutputStream? = null) {
    private val output = DataOutputStream(object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            var sent = 0
            while (sent < len) sent += Os.write(pipe.fileDescriptor, b, off + sent, len - sent)
        }
    }.buffered(65536))
    private val poll = StructPollfd().apply { fd = pipe.fileDescriptor; events = 0 }
    private val deadline = SystemClock.elapsedRealtime() + 600000
    private var logged = 0L

    fun run(stage: Int, tools: CompilerTools, command: List<String>, directory: Path, scratch: Path,
            environment: Map<String, String> = emptyMap()) {
        diagnostics?.write((when (stage) {
            IRunner.LOCALIZATIONS -> "gen_l10n"
            IRunner.FRONTEND -> "frontend"
            IRunner.SNAPSHOT -> "gen_snapshot"
            else -> "pub"
        } + " (runner)\n").toByteArray())
        output.writeByte(stage)
        output.flush()
        val log = scratch.resolve("tool.log").toFile()
        val started = SystemClock.elapsedRealtime()
        val process = tools.builder(command, directory.toFile(), environment).redirectOutput(log).start()
        try {
            Log.i("RunnerCompiler", "started stage=$stage tool=${File(command.first()).name}")
            RandomAccessFile(log, "r").use { reader ->
                val buffer = ByteArray(8192)
                do {
                    val exited = process.waitFor(200, TimeUnit.MILLISECONDS)
                    if (Os.poll(arrayOf(poll), 0) > 0 || SystemClock.elapsedRealtime() >= deadline)
                        throw IOException("Compiler request ended")
                    while (reader.filePointer < reader.length()) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        logged += count
                        if (logged > IRunner.MAX_LOG_BYTES) throw IOException("Compiler log too large")
                        if (diagnostics != null) {
                            diagnostics.write(buffer, 0, count)
                            continue
                        }
                        output.writeByte(IRunner.LOG_BYTES)
                        output.writeInt(count)
                        output.write(buffer, 0, count)
                        output.flush()
                    }
                } while (!exited)
            }
            if (process.exitValue() != 0) throw IOException("Compiler stage $stage exit=${process.exitValue()}")
        } finally {
            val message = "stage=$stage tool=${File(command.first()).name} elapsedMs=${SystemClock.elapsedRealtime()-started}"
            Log.i("RunnerCompiler", message)
            if (process.isAlive) process.destroyForcibly()
            diagnostics?.write((message + "\n").toByteArray())
        }
    }

    fun finished() { diagnostics?.write("exit=0\n".toByteArray()) }

    fun acknowledge() {
        output.writeByte(IRunner.ARTIFACT)
        output.writeInt(1)
        output.writeByte(1)
        output.flush()
    }

    fun historyFailure(storageFull: Boolean) {
        output.writeByte(if (storageFull) IRunner.STORAGE_FULL else IRunner.INVALID_HISTORY)
        output.flush()
    }

    fun artifact(file: Path, kind: Int = IRunner.ARTIFACT, limit: Int = IRunner.MAX_AOT_BYTES) {
        val size = Files.size(file)
        if (size !in 1L..limit.toLong()) throw IOException("Invalid compiler output size")
        output.writeByte(kind)
        output.writeInt(size.toInt())
        Files.newInputStream(file).use { it.copyTo(output, 65536) }
        output.flush()
    }
}
