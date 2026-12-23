package dev.atelier.launcher

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import org.json.JSONException
import org.json.JSONObject

data class WorkspaceManifest(val name: String, val entry: String, val dataFormat: Int, val targets: JSONObject,
    val themeName: String? = null) {
    companion object {
        fun themeName(doc: JSONObject): String? =
            (doc.opt("themeName") as? String)?.trim()?.takeIf { it.length in 1..128 && it.none(Char::isISOControl) }

        const val DATA_FORMAT = "dataFormatVersion"
        const val ORIGINAL_FORMAT = 1

        @JvmStatic @Throws(IOException::class)
        fun dataFormat(document: JSONObject): Int {
            if (!document.has(DATA_FORMAT)) return ORIGINAL_FORMAT
            val version = document.opt(DATA_FORMAT)
            if (version !is Int || version < 1) throw IOException("dataFormatVersion 必须是正整数")
            return version
        }

        @JvmStatic @Throws(IOException::class)
        fun read(directory: Path): WorkspaceManifest {
            val files = WorkspaceFiles(directory)
            val manifest = files.resolve("launcher.json", false)
            if (!Files.isRegularFile(manifest, NOFOLLOW_LINKS) || Files.size(manifest) > 128 * 1024)
                throw IOException("项目清单缺失或过大")
            try {
                val doc = JSONObject(WorkspaceFiles.decode(Files.readAllBytes(manifest)))
                if (doc.getInt("formatVersion") != 1) throw IOException("项目格式版本不兼容")
                val name = doc.getString("name").trim()
                val declared = doc.getString("entry")
                val relative = directory.fileSystem.getPath(declared).normalize().toString()
                if (declared.startsWith('/') || '\\' in declared) throw IOException("项目内路径无效")
                val entry = files.resolve(relative, false)
                if (name.isEmpty() || !relative.endsWith(".dart") || !Files.isRegularFile(entry, NOFOLLOW_LINKS) ||
                    !Files.isRegularFile(files.resolve("pubspec.yaml", false), NOFOLLOW_LINKS))
                    throw IOException("缺少有效的项目名称或入口")
                OutputTargets.wallpaperSupport(doc)
                return WorkspaceManifest(name, relative, dataFormat(doc), OutputTargets.read(doc), themeName(doc))
            } catch (invalid: JSONException) {
                throw IOException("项目清单无效", invalid)
            } catch (invalid: HostError) {
                throw IOException("项目内路径无效", invalid)
            }
        }
    }
}
