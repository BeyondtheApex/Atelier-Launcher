package dev.atelier.launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import org.json.JSONObject

/** Display metadata for the management catalog. Source and package contents remain in the runner. */
object DraftSummary {
    fun describe(root: Path): JSONObject {
        val manifest = WorkspaceManifest.read(root)
        val source = JSONObject(String(Files.readAllBytes(root.resolve("launcher.json")), Charsets.UTF_8))
        var bytes = 0L
        var files = 0L
        val lib = root.resolve("lib")
        SharedSources.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach {
                bytes += Files.size(it)
                if (it.startsWith(lib)) files++
            }
        }
        val packages = JSONObject()
        WorkspaceFiles.bytes(root.resolve(ProjectPackageLock.STATE))?.let {
            val locked = JSONObject(WorkspaceFiles.decode(it)).getJSONObject("shared")
            for (name in locked.keys()) packages.put(name, locked.getJSONObject(name).getString("version"))
        }
        return JSONObject().put("name", manifest.name).put("entry", manifest.entry).put("targets", manifest.targets)
            .put(WorkspaceManifest.DATA_FORMAT, manifest.dataFormat).put("files", files).put("bytes", bytes)
            .put("allowOtherWallpapers", source.optBoolean("allowOtherWallpapers", true))
            .put("standaloneWallpaper", source.optBoolean("standaloneWallpaper", true))
            .put("wallpaperSupport", OutputTargets.wallpaperSupport(source))
            .putOpt("dataSchemaId", source.optString("dataSchemaId").takeIf { it.isNotBlank() })
            .put("packages", packages).putOpt("themeName", manifest.themeName)
    }
}
