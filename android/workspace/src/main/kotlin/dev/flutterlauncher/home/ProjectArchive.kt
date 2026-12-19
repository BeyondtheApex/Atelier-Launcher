package dev.flutterlauncher.home

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.function.Predicate
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Project and compiler archives are extracted into new private staging directories. */
object ProjectArchive {
    private const val MAX_FILES = 50000
    private const val MAX_BYTES = 512L * 1024 * 1024

    @JvmStatic @Throws(IOException::class)
    fun projectRoot(staging: Path): Path {
        if (Files.isRegularFile(staging.resolve("launcher.json"), NOFOLLOW_LINKS)) return staging
        Files.newDirectoryStream(staging).use { children ->
            val single = children.singleOrNull()
            if (single != null && Files.isDirectory(single, NOFOLLOW_LINKS)) return single
        }
        return staging
    }

    /** Preserve the full input (including empty directories) before dependency resolution. */
    fun writeImportedTree(root: Path, output: OutputStream) {
        ZipOutputStream(output.buffered()).use { zip ->
            Files.walk(root).use { paths ->
                paths.filter { it != root }.forEach { path ->
                    val directory = Files.isDirectory(path, NOFOLLOW_LINKS)
                    if (directory && Files.newDirectoryStream(path).use { it.iterator().hasNext() }) return@forEach
                    if (!directory && !Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("项目含有无效文件")
                    val name = root.relativize(path).toString().replace(File.separatorChar, '/')
                    zip.putNextEntry(ZipEntry(if (directory) "$name/" else name))
                    if (!directory) Files.copy(path, zip)
                    zip.closeEntry()
                }
            }
        }
    }

    @JvmStatic @Throws(IOException::class)
    fun extract(input: InputStream, directory: Path) = extract(input, directory, MAX_FILES, MAX_BYTES)

    @JvmStatic @Throws(IOException::class)
    fun extract(input: InputStream, directory: Path, maxEntries: Int, maxBytes: Long) {
        val files = WorkspaceFiles(directory)
        ZipInputStream(input.buffered()).use { zip ->
            var entries = 0
            var total = 0L
            val buffer = ByteArray(65536)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > maxEntries) throw IOException("归档文件数超过限制")
                val name = entry.name.removePrefix("./").removeSuffix("/")
                if (entry.isDirectory && name.isEmpty() && entry.name == "./") continue
                val path = files.resolve(name, false)
                if (entry.isDirectory) {
                    if (zip.read() != -1) throw IOException("无效的目录条目")
                    Files.createDirectories(path)
                    continue
                }
                Files.createDirectories(path.parent)
                Files.newOutputStream(path, CREATE_NEW).use { output ->
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) throw IOException("解压空间超过 ${maxBytes / 1024 / 1024} MiB")
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
    }

    @JvmStatic @Throws(IOException::class)
    fun write(directory: Path, output: OutputStream, include: Predicate<Path>) = write(directory, output, include, false)

    fun write(directory: Path, output: OutputStream, include: Predicate<Path>, fast: Boolean, requested: String? = null) {
        val lock = ProjectPackageLock(directory)
        ZipOutputStream(output.buffered()).use { zip ->
            if (fast) zip.setLevel(java.util.zip.Deflater.BEST_SPEED)
            SharedSources.inputs(directory, requested).use { paths ->
                paths.filter { lock.includes(it.logical) && include.test(it.logical) && Files.isRegularFile(it.source, NOFOLLOW_LINKS) }
                    .sorted(compareBy { it.logical }).forEach { (logical, file) ->
                        val name = directory.relativize(logical).toString().replace(File.separatorChar, '/')
                        zip.putNextEntry(ZipEntry(name))
                        Files.copy(file, zip)
                        zip.closeEntry()
                    }
            }
        }
    }
}
