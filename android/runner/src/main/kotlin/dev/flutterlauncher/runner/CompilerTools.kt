package dev.flutterlauncher.runner

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.zip.ZipInputStream

class CompilerTools private constructor(private val directory: Path, private val nativeLibs: File) {
    private val x64 = File(nativeLibs, "libqemu_x64host.so").isFile

    private fun refreshAliases() {
        val libs = Files.createDirectories(directory.resolve("lib"))
        val aliases = JSONObject(Files.readAllBytes(directory.resolve("aliases.json")).toString(Charsets.UTF_8))
        for (name in aliases.keys()) {
            val alias = libs.resolve(name)
            val target = nativeLibs.toPath().resolve(aliases.getString(name))
            if (Files.isSymbolicLink(alias) && Files.readSymbolicLink(alias) == target) continue
            val pending = libs.resolve("$name.new")
            Files.deleteIfExists(pending)
            Files.createSymbolicLink(pending, target)
            Files.move(pending, alias, ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }

    private fun command(binary: String) = mutableListOf(
        File(nativeLibs, if (x64) "libqemu_x64host.so" else "libqemux64.so").toString(),
        directory.resolve("amd64/ld-linux-x86-64.so.2").toString(),
        "--library-path", directory.resolve("amd64").toString(), directory.resolve(binary).toString())

    fun snapshot(kernel: Path, artifact: Path): List<String> =
        (if (x64) command("android-x64/gen_snapshot")
         else listOf(File(nativeLibs, "libdart_gen_snapshot.so").path)) +
            listOf("--snapshot_kind=app-aot-elf", "--elf=$artifact", kernel.toString())

    fun pub(context: Context): MutableList<String> {
        val sdk = directory.resolve("pub-v1")
        synchronized(CompilerTools::class.java) {
            FileChannel.open(directory.resolve("pub-install.lock"), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    if (!Files.isDirectory(sdk)) {
                        val stage = Files.createTempDirectory(directory, ".pub-")
                        try {
                            val bin = stage.resolve("bin")
                            val snapshots = Files.createDirectories(bin.resolve("snapshots"))
                            ZipInputStream(context.assets.open("offline-pub.zip").buffered()).use { zip ->
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    val target = when (entry.name) {
                                        "dartdev.snapshot" -> snapshots.resolve("dartdev_aot.dart.snapshot")
                                        "LICENSE", "NOTICES.md", "version" -> stage.resolve(entry.name)
                                        else -> throw IOException("无效的内置 Pub 工具")
                                    }
                                    Files.copy(zip, target)
                                }
                            }
                            Files.createSymbolicLink(bin.resolve("dartaotruntime"), directory.resolve("x64/dartaotruntime"))
                            Files.move(stage, sdk, ATOMIC_MOVE)
                        } finally { stage.toFile().deleteRecursively() }
                    }
                }
            }
        }
        return command("pub-v1/bin/dartaotruntime").apply {
            add(sdk.resolve("bin/snapshots/dartdev_aot.dart.snapshot").toString())
            add("pub")
        }
    }

    fun localizations() = command("x64/dartaotruntime").apply { add(directory.resolve("gen_l10n.snapshot").toString()) }

    fun scriptCommands(root: Path, entry: Path, scratch: Path, arguments: List<String>): List<List<String>> {
        val kernel = scratch.resolve("script.dill").toString()
        val program = scratch.resolve("script.so").toString()
        return listOf(
            command("x64/dartaotruntime") + listOf("--old_gen_heap_size=256", directory.resolve("dart-cli/gen_kernel_aot.dart.snapshot").toString(),
                "--aot", "--platform", directory.resolve("dart-cli/vm_platform_product.dill").toString(),
                "--packages", root.resolve(".dart_tool/package_config.json").toString(), "--output", kernel, entry.toString()),
            command("dart-cli/gen_snapshot") + listOf("--snapshot_kind=app-aot-elf", "--elf=$program", kernel),
            command("x64/dartaotruntime") + listOf("--old_gen_heap_size=256", program) + arguments)
    }

