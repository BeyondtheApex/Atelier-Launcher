package dev.flutterlauncher.runner

import android.content.*
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IExperimentRenderer
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class RenderExperiment(private val context: Context, private val id: String, private val slot: Int,
    private val processChanged: () -> Unit, private val output: (java.io.InputStream, String) -> Unit) : Closeable {
    private val connection = CompletableFuture<IExperimentRenderer>()
    private val bound = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            connection.complete(IExperimentRenderer.Stub.asInterface(binder))
        }
        override fun onServiceDisconnected(name: ComponentName) { ended.complete(Unit) }
        override fun onBindingDied(name: ComponentName) { ended.complete(Unit) }
    }
    val ended = CompletableFuture<Unit>()
    @Volatile var rendererPid = 0
        private set
    @Volatile var compilerPid = 0
        private set
    private var registered = false
    @Volatile private var process: Process? = null
    private lateinit var frontend: ResidentFrontend.Frontend
    private lateinit var entry: Path
    private lateinit var work: Path
    private val compileLock = Any()

    fun compile(tools: CompilerTools, root: Path, main: Path, scratch: Path) {
        entry = main
        work = scratch
        val args = tools.frontend(false, root.resolve(".dart_tool/package_config.json"), scratch)
        args.addAll(listOf("--incremental", "--enable-asserts", "--output-dill=" + scratch.resolve("frontend.dill")))
        val command = listOf("/system/bin/sh", "-c", "echo \$\$; exec \"\$@\"", "frontend") + args
        val child = synchronized(this) {
            check(!ended.isDone)
            tools.start(command, scratch.toFile()).also { process = it }
        }
        val input = child.inputStream.bufferedReader()
        compilerPid = input.readLine().toInt()
        processChanged()
        // Flutter and desktop-style Dart code share the same private working directory and streams.
        val bootstrap = scratch.resolve("experiment_main.dart")
        val entryUri = Uri.fromFile(main.toFile()).toString().replace("$", "%24").replace("'", "%27")
        val project = scratch.resolve("project")
        val bridge = if (Files.isRegularFile(root.resolve("packages/launcher_sdk/lib/src/launcher_automation.dart"))) {
            "package:launcher_sdk/src/launcher_automation.dart"
        } else {
            context.assets.open("launcher_automation.dart").use { Files.copy(it, scratch.resolve("launcher_automation.dart")) }
            "launcher_automation.dart"
        }
        Files.write(bootstrap, """
            import '$bridge';
            import 'package:flutter/widgets.dart';
            import 'dart:async';
            import 'dart:io';
            import '$entryUri' as program;
            Future<void> main(List<String> arguments) async {
              Directory.current = '$project';
              await runZoned(() async {
                WidgetsFlutterBinding.ensureInitialized();
                LauncherAutomation().install();
                final Function entry = program.main;
                final result = Function.apply(entry, entry is Function(List<String>) ? [arguments] : []);
                if (result is Future) await result;
              }, zoneSpecification: ZoneSpecification(print: (_, __, ___, line) => stdout.writeln(line)));
            }
        """.trimIndent().toByteArray())
        frontend = ResidentFrontend.Frontend(scratch, Uri.fromFile(bootstrap.toFile()).toString(), input, child.outputStream.bufferedWriter())
        frontend.send("compile " + frontend.entryUri)
        Files.copy(frontend.kernel(), scratch.resolve("initial.dill"))
        frontend.decide(true)
        FlutterAssetBundle.build(context, root, scratch.resolve("assets.apk"))
    }

    fun launch(arguments: List<String>) {
        synchronized(this) {
            check(!ended.isDone)
            val component = Intent().setClassName(context, context.packageName + ".ExperimentSlots\$Slot$slot")
            registered = context.bindService(component, bound, Context.BIND_AUTO_CREATE)
            check(registered)
        }
        val peer = connection.get(10, TimeUnit.SECONDS)
        fun pipe(stream: String): ParcelFileDescriptor {
            val (source, sink) = ParcelFileDescriptor.createPipe()
            kotlin.concurrent.thread(name = "dart-render-$stream", isDaemon = true) {
                try { ParcelFileDescriptor.AutoCloseInputStream(source).use { output(it, stream) } }
                catch (_: java.io.IOException) { }
            }
            return sink
        }
        rendererPid = pipe("stdout").use { stdout ->
            pipe("stderr").use { stderr -> peer.launch(id, arguments.toTypedArray(), stdout, stderr) }
        }
        processChanged()
        val deadline = android.os.SystemClock.elapsedRealtime() + 30000
        while (!peer.ready()) {
            check(!ended.isDone && android.os.SystemClock.elapsedRealtime() < deadline) { "first_frame_timeout" }
            Thread.sleep(60)
        }
    }

    fun pssKb() = runCatching { connection.getNow(null).pssKb() }.getOrDefault(-1L)

    fun capture(): ParcelFileDescriptor = connection.getNow(null).capture()
    fun frame(request: String): ParcelFileDescriptor = synchronized(compileLock) { connection.getNow(null).frame(request) }

    fun reload(bytes: ByteArray): String = synchronized(compileLock) {
        check(!ended.isDone)
        Files.write(entry, bytes)
        val boundary = UUID.randomUUID().toString()
        frontend.send("recompile " + frontend.entryUri + " " + boundary + "\n" + Uri.fromFile(entry.toFile()) + "\n" + boundary)
        val kernel = try { frontend.kernel() } catch (failure: Exception) {
            frontend.decide(false)
            throw IllegalStateException(failure.message.orEmpty().take(2048))
        }
        Files.copy(kernel, work.resolve("delta.dill"), REPLACE_EXISTING)
        val result = try { org.json.JSONObject(connection.getNow(null).applyDelta()) }
        catch (e: Exception) { close(); throw e }
        val accepted = result.optBoolean("success")
        frontend.decide(accepted)
        check(accepted) { result.toString().take(2048) }
        return@synchronized "reloaded"
    }

    @Synchronized override fun close() {
        ended.complete(Unit)
        process?.destroyForcibly()
        compilerPid = 0
        runCatching { connection.getNow(null)?.shutdown() }
        if (registered) { context.unbindService(bound); registered = false }
        rendererPid = 0
        context.cacheDir.resolve("experiment-$id.sock").delete()
    }
}
