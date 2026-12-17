package dev.flutterlauncher.home

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import org.json.JSONException
import org.json.JSONObject

internal class ProjectSdkDependency(private val rootValue: DartPackageSpec, private val sdkValue: DartPackageSpec, private val declarationValue: Map<String, Any?>) {
    fun declaration() = declarationValue
    @Throws(IOException::class, JSONException::class) fun stage(pub: OfflinePub) {
        pub.candidate(sdkValue.root, "hosted", sdkValue.version, null, null)
        for ((path, source) in pub.sources) {
            if (!path.startsWith(pub.project)) continue
            val metadataPath = path.resolve("pubspec.yaml")
            val metadata = OfflinePub.json(metadataPath)
            val deps = metadata.optJSONObject("dependencies")
            val dependency = deps?.optJSONObject(NAME)
            if (dependency != null && dependency.has("path") && source.source.resolve(dependency.getString("path")).toRealPath() == sdkValue.root) {
                deps.put(NAME, dependency.optString("version", "any")); OfflinePub.writeManifest(metadataPath, metadata)
            }
        }
        val fields = JSONObject(rootValue.fields)
        fields.getJSONObject("dependencies").put(NAME, declarationValue["version"] ?: "any")
        OfflinePub.writeManifest(pub.project.resolve("pubspec.yaml"), fields)
    }
    @Throws(IOException::class) fun restoreManifest(pub: OfflinePub) { Files.copy(rootValue.root.resolve("pubspec.yaml"), pub.project.resolve("pubspec.yaml"), StandardCopyOption.REPLACE_EXISTING) }
    companion object {
        const val NAME = "launcher_sdk"
        @JvmStatic @Throws(IOException::class) fun find(project: Path, overrides: Map<String, Any?>, editedPackage: String?): ProjectSdkDependency? {
            if (NAME == editedPackage || DartPackageSpec.mapping(overrides["dependency_overrides"]).containsKey(NAME)) return null
            val root = DartPackageSpec(project, false)
            if (DartPackageSpec.mapping(root.fields["dependency_overrides"]).containsKey(NAME)) return null
            val value = DartPackageSpec.mapping(root.fields["dependencies"])[NAME]
            if (value !is Map<*, *>) return null
            val declaration = DartPackageSpec.mapping(value)
            val relative = declaration["path"] as? String ?: return null
            return ProjectSdkDependency(root, DartPackageSpec(project.resolve(relative).toRealPath(), false), declaration)
        }
    }
}