    private fun frontendCommand(): MutableList<String> {
        if (!x64) return mutableListOf(File(nativeLibs, "libdart_preview_runtime.so").path,
            File(nativeLibs, "libdart_preview_frontend.so").path)
        return command("x64/dartaotruntime").apply { add(directory.resolve("x64/frontend_server_aot.dart.snapshot").toString()) }
    }

    fun frontend(release: Boolean, packages: Path, work: Path, portable: Boolean = false) = frontendCommand().apply {
        add("-Dlauncher.hosted=true")
        add("--sdk-root")
        add(directory.resolve(if (release) "flutter_patched_sdk_product" else "flutter_patched_sdk").toString() + "/")
        val config = if (portable) "org-dartlang-preview:///sources/.dart_tool/package_config.json" else packages.toString()
        addAll(listOf("--target=flutter", "--packages=$config", "--no-print-incremental-dependencies"))
        if (portable) addAll(listOf("--filesystem-root", work.toString(), "--filesystem-scheme", "org-dartlang-preview"))
        val graph = JSONObject(String(Files.readAllBytes(packages), Charsets.UTF_8)).getJSONArray("packages")
        val registrants = (0 until graph.length()).map { graph.getJSONObject(it).getString("name") }
            .mapNotNull { name -> dev.flutterlauncher.home.bundledAndroidPlugins[name]?.takeIf { it.dartClass != null }?.let { name to it } }
        if (registrants.isNotEmpty()) {
            val source = work.resolve("dart_plugin_registrant.dart")
            val code = buildString {
                for ((name, plugin) in registrants) appendLine("import 'package:$name/${plugin.dartFile}' as $name;")
                appendLine("@pragma('vm:entry-point') class _PluginRegistrant {")
                appendLine("@pragma('vm:entry-point') static void register() {")
                for ((name, plugin) in registrants) appendLine("  $name.${plugin.dartClass}.registerWith();")
                appendLine("}}")
            }
            Files.write(source, code.toByteArray())
            val uri = if (portable) "org-dartlang-preview:///dart_plugin_registrant.dart" else source.toUri().toASCIIString()
            addAll(listOf("--source", uri, "--source", "package:flutter/src/dart_plugin_registrant.dart",
                "-Dflutter.dart_plugin_registrant=$uri"))
        }
    }

    fun builder(command: List<String>, work: File, environment: Map<String, String> = emptyMap()): ProcessBuilder =
        ProcessBuilder(command).directory(work).redirectErrorStream(true).apply {
            environment()["LD_LIBRARY_PATH"] = "$nativeLibs:" + directory.resolve("lib")
            environment().putAll(environment)
        }

    @JvmOverloads @Throws(IOException::class)
    fun start(command: List<String>, work: File, environment: Map<String, String> = emptyMap()): Process =
        builder(command, work, environment).start()

    companion object {
        @JvmStatic @Synchronized @JvmOverloads @Throws(IOException::class)
        fun prepare(context: Context, compilerId: String, localizationId: String, unpacking: Runnable? = null): CompilerTools {
            val root = Files.createDirectories(context.noBackupFilesDir.toPath().resolve("compiler"))
            val dir = root.resolve("3.50.1-$compilerId-$localizationId")
            val tools = CompilerTools(dir, File(context.applicationInfo.nativeLibraryDir))
            FileChannel.open(root.resolve("install.lock"), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    val ready = dir.resolve("ready-v2")
                    if (!Files.exists(ready)) {
                        unpacking?.run()
                        Files.createDirectories(dir)
                        ZipInputStream(context.assets.open("compiler-3.50.1.zip").buffered()).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                if (entry.isDirectory) continue
                                val file = dir.resolve(entry.name).normalize()
                                if (!file.startsWith(dir)) throw IOException("Invalid compiler archive")
                                Files.createDirectories(file.parent)
                                Files.copy(zip, file, REPLACE_EXISTING)
                                if ((entry.name.startsWith("amd64/") || entry.name.startsWith("x64/") ||
                                        entry.name.endsWith("/gen_snapshot")) && !file.toFile().setExecutable(true, true))
                                    throw IOException("Cannot prepare $file")
                                if (!file.toFile().setReadOnly()) throw IOException("Cannot protect $file")
                            }
                        }
                        Files.createFile(ready)
                    }
                    tools.refreshAliases()
                }
            }
            return tools
        }
    }
}
