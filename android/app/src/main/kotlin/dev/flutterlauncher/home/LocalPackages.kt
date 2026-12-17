package dev.flutterlauncher.home

import android.content.Context
import android.net.Uri
import dev.flutterlauncher.contract.IRunner
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Management adapter. The runner owns installed versions. Solver inputs live only for the current solve. */
internal class LocalPackages(private val context: Context) {
    data class Release(private val name: String, private val version: String, private val digest: String,
                       private val source: Path?, private val info: JSONObject) {
        fun name() = name
        fun version() = version
        fun digest() = digest
        fun source(): Path = requireNotNull(source)
        fun hasSource() = source != null
        fun info() = info
    }

    private fun metadata(op: Int, name: String = "", version: String = "", archive: Path? = null): String {
        val reply = Files.createTempFile(context.cacheDir.toPath(), "package-data-", ".json")
        try {
            RunnerBuildClient.packageRequest(context, op, name, version, archive, reply)
            return resultValue(reply)
        } finally { Files.deleteIfExists(reply) }
    }

    @Throws(IOException::class, JSONException::class)
    fun list(): List<Release> {
        val array = JSONArray(metadata(IRunner.PACKAGE_LIST))
        return (0 until array.length()).map { release(array.getJSONObject(it)) }
    }

    @Throws(IOException::class, JSONException::class)
    fun inspect(name: String, version: String): Release =
        release(JSONObject(metadata(IRunner.PACKAGE_INFO, name, version))).also {
            if (it.name() != name || it.version() != version) throw IOException("包身份不匹配")
        }

    @Throws(IOException::class, JSONException::class)
    fun fetchSelected(item: Release, scratch: Path): Release {
        if (item.hasSource()) return item
        val destination = Files.createDirectories(scratch.resolve("releases").resolve(item.name()).resolve(item.version()))
        export(item, destination)
        val spec = DartPackageSpec(destination, true)
        val info = item.info()
        if (spec.name != item.name() || spec.version != item.version() ||
            listOf("dependencies", "environment").any { key ->
                HostOperations.value(info.getJSONObject(key)) != DartPackageSpec.mapping(spec.fields[key])
            }) throw HostError("integrity_error", "解析元数据与已选择的源码不符")
        return release(info, destination)
    }

    private fun export(item: Release, directory: Path) {
        val transfer = Files.createTempFile(context.cacheDir.toPath(), "package-source-", ".zip")
        try {
            RunnerBuildClient.packageRequest(context, IRunner.PACKAGE_EXPORT, item.name(), item.version(), null, transfer)
            Files.newInputStream(transfer).use { PackageSources.unpack(it, directory) }
            if (ProjectPackageLock.digest(directory) != item.digest()) throw HostError("integrity_error", "库内源码摘要不匹配")
        } finally { Files.deleteIfExists(transfer) }
    }

    @Throws(IOException::class, JSONException::class)
    fun importZip(uri: Uri): Release {
        val reply = Files.createTempFile(context.cacheDir.toPath(), "package-data-", ".json")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法打开包归档")
            input.use { RunnerBuildClient.importPackage(context, it, reply) }
            return release(JSONObject(resultValue(reply)))
        } finally { Files.deleteIfExists(reply) }
    }

    private fun resultValue(reply: Path): String {
        val result = JSONObject(Files.readAllBytes(reply).toString(Charsets.UTF_8))
        if (result.has("error")) throw HostError(result.getString("error"), result.optString("message"))
        return result.getString("value")
    }

    @Throws(IOException::class)
    fun restoreProject(root: Path) {
        val lock = root.resolve(ProjectPackageLock.STATE)
        if (!Files.isRegularFile(lock)) return
        val shared = OfflinePub.json(lock).getJSONObject("shared")
        if (shared.length() == 0) return
        val transfer = Files.createTempFile(context.cacheDir.toPath(), "locked-packages-", ".zip")
        try {
            val mirrors = root.resolve(".launcher/packages")
            Files.newOutputStream(transfer).use { output ->
                ProjectArchive.write(root, output) { it == lock || it.startsWith(mirrors) }
            }
            val restored = JSONObject(metadata(IRunner.PACKAGE_RESTORE_LOCK, archive = transfer))
            if (restored.getInt("verified") != shared.length()) throw IOException("锁定包恢复数量不符")
        } finally { Files.deleteIfExists(transfer) }
    }

    companion object {
        private fun release(info: JSONObject, source: Path? = null): Release {
            val name = DartPackageSpec.name(info.getString("name"))
            val version = DartPackageSpec.version(info.getString("version"))
            val digest = info.getString("digest")
            if (!digest.matches(Regex("[0-9a-f]{64}"))) throw IOException("包摘要无效")
            return Release(name, version, digest, source, info)
        }

        @JvmStatic @Throws(IOException::class, JSONException::class)
        fun describeSource(source: Path) = release(PackageSources.describe(source), source)
    }
}
