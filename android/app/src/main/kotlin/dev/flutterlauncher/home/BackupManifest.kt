package dev.flutterlauncher.home

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal object BackupManifest {
    const val MANIFEST = "backup.json"
    const val PROFILES = "profiles.jsonl"
    const val PROJECT = "development/project.zip"
    const val HISTORY = "development/history.zip"
    const val CURRENT = 3
    private const val OLD_PROJECT = "project.zip"
    private const val MIB = 1024L * 1024
    const val MAX_BYTES = 2048 * MIB

    private val objectName = Regex("(?:wallpapers|assets)/[0-9a-f]{64}")
    private val databaseName = Regex("""databases/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.sqlite""")
    private val sha256 = Regex("[0-9a-f]{64}")

    @JvmStatic @Throws(JSONException::class)
    fun describe(meta: JSONObject): Map<String, Any?> = buildMap {
        for (key in listOf("format", "id", "name", "mode", "createdMs", "profiles", "widgets", "values",
                "photos", "missingPhotos", "locked")) put(key, HostOperations.value(meta.get(key)))
        put("contents", meta.optString("contents", "formal-and-development"))
        put("assets", meta.optInt("assets", 0))
        put("databases", meta.optInt("databases", 0))
    }

    @JvmStatic @Throws(IOException::class)
    fun limit(name: String): Long = when {
        name == PROJECT || name == OLD_PROJECT || name == HISTORY -> dev.flutterlauncher.contract.IRunner.MAX_PROJECT_ZIP_BYTES.toLong()
        name == PROFILES -> 128 * MIB
        name == MANIFEST -> 4 * MIB
        objectName.matches(name) -> 100 * MIB
        databaseName.matches(name) -> MAX_BYTES
        else -> throw IOException("备份含有未知条目：$name")
    }

    @JvmStatic @Throws(JSONException::class, IOException::class)
    fun projectMember(meta: JSONObject): String? = when (meta.getInt("format")) {
        1, 2 -> OLD_PROJECT
        CURRENT -> when (meta.getString("contents")) {
            "formal-and-development" -> PROJECT
            "builtin-formal" -> null
            else -> throw IOException("备份的数据范围无效")
        }
        else -> throw IOException("不支持的备份格式")
    }

    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun members(meta: JSONObject): Set<String> {
        val workspace = projectMember(meta)
        val hashes = meta.getJSONObject("files")
        if (!hashes.has(PROFILES) || hashes.has(MANIFEST) || workspace != null && !hashes.has(workspace))
            throw IOException("备份文件清单无效")
        val names = sortedSetOf(MANIFEST)
        for (name in hashes.keys()) {
            limit(name)
            if (name == HISTORY && (workspace != PROJECT || meta.getString("mode") != "personal"))
                throw IOException("此备份范围不能包含工作区历史")
            if ((name == PROJECT || name == OLD_PROJECT) && name != workspace)
                throw IOException("备份含有未声明的开发材料")
            if (meta.getInt("format") == 1 && (name.startsWith("assets/") || name.startsWith("databases/")))
                throw IOException("旧格式含有未知条目")
            val digest = hashes.getString(name)
            if (!sha256.matches(digest) || objectName.matches(name) && !name.endsWith("/$digest"))
                throw IOException("备份中的摘要无效")
            names.add(name)
        }
        return names
    }

    @JvmStatic @Throws(IOException::class)
    fun checkLimits(point: Path, hashes: JSONObject) {
        var total = Files.size(point.resolve(MANIFEST))
        if (total > limit(MANIFEST)) throw IOException("备份清单超过大小限制")
        for (name in hashes.keys()) {
            val size = Files.size(point.resolve(name))
            if (size > limit(name)) throw IOException("备份条目超过大小限制：$name")
            total += size
            if (total > MAX_BYTES) throw IOException("备份超过 2 GiB")
        }
    }

    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun verify(dir: Path) {
        val meta = OfflinePub.json(dir.resolve(MANIFEST))
        val names = members(meta)
        val count = Files.walk(dir).use { paths -> paths.filter { Files.isRegularFile(it) }.count() }
        if (count != names.size.toLong()) throw IOException("备份条目与清单不符")
        val hashes = meta.getJSONObject("files")
        for (name in hashes.keys()) {
            if (hash(dir.resolve(name)) != hashes.getString(name)) throw IOException("备份内容校验失败：$name")
        }
    }

    @JvmStatic @Throws(IOException::class)
    fun hash(path: Path): String = BuildManifest.digest(path)

    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun checkCounts(meta: JSONObject, rows: BackupProfiles.Summary, missingPhotos: Int) {
        if (meta.getInt("profiles") != rows.profiles || meta.getInt("widgets") != rows.widgets ||
            meta.getInt("values") != rows.values || meta.getInt("photos") != rows.photos.size - missingPhotos ||
            meta.optInt("assets", 0) != rows.assets.size || meta.optInt("databases", 0) != rows.databases.size)
            throw IOException("备份清单中的数量与配置记录不一致")
    }
}
