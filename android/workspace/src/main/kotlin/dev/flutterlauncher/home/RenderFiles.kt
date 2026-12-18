package dev.flutterlauncher.home

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

object RenderFiles {
    fun path(root: Path, name: String): Path {
        require('/' !in name && (name.endsWith(".png") || name.endsWith(".mp4")))
        val dir = if (name.endsWith(".png")) "images" else "videos"
        val file = WorkspaceFiles(root).resolve("renders/$dir/$name", false)
        require(Files.isRegularFile(file, NOFOLLOW_LINKS))
        return file
    }

    fun list(root: Path): JSONObject {
        val rows = JSONArray()
        for ((folder, suffix) in listOf("images" to ".png", "videos" to ".mp4")) {
            val dir = WorkspaceFiles(root).resolve("renders/$folder", false)
            if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) continue
            Files.newDirectoryStream(dir).use { files ->
                for (file in files) {
                    val name = file.fileName.toString()
                    if (!name.endsWith(suffix)) continue
                    val attr = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
                        catch (_: java.nio.file.NoSuchFileException) { continue }
                    if (attr.isRegularFile) rows.put(JSONObject().put("name", name).put("bytes", attr.size())
                        .put("modified", attr.lastModifiedTime().toMillis()))
                }
            }
        }
        return JSONObject().put("items", rows)
    }
}
