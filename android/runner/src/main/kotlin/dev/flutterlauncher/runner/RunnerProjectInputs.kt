package dev.flutterlauncher.runner

import android.content.Context
import dev.flutterlauncher.home.ProjectNativeDependencies
import dev.flutterlauncher.home.WorkspaceManifest
import org.json.JSONArray
import java.nio.file.Path

internal object RunnerProjectInputs {
    fun inspect(context: Context, root: Path): WorkspaceManifest {
        val manifest = WorkspaceManifest.read(root)
        dev.flutterlauncher.home.OutputTargets.validate(root.resolve(manifest.entry), manifest.targets)
        ProjectNativeDependencies.requireCompatible(issues(context, root, manifest.name))
        return manifest
    }

    fun issues(context: Context, root: Path, name: String): List<Map<String, Any>> {
        val registry = context.assets.open("registry.json").bufferedReader().use { JSONArray(it.readText()) }
        val plugins = (0 until registry.length()).associate { index ->
            val row = registry.getJSONObject(index)
            row.getString("name") to ProjectNativeDependencies.Plugin(row.getString("version"), row.getString("sha256"))
        }
        return ProjectNativeDependencies(dev.flutterlauncher.home.bundledAndroidPlugins + plugins).inspect(root, name)
    }
}
