package dev.flutterlauncher.runner.checks

import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import dev.flutterlauncher.contract.ResidentWire
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.ProjectWorkspace
import dev.flutterlauncher.runner.ResidentFrontend
import dev.flutterlauncher.runner.PreviewKernelCache
import dev.flutterlauncher.runner.RunnerDrafts
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Run with am instrument -e checkJitStartup true on an otherwise idle test runner. */
internal fun checkJitStartup(app: Context, report: Bundle, frameInputs: File? = null) {
    checkKernelEviction(app, report)
    val foreground = android.content.Intent().setClassName(app.packageName, "android.app.Activity")
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    if (foreground.resolveActivity(app.packageManager) != null) app.startActivity(foreground)
    val id = UUID.randomUUID().toString()
    val generation = UUID.randomUUID().toString()
    val project = ProjectWorkspace.projects(app).resolve(id).toFile()
    val source = project.resolve(generation)
    val state = app.noBackupFilesDir.resolve("changes/$id")
    val slot = app.noBackupFilesDir.resolve("jit-sessions/0")
    check(slot.listFiles().isNullOrEmpty()) { "End slot 0 before measuring" }
    try {
        check(source.mkdirs() && state.mkdirs())
        app.assets.open("default-project.zip").use { ProjectArchive.extract(it, source.toPath()) }
        state.resolve("source-generation").writeText(generation)
        val main = source.resolve("lib/main.dart")
        if (frameInputs != null) main.writeText("""
            import 'package:flutter/widgets.dart';
            void main() => runApp(const Preview());
            class Preview extends StatelessWidget {
              const Preview({super.key});
              @override Widget build(BuildContext context) => const ColoredBox(color: Color(0xff234bc7));
            }
        """.trimIndent())
        var original = ""
        for (round in if (frameInputs == null) listOf("miss", "hit", "edit") else listOf("miss", "hit")) {
            if (round == "edit") main.appendText("\nconst jitBenchChange = 42;\n")
            val start = SystemClock.elapsedRealtime()
            val frozen = RunnerDrafts(app).buildInputs(id, "bench".toByteArray(), "l10n", true)
            frozen.declarations.close()
            val capture = SystemClock.elapsedRealtime()
            android.util.Log.i("JitBenchmark", "$round snapshot: ${capture - start} ms")
            report.putLong(round + "CaptureMs", capture - start)
            val session = UUID.randomUUID().toString()
            val channel = ParcelFileDescriptor.createReliableSocketPair()
            val run = FutureTask {
                channel[1].use { server -> frozen.archive.use {
                    ResidentFrontend(app, 0, id, session, frozen.revision.toHexString(), frozen.entry).run(it, server)
                } }
            }
            Thread(run, "benchmark-resident").start()
            channel[0].use { client ->
                DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(client.dup()).buffered()).use { input ->
                    val lines = mutableListOf<String>()
                    var event = input.read()
                    while (event == ResidentWire.LOG) {
                        lines += ResidentWire.readMessage(input)
                        event = input.read()
                    }
                    check(event == ResidentWire.ACK) { "Initial event $event: $lines" }
                    val ready = SystemClock.elapsedRealtime()
                    android.util.Log.i("JitBenchmark", "$round ready: ${ready - start} ms, $lines")
                    report.putLong(round + "ResidentMs", ready - capture)
                    report.putLong(round + "ReadyMs", ready - start)
                    report.putString(round + "Log", lines.joinToString("\n"))
                    check(lines.any { it.contains(if (round == "hit") "cache hit" else "cache miss") })
                    val work = slot.resolve(id)
                    check(work.resolve("assets.apk").length() > 0 && work.resolve("session").readText() == session)
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(work.resolve("initial.dill").readBytes()).toHexString()
                    if (round == "miss") original = digest else check((digest == original) == (round == "hit"))
                    if (round == "hit") {
                        val edit = (if (frameInputs != null) main.readText().replace("0xff234bc7", "0xff16aa49")
                            else main.readText() + "\nconst benchReload = 1;\n").toByteArray()
                        DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(client.dup()).buffered()).use { out ->
                            val reload = SystemClock.elapsedRealtime()
                            out.writeByte(ResidentWire.WINDOW_DELTA)
                            out.writeInt(1)
                            out.writeUTF("lib/main.dart")
                            out.writeInt(edit.size)
                            out.write(edit)
                            out.flush()
                            check(input.read() == ResidentWire.ACK && work.resolve("delta.dill").length() > 0)
                            out.writeByte(ResidentWire.ACCEPT)
                            out.flush()
                            check(input.read() == ResidentWire.ACK)
                            report.putLong("firstReloadMs", SystemClock.elapsedRealtime() - reload)
                            frameInputs?.let { dir ->
                                check(dir.mkdirs())
                                for (name in listOf("initial.dill", "assets.apk", "delta.dill"))
                                    work.resolve(name).copyTo(dir.resolve(name))
                            }
                        }
                    }
                }
            }
            run.get(60, TimeUnit.SECONDS)
        }
    } finally {
        project.deleteRecursively()
        state.deleteRecursively()
        dev.flutterlauncher.runner.FrozenInputs.forget(app, id)
        app.cacheDir.resolve("jit-kernels/$id").deleteRecursively()
    }
}

private fun checkKernelEviction(app: Context, report: Bundle) {
    val scratch = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "kernel-check-").toFile()
    try {
        val context = object : android.content.ContextWrapper(app) {
            override fun getCacheDir() = scratch
        }
        val project = UUID.randomUUID().toString()
        val work = scratch.resolve("work").apply { mkdir() }
        val kernels = scratch.resolve("jit-kernels").apply { mkdir() }
        val archive = kernels.resolve("last-input.zip").apply { writeText("keep") }
        val old = kernels.resolve("$project/0-0").apply { mkdirs() }
        fun cache(index: Int, slot: Int = 0) =
            PreviewKernelCache(context, project, slot, index.toString(16).padStart(64, '0'))
        fun save(index: Int, slot: Int = 0) {
            work.resolve("initial.dill").writeText("kernel-$index")
            work.resolve("assets.apk").writeText("assets-$index")
            cache(index, slot).save(work.toPath(), "graph")
        }
        save(0, 1)
        for (index in 1..12) save(index)
        check(!old.exists() && archive.readText() == "keep")
        check(kernels.walk().count { it.name == "initial.dill" } == 3)
        check(!cache(1).restore(work.toPath()))
        check(cache(12).restore(work.toPath()) && work.resolve("initial.dill").readText() == "kernel-12")
        check(cache(0, 1).restore(work.toPath()))
        // A sparse file exercises the global limit without allocating half a gigabyte of test data.
        val large = kernels.walk().single { it.name == "assets.apk" && it.parentFile!!.name.endsWith("0000") }
        java.io.RandomAccessFile(large, "rw").use { it.setLength(512L * 1024 * 1024) }
        save(13)
        check(!large.exists() && cache(13).restore(work.toPath()))
        report.putBoolean("kernelEviction", true)
    } finally { scratch.deleteRecursively() }
}
