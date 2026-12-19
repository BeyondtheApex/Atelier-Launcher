package dev.flutterlauncher.runner

import android.content.Context
import android.os.ParcelFileDescriptor
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.home.HostError
import dev.flutterlauncher.home.WorkspaceFiles
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import dev.flutterlauncher.home.ProjectArchive
import dev.flutterlauncher.home.DartPackageSpec
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal class BuiltinSources(private val context: Context) {
    /** Return only the solver-selected packages from the SDK paired with this runner. */
    fun exportPackages(names: Array<String>, reply: ParcelFileDescriptor) {
        require(names.size in 1..512)
        val selected = names.map(DartPackageSpec::name).toSet()
        val found = mutableSetOf<String>()
        val stage = Files.createTempFile(context.cacheDir.toPath(), "sdk-sources-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(stage).buffered()).use { output ->
                output.setLevel(1)
                ZipInputStream(context.assets.open("default-project.zip").buffered()).use { input ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val parts = entry.name.split('/', limit = 3)
                        if (parts.size != 3 || parts[0] != "vendor" || parts[1] !in selected) continue
                        if (parts[2] == "pubspec.yaml") found.add(parts[1])
                        output.putNextEntry(ZipEntry(parts[1] + "/" + parts[2]))
                        input.copyTo(output, 65536)
                        output.closeEntry()
                    }
                }
            }
            if (found != selected) throw IOException("运行器缺少已选 SDK 包")
            BuildOutput(reply).artifact(stage)
        } finally { Files.deleteIfExists(stage) }
    }

    fun installSdkSources(project: WorkspaceFiles, packages: Map<*, *>) {
        if (packages.isEmpty()) return
        val sdk = workspace()
        for ((key, value) in packages) {
            val name = DartPackageSpec.name(key as String)
            val relative = value as String
            val metadata = project.resolve(relative, false)
            require(relative.startsWith(".launcher/") && metadata.endsWith("vendor/$name"))
            val source = sdk.resolve("vendor/$name", false)
            for (file in listOf("pubspec.yaml", "launcher.json")) {
                if (!WorkspaceFiles.bytes(source.resolve(file)).contentEquals(WorkspaceFiles.bytes(metadata.resolve(file))))
                    throw IOException("内置包元数据已改变：$name")
            }
            val destination = metadata.resolve("source")
            val stage = Files.createTempDirectory(context.cacheDir.toPath(), "sdk-copy-")
            try {
                Files.walk(source).use { paths -> paths.forEach { item ->
                    val target = stage.resolve(source.relativize(item))
                    if (Files.isDirectory(item, NOFOLLOW_LINKS)) Files.createDirectories(target)
                    else Files.copy(item, target)
                } }
                Files.move(stage, destination, ATOMIC_MOVE)
            } finally { dev.flutterlauncher.home.SharedSources.deleteTree(stage) }
        }
    }

    internal fun workspace(): WorkspaceFiles = synchronized(DevelopmentCache) {
        val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val cache = context.cacheDir.toPath()
        val root = cache.resolve("builtin-source-$stamp")
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) {
            val stage = Files.createTempDirectory(cache, ".builtin-")
            try {
                context.assets.open("default-project.zip").use { ProjectArchive.extract(it, stage) }
                Files.move(stage, root, ATOMIC_MOVE)
            } finally {
                if (Files.exists(stage)) dev.flutterlauncher.home.SharedSources.deleteTree(stage)
            }
        }
        WorkspaceFiles(root.toRealPath()).also { SharedDartPackages(context, it).sync() }
    }

    fun write(operation: Int, path: String, after: String, query: String, limit: Int, revisions: Boolean,
              reply: ParcelFileDescriptor) {
        val body = try {
            if (limit !in 1..200 || path.length > 1024 || after.length > 1024 || query.length > 1024)
                throw HostError("invalid_argument", "Invalid source request")
            val files = workspace()
            val value = when (operation) {
                IRunner.READ -> files.read(path)
                IRunner.LIST -> files.list(path, after, limit, revisions)
                IRunner.SEARCH -> files.search(path, query, after, limit)
                else -> throw HostError("unsupported", "Unknown source operation")
            }
            JSONObject().put("value", JSONObject(value))
        } catch (error: Exception) {
            JSONObject().put("error", HostError.from(error).code)
        }
        ParcelFileDescriptor.AutoCloseOutputStream(reply).bufferedWriter().use { it.write(body.toString()) }
    }
}
