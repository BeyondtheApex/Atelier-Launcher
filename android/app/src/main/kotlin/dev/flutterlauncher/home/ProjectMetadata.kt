package dev.flutterlauncher.home

import android.content.Context
import java.io.IOException
import java.util.UUID

internal object ProjectMetadata {
    fun publishedNames(context: Context): Map<String, String> = ProfileStore(context).use { store ->
        val names = linkedMapOf<String, String>()
        for (slot in listOf("active", "previous")) {
            val version = DesktopDeployment.get(store.readableDatabase, slot) ?: continue
            val project = version.project()
            if (project == ProfileStore.BUILTIN || project in names) continue
            val profile = store.forProject(project).find { it.id() == version.profile() }
            names[project] = profile?.displayName(context) ?: project
        }
        names
    }

    @JvmStatic @Throws(IOException::class) fun summary(context: Context, id: String): Map<String, Any> = if (ProfileStore.BUILTIN == id) mapOf("id" to id, "name" to "内置竖屏桌面", "entry" to "lib/main.dart", "builtin" to true) else summary(ShellProjects(context).get(id))
    @JvmStatic fun summary(item: ShellProjects.Project): Map<String, Any> = mapOf("id" to item.id(), "name" to item.name(), "entry" to item.entry(), "builtin" to false)
    @JvmStatic @Throws(IOException::class) fun describe(context: Context, id: String): MutableMap<String, Any> {
        if (ProfileStore.BUILTIN == id) return LinkedHashMap(summary(context, id)).apply { put("capabilities", ShellCapabilities.builtin(context).sources()); put("builds", emptyList<String>()) }
        val project = ShellProjects(context).get(id)
        val info = LinkedHashMap(summary(project))
        info["capabilities"] = DraftTransfer(context, id).capabilities().sources()
        info["builds"] = ProjectCompiler(context).compatibleBuilds(project).use { rows -> rows.map { it.id() }.iterator().asSequence().toList() }
        return info
    }
    @JvmStatic @Throws(IOException::class) fun inspectArchive(context: Context, uri: android.net.Uri): Map<String, Any> {
        val projects = ShellProjects(context); val temporary = UUID.randomUUID().toString()
        return try { val item = projects.stageDocument(temporary, uri); val config = ProjectCompiler.packageConfig(item); val dependencies = DartPackageSpec.mapping(DartPackageSpec(item.directory().toPath(), false).fields["dependencies"]).keys; mapOf("name" to item.name(), "entry" to item.entry(), "dependencies" to ArrayList(dependencies), "capabilities" to item.capabilities(config).sources()) }
        finally { projects.discardReview(temporary) }
    }
}
