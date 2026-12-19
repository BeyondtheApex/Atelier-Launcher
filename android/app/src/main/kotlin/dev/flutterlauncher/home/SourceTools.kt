package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONObject

internal object SourceTools {
    val names = listOf("packages.shared", "packages.createShared", "packages.addShared")

    fun allowed(name: String, access: String, builtin: Boolean): Boolean = when (name) {
        "packages.shared" -> access == "read" || access == "edit"
        "packages.createShared" -> access == "edit"
        "packages.addShared" -> access == "edit" && !builtin
        else -> false
    }

    fun describe(name: String): Map<String, Any> {
        val string = mapOf("type" to "string")
        val fields = when (name) {
            "packages.shared" -> emptyMap()
            "packages.createShared" -> mapOf("name" to string, "version" to string,
                "files" to mapOf("type" to "object", "additionalProperties" to string))
            else -> mapOf("name" to string)
        }
        val description = when (name) {
            "packages.shared" -> "List device source packages, YAML use and user-approved edit links."
            "packages.createShared" -> "Create a new source package. Optional files maps relative paths to full text including pubspec.yaml and lib/. Optional version seeds from a local release. Grants no edit access."
            else -> "Add an existing device source package as a path dependency and resolve offline. Grants no edit access."
        }
        return mapOf("description" to description, "parameters" to mapOf("type" to "object",
            "properties" to fields, "required" to fields.keys.take(1), "additionalProperties" to false),
            "modelOutput" to "source")
    }

    fun invoke(app: Context, project: String, name: String, args: JSONObject): Any? {
        require(name in names)
        if (name == "packages.addShared") {
            if (project == ProfileStore.BUILTIN) throw HostError("read_only", "内置项目依赖只读")
            return PackageResolution.forProject(app, project, name, DartPackageSpec.name(args.getString("name")), null, false, null)
        }
        val fields = mutableMapOf<String, Any>()
        if (name == "packages.createShared") {
            fields["name"] = DartPackageSpec.name(args.getString("name"))
            if (args.has("version")) fields["version"] = DartPackageSpec.version(args.getString("version"))
            if (args.has("files")) fields["files"] = args.getJSONObject("files")
        }
        return HostOperations.value(DraftTransfer(app, project).metadata(name, fields))
    }
}
