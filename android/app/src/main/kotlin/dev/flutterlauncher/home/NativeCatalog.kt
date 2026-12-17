package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONArray
import java.io.IOException

internal object NativeCatalog {
    const val VERSION = 1
    private var entries: List<Map<String, Any>>? = null
    @JvmField val DEPENDENCIES = ProjectNativeDependencies(bundledAndroidPlugins + GeneratedLinkedPlugins.ALL.associate { spec ->
        spec.name to ProjectNativeDependencies.Plugin(spec.version, spec.digest)
    })

    @JvmStatic @Synchronized fun list(context: Context): List<Map<String, Any>> {
        entries?.let { return it }
        val dart = context.assets.open("dart-catalog.json").bufferedReader().use { JSONArray(it.readText()) }
        val rows = buildList {
            for (index in 0 until dart.length()) {
                @Suppress("UNCHECKED_CAST")
                val row = HostOperations.value(dart.getJSONObject(index)) as Map<String, Any>
                add(if (row["name"] in bundledAndroidPlugins) row + ("kind" to "linkedPlugin") else row)
            }
            val sdk = firstOrNull { it["name"] == "launcher_sdk" }?.get("version") as? String
                ?: throw IOException("内置目录缺少 launcher_sdk 版本")
            for (spec in GeneratedLinkedPlugins.ALL) {
                add(module(spec.name, spec.version, spec.version, "linkedPlugin", spec.implementation,
                    "package:${spec.name}/${spec.entry.removePrefix("lib/")}", listOf("plugin-notices/${spec.name}/LICENSE"),
                    spec.methods.values.sorted(), spec.permissions))
            }
            add(module("launcher.storage.sqlite", "3.54.1", sdk, "hostApi", "ScopedDatabases",
                "package:launcher_sdk/launcher_sdk.dart", listOf("sqlite-notice.txt"),
                listOf("storage.openDatabase", "storage.query", "storage.transaction", "storage.closeDatabase"), emptyList()))
        }
        entries = rows
        return rows
    }

    private fun module(name: String, version: String, dartVersion: String, kind: String, implementation: String,
                       importUri: String, licenses: List<String>, operations: List<String>, permissions: List<String>) =
        mapOf("name" to name, "version" to version, "kind" to kind, "importUri" to importUri,
            "implementation" to implementation, "androidVersion" to version, "dartInterfaceVersion" to dartVersion,
            "permissions" to permissions, "capabilities" to operations, "minAndroid" to 26, "engine" to ProjectRevision.ENGINE,
            "modes" to listOf("jit", "aot"), "abis" to listOf("x86_64", "arm64-v8a"),
            "licenses" to licenses, "catalogVersion" to VERSION)

    @JvmStatic fun inspect(context: Context, name: String): Map<String, Any> =
        list(context).firstOrNull { it["name"] == name } ?: throw HostError("package_missing", "此 APK 没有内置 $name")

    @JvmStatic fun check(context: Context, project: String): Map<String, Any> {
        val issues = if (project == ProfileStore.BUILTIN) emptyList<Any>() else
            HostOperations.value(DraftTransfer(context, project).metadata("project.nativeIssues").getJSONArray("issues")) as List<*>
        return mapOf("compatible" to issues.isEmpty(), "catalogVersion" to VERSION, "issues" to issues)
    }

    fun linked(release: LocalPackages.Release): Boolean = LinkedPlugins.find(release.name())?.let {
        it.version == release.version() && it.digest == release.digest()
    } == true
}
