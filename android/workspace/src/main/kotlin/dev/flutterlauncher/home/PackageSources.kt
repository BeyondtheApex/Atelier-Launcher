package dev.flutterlauncher.home

import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

/** Copies only portable source files when publishing or checking out a local Dart package. */
object PackageSources {
    const val MAX_BYTES = 256L * 1024 * 1024
    const val MAX_ENTRIES = 30000
    val generated = setOf(".dart_tool", "build", ".git", ".launcher")

    @JvmStatic fun describe(source: Path): JSONObject {
        val spec = DartPackageSpec(source, true)
        return JSONObject().put("name", spec.name).put("version", spec.version)
            .put("digest", ProjectPackageLock.digest(source))
            .put("dependencies", JSONObject(DartPackageSpec.mapping(spec.fields["dependencies"])))
            .put("environment", JSONObject(DartPackageSpec.mapping(spec.fields["environment"])))
            .put("capabilities", JSONArray(spec.capabilities())).put("nativeRequirement", spec.nativeRequirement())
    }

    fun unpack(input: InputStream, destination: Path) {
        ProjectArchive.extract(input, destination, MAX_ENTRIES, MAX_BYTES)
        if (!Files.isRegularFile(destination.resolve("pubspec.yaml"))) {
            val wrapper = Files.newDirectoryStream(destination).use { it.singleOrNull() }
            if (wrapper != null && Files.isDirectory(wrapper, NOFOLLOW_LINKS)) {
                val unwrapped = Files.move(wrapper, destination.resolveSibling("unwrapped"))
                Files.delete(destination)
                Files.move(unwrapped, destination)
            }
        }
        for (name in generated) {
            val path = destination.resolve(name).toFile()
            if (path.exists() && !path.deleteRecursively()) throw IOException("无法清理包的生成目录")
        }
    }

    @JvmStatic @Throws(IOException::class)
    fun copy(root: Path, destination: Path) {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw IOException("包目录不存在")
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            var bytes = 0L
            var entries = 0

            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir.parent == root && dir.fileName.toString() in generated) return FileVisitResult.SKIP_SUBTREE
                if (++entries > MAX_ENTRIES) throw IOException("包条目数过多")
                Files.createDirectories(destination.resolve(root.relativize(dir)))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) throw IOException("包包含链接或特殊文件")
                bytes += attrs.size()
                if (++entries > MAX_ENTRIES || bytes > MAX_BYTES) throw IOException("包超过大小或条目限制")
                Files.copy(file, destination.resolve(root.relativize(file)))
                return FileVisitResult.CONTINUE
            }
        })
    }
}
