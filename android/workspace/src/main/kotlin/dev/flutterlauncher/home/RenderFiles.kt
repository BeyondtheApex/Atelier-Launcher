package dev.flutterlauncher.home

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

object RenderFiles {
    private val coverExtensions = setOf("png", "jpg", "jpeg", "webp", "mp4", "webm", "m4v")

    private fun isCover(name: String) = !name.startsWith(".") && '/' !in name && '\\' !in name &&
        name.substringAfterLast('.', "").lowercase() in coverExtensions

    fun path(root: Path, name: String): Path {
        if (name.startsWith("cover/")) {
            require(isCover(name.removePrefix("cover/")))
            val file = WorkspaceFiles(root).resolve(name, false)
            require(Files.isRegularFile(file, NOFOLLOW_LINKS))
            return file
        }
        require('/' !in name && (name.endsWith(".png") || name.endsWith(".mp4")))
        val dir = if (name.endsWith(".png")) "images" else "videos"
        val file = WorkspaceFiles(root).resolve("renders/$dir/$name", false)
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        return file
    }

    fun delete(root: Path, name: String, modified: Long, bytes: Long) {
        require('/' !in name)
        val file = path(root, name)
        val current = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!current.isRegularFile || current.lastModifiedTime().toMillis() != modified || current.size() != bytes)
            throw HostError("revision_conflict", "录制文件已更改，请刷新后重试")
        Files.delete(file)
    }

    fun list(root: Path, covers: Boolean = false): JSONObject {
        val rows = JSONArray()
        val folders = if (covers) listOf("cover" to "") else listOf("renders/images" to ".png", "renders/videos" to ".mp4")
        for ((folder, suffix) in folders) {
            val dir = WorkspaceFiles(root).resolve(folder, false)
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
            Files.newDirectoryStream(dir).use { files ->
                for (file in files) {
                    val name = file.fileName.toString()
                    if (covers && !isCover(name) || !name.endsWith(suffix)) continue
                    val attr = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
                        catch (_: java.nio.file.NoSuchFileException) { continue }
                    if (attr.isRegularFile) rows.put(JSONObject().put("name", if (covers) "cover/$name" else name).put("bytes", attr.size())
                        .put("modified", attr.lastModifiedTime().toMillis()))
                }
            }
        }
        return JSONObject().put("items", rows)
    }
}
