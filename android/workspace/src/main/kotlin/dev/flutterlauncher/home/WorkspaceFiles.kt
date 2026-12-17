package dev.flutterlauncher.home

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

class WorkspaceFiles(@JvmField val root: Path) {
    fun resolve(name: String, allowRoot: Boolean): Path {
        if (allowRoot && name.isEmpty()) return root
        if (name.length > 1024 || '\\' in name || name.any { it.code < 32 }) throw invalidPath()
        var path = root
        for (part in name.split('/')) {
            if (part.isEmpty() || part == "." || part == ".." ||
                Files.exists(path, NOFOLLOW_LINKS) && !SharedSources.directory(root, path)) throw invalidPath()
            path = path.resolve(part)
            if (Files.isSymbolicLink(path) && !SharedSources.managed(root, path)) throw invalidPath()
        }
        return path
    }

    @Throws(IOException::class)
    fun read(name: String): Map<String, Any?> {
        return readResult(name, bytes(resolve(name, false)))
    }

    private fun children(directory: Path): List<Path> {
        if (!SharedSources.directory(root, directory)) throw HostError("not_directory", "此项目目录不存在")
        return Files.newDirectoryStream(directory).use { entries ->
            entries.filter { SharedSources.directory(root, it) || Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .sortedBy { it.fileName.toString() }
        }
    }

    @Throws(IOException::class)
    fun list(directory: String, after: String, limit: Int, revisions: Boolean): Map<String, Any?> {
        val items = mutableListOf<Map<String, Any>>()
        for (entry in children(resolve(directory, true))) {
            val name = root.relativize(entry).toString()
            if (name <= after) continue
            if (items.size == limit) return page(items, items.last()["path"] as String)
            val folder = SharedSources.directory(root, entry)
            val item = mutableMapOf<String, Any>("path" to name, "type" to if (folder) "directory" else "file")
            if (!folder) {
                val size = Files.size(entry)
                item["bytes"] = size
                if (revisions && size <= MAX_BYTES) item["revision"] = revision(bytes(entry))
            }
            items.add(item)
        }
        return page(items, null)
    }

    @Throws(IOException::class)
    fun search(directory: String, query: String, after: String, limit: Int): Map<String, Any?> {
        if (query.isEmpty() || query.length > 1024) throw HostError("invalid_argument", "请提供要查找的字串")
        val cursor = resolve(after, true)
        val start = resolve(directory, true)
        // Sort by individual path components to keep traversal and resume order identical.
        fun remaining(path: Path): Sequence<Path> = sequence {
            if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                if (comparePaths(path, cursor) > 0) yield(path)
            } else {
                for (child in children(path)) {
                    if (cursor.startsWith(child) || comparePaths(child, cursor) > 0) yieldAll(remaining(child))
                }
            }
        }
        val matches = mutableListOf<Map<String, Any>>()
        var scanned = 0L
        var visited = 0
        var last: String? = null
        for (entry in remaining(start)) {
            if (visited >= 128 || scanned >= 8L * 1024 * 1024 || matches.size >= limit) return page(matches, last)
            visited++
            last = root.relativize(entry).toString()
            val size = Files.size(entry)
            if (size > MAX_BYTES) continue
            scanned += size
            val content = bytes(entry) ?: continue
            val text = try { decode(content) } catch (e: HostError) {
                if (e.code == "invalid_text") continue else throw e
            }
            val offset = text.indexOf(query)
            if (offset < 0 || '\u0000' in text) continue
            var hits = 1
            var hit = text.indexOf(query, offset + query.length)
            while (hit >= 0) {
                hits++
                hit = text.indexOf(query, hit + query.length)
            }
            matches.add(mapOf("path" to last, "line" to 1 + text.take(offset).count { it == '\n' },
                "matchCount" to hits, "revision" to revision(content),
                "excerpt" to text.substring(maxOf(0, offset - 60), minOf(text.length, offset + 180))))
        }
        return page(matches, null)
    }

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        const val ABSENT = "absent"

        fun readResult(name: String, content: ByteArray?): Map<String, Any?> =
            mapOf("path" to name, "revision" to revision(content), "text" to content?.let(::decode))

        private fun invalidPath() = HostError("invalid_scope", "请使用工作副本内的相对路径")

        private fun comparePaths(a: Path, b: Path): Int {
            for (i in 0 until minOf(a.nameCount, b.nameCount)) {
                val result = a.getName(i).toString().compareTo(b.getName(i).toString())
                if (result != 0) return result
            }
            return a.nameCount.compareTo(b.nameCount)
        }

        @JvmStatic @Throws(IOException::class)
        fun bytes(file: Path): ByteArray? {
            if (Files.notExists(file, NOFOLLOW_LINKS)) return null
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw invalidPath()
            if (Files.size(file) > MAX_BYTES) throw HostError("too_large", "文本文件超过 4 MiB")
            return Files.readAllBytes(file)
        }

        @JvmStatic fun decode(bytes: ByteArray): String = try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            throw HostError("invalid_text", "文件包含无效的 UTF-8")
        }

        @JvmStatic fun revision(bytes: ByteArray?): String = if (bytes == null) ABSENT
            else MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

        @JvmStatic fun page(items: List<*>, next: String?): Map<String, Any?> = mapOf("items" to items, "next" to next)
    }
}
