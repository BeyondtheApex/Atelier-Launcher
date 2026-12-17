package dev.flutterlauncher.runner

import android.content.Context
import dev.flutterlauncher.home.WorkspaceAssets
import io.flutter.plugin.common.StandardMessageCodec
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object FlutterAssetBundle {
    fun build(context: Context, root: Path, destination: Path) {
        val assets = WorkspaceAssets(root.toRealPath(), root.resolve(".dart_tool/package_config.json"))
        ZipOutputStream(Files.newOutputStream(destination).buffered()).use { zip ->
            zip.setLevel(1)
            fun entry(name: String, write: () -> Unit) {
                zip.putNextEntry(ZipEntry("assets/flutter_assets/$name"))
                write()
                zip.closeEntry()
            }
            for ((key, file) in assets.files) entry(key) { Files.copy(file, zip) }
            if (assets.material) {
                val key = "fonts/MaterialIcons-Regular.otf"
                entry(key) { context.assets.open("shell-fonts/materialicons-regular.otf").use { it.copyTo(zip) } }
                assets.fonts.put(JSONObject().put("family", "MaterialIcons")
                    .put("fonts", JSONArray().put(JSONObject().put("asset", key))))
            }
            entry("AssetManifest.bin") {
                val message = requireNotNull(StandardMessageCodec.INSTANCE.encodeMessage(assets.manifest))
                message.flip()
                zip.write(ByteArray(message.remaining()).also { message.get(it) })
            }
            entry("FontManifest.json") { zip.write(assets.fonts.toString().toByteArray()) }
        }
    }
}
