package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.ZipInputStream

/** Resolves sources in private staging before the user reviews the effective declarations. */
internal object SourceProjectImport {
    private const val HOST_SDK = "packages/launcher_sdk"

    @JvmStatic @Throws(IOException::class)
    fun resolve(context: Context, root: Path) {
        val scratch = Files.createTempDirectory(ProjectWorkspace.projects(context), ".import-")
        try {
            val base = if (Files.exists(root.resolve(PackageResolution.STATE))) null else bundledBase(context, root, scratch)
            PackageResolution(context, ProjectWorkspace(root, scratch), base).run("packages.resolve", null, null, false, null)
        } catch (invalid: JSONException) { throw IOException("无法读取离线依赖元数据", invalid) }
        finally { ShellProjects.removeTree(scratch) }
    }

    private fun bundledBase(context: Context, root: Path, scratch: Path): JSONObject {
        val parent = Files.createDirectories(root.resolve(".launcher"))
        val bundled = parent.resolve("bundled").let { if (Files.exists(it)) Files.createTempDirectory(parent, "bundled-") else Files.createDirectory(it) }
        val installSdk = !Files.exists(root.resolve(HOST_SDK))
        val config = scratch.resolve("catalog.json")
        val lock = scratch.resolve("catalog.lock")
        ZipInputStream(RunnerAssets.CATALOG.open(context).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val dest = when {
                    entry.name == PackageResolution.GRAPH -> config
                    entry.name == "pubspec.lock" -> lock
                    entry.name.startsWith("vendor/") -> bundled.resolve(entry.name)
                    installSdk && entry.name.startsWith("$HOST_SDK/") -> root.resolve(entry.name)
                    else -> continue
                }
                Files.createDirectories(dest.parent)
                Files.copy(zip, dest)
            }
        }
        val candidates = JSONArray()
        val entries = OfflinePub.json(config).getJSONArray("packages")
        for (index in 0 until entries.length()) {
            val pkg = entries.getJSONObject(index)
            val uri = pkg.getString("rootUri")
            if (uri.startsWith("../vendor/")) {
                pkg.put("rootUri", "../" + root.relativize(bundled) + "/" + uri.removePrefix("../"))
                pkg.put("bundledEngine", ProjectRevision.ENGINE)
            } else if (installSdk && uri == "../$HOST_SDK/") pkg.put("hostSdk", true)
            else continue
            candidates.put(pkg)
        }
        return JSONObject().put("graph", JSONObject().put("packages", candidates))
            .put("lock", JSONObject(DartPackageSpec.readYaml(lock)))
    }

    @JvmStatic @Throws(IOException::class)
    fun materialize(context: Context, selected: Map<String, Path>) {
        if (selected.isEmpty()) return
        val hashes = context.assets.open("sdk-package-digests.json").bufferedReader().use { JSONObject(it.readText()) }
        val scratch = Files.createTempDirectory(ProjectWorkspace.projects(context), ".import-")
        try {
            val archive = scratch.resolve("selected.zip")
            RunnerBuildClient.exportSdkPackages(context, selected.keys, archive)
            val sources = Files.createDirectory(scratch.resolve("packages"))
            Files.newInputStream(archive).use { ProjectArchive.extract(it, sources) }
            val received = Files.newDirectoryStream(sources).use { paths -> paths.map { it.fileName.toString() }.toSet() }
            if (received != selected.keys) throw IOException("已交付的 SDK 包与解析结果不符")
            for ((name, metadata) in selected) {
                val staged = sources.resolve(DartPackageSpec.name(name))
                if (ProjectPackageLock.digest(staged) != hashes.getString(name))
                    throw IOException("内置 SDK 包内容与配对版本不同：$name")
                for (file in listOf("pubspec.yaml", "launcher.json")) {
                    if (!WorkspaceFiles.bytes(staged.resolve(file)).contentEquals(WorkspaceFiles.bytes(metadata.resolve(file))))
                        throw IOException("内置包元数据与项目中的候选版本不同：$name")
                }
                if (!Files.isDirectory(staged.resolve("lib"))) throw IOException("内置包缺少源码：$name")
            }
            for ((name, metadata) in selected) Files.move(sources.resolve(name), metadata.resolve("source"), ATOMIC_MOVE)
        } finally { ShellProjects.removeTree(scratch) }
    }
}
