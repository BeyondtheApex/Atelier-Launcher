package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Path

internal object DataFormat {
    const val KEY = WorkspaceManifest.DATA_FORMAT
    const val ORIGINAL = WorkspaceManifest.ORIGINAL_FORMAT

    @JvmStatic @Throws(IOException::class)
    fun read(document: JSONObject): Int = WorkspaceManifest.dataFormat(document)

    private fun readFile(path: Path, error: String): Int = try {
        read(OfflinePub.json(path))
    } catch (invalid: JSONException) {
        throw IOException(error, invalid)
    }

    @JvmStatic @Throws(IOException::class)
    fun project(root: Path): Int = WorkspaceManifest.read(root).dataFormat

    @JvmStatic @Throws(IOException::class)
    fun built(context: Context, project: String, build: String?): Int {
        if (project == ProfileStore.BUILTIN) return ORIGINAL
        val directory = ProjectCompiler(context).build(project, build ?: throw IOException("缺少构建标识")).receipt.parent
        return readFile(directory.resolve(BuildManifest.NAME), "产物数据版本无效")
    }

    @JvmStatic @Throws(IOException::class)
    fun formal(context: Context, project: String, build: String): Int {
        if (project == ProfileStore.BUILTIN) return ORIGINAL
        val directory = FormalBuilds.directory(context, project, build)
        return readFile(directory.resolve(BuildManifest.NAME), "产物数据版本无效")
    }
}
