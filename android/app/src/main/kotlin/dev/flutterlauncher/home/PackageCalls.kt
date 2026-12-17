package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONException
import java.io.IOException
import java.nio.file.Files

/** The host binds the project identity for every workspace operation. */
internal object PackageCalls {
    @JvmStatic fun invoke(context: Context, project: String, call: ProjectOperation): Any? {
        val library = LocalPackages(context)
        fun field(name: String): String = requireNotNull(call.argument(name))
        return try {
            when (call.method) {
                "packages.list" -> library.list().map { HostOperations.value(it.info()) }
                "packages.inspect" -> HostOperations.value(library.inspect(field("name"), field("version")).info())
                "packages.checkout" -> DraftTransfer.invoke(context, project, call)["path"] as String
                "packages.publishLocal" -> DraftTransfer.invoke(context, project, call)
                "packages.usage" -> usage(context, field("name"), call.argument("version"))
                "packages.add", "packages.remove", "packages.update", "packages.resolve" ->
                    PackageResolution.forProject(context, project, call.method, call.argument("name"), call.argument("constraint"),
                        call.argument<Boolean>("preview") == true, call.argument("expectedPlan"))
                else -> throw HostError("unsupported", "未知包操作")
            }
        } catch (error: IOException) {
            throw HostError("package_io", error.message)
        } catch (error: JSONException) {
            throw HostError("invalid_package", "包元数据无效：" + error.message)
        }
    }

    fun link(context: Context, project: String, name: String, create: Boolean, version: String? = null): Map<String, Any> {
        DartPackageSpec.name(name)
        if (create) {
            val fields = mutableMapOf("name" to name)
            if (version != null) fields["version"] = DartPackageSpec.version(version)
            DraftTransfer(context, project).metadata("packages.createShared", fields)
        }
        try {
            PackageResolution.forProject(context, project, "packages.link", name, null, false, null)
        } catch (failure: Exception) {
            val code = when (failure) {
                is HostError -> failure.code
                is IOException -> "package_io"
                else -> "invalid_package"
            }
            val reason = if (create) "已创建共享包 $name，链接失败，可修复后重试链接：" else ""
            throw HostError(code, reason + failure.message.orEmpty(), (failure as? HostError)?.details)
        }
        return mapOf("name" to name, "path" to "packages/$name", "linked" to true)
    }

    fun lockedVersions(project: ShellProjects.Project): Map<String, String> {
        project.catalog?.getJSONObject("packages")?.let { pins -> return pins.keys().asSequence().associateWith(pins::getString) }
        val path = project.directory().toPath().resolve(PackageResolution.STATE)
        if (!Files.isRegularFile(path)) return emptyMap()
        val shared = OfflinePub.json(path).getJSONObject("shared")
        return shared.keys().asSequence().associateWith { shared.getJSONObject(it).getString("version") }
    }

    @JvmStatic fun usage(context: Context, requestedName: String, version: String?): List<Map<String, String>> {
        val name = DartPackageSpec.name(requestedName)
        version?.let(DartPackageSpec::version)
        return ShellProjects(context).list().mapNotNull { project ->
            val found = lockedVersions(project)[name] ?: return@mapNotNull null
            if (version != null && version != found) return@mapNotNull null
            mapOf("project" to project.id(), "title" to project.name(), "version" to found)
        }
    }
}
