package dev.atelier.launcher

import android.content.Context

/** Operations that use the caller's project and do not retain a Flutter Activity. */
internal object ProjectTools {
    @JvmField val BUILTIN_READ = listOf(
        "files.list", "files.search", "files.read")
    @JvmField val READ_ONLY = setOf(
        "iconSets.sources", "iconSets.list", "iconSets.entries", "iconSets.get", "files.list",
        "files.search", "files.read", "files.diff", "changes.list", "workspace.locations", "preview.list", "preview.current",
        "preview.capture", "preview.frameStats", "diagnostics.read", "logs.read", "logs.follow",
        "packages.list", "packages.inspect", "packages.usage", "nativeCatalog.list", "nativeCatalog.inspect",
        "nativeCatalog.check", "build.status", "build.events", "runtime.current")
    @JvmField val NAMES = listOf(
        "iconSets.list", "iconSets.entries", "iconSets.get", "iconSets.put", "iconSets.remove",
        "iconSets.sources", "iconSets.setFallback", "iconSets.copy", "iconSets.move", "files.list",
        "files.search", "files.read", "files.applyPatch", "files.diff", "changes.checkpoint",
        "changes.list", "changes.restore", "workspace.locations", "preview.list", "preview.display", "preview.current", "preview.reload",
        "preview.capture", "preview.frameStats", "diagnostics.read", "logs.read", "logs.follow",
        "packages.list", "packages.checkout", "packages.inspect", "packages.publishLocal", "packages.usage",
        "packages.add", "packages.update", "packages.remove", "packages.resolve", "nativeCatalog.list",
        "nativeCatalog.inspect", "nativeCatalog.check",
        "build.start", "build.status", "build.events", "build.cancel", "runtime.current", "runtime.activate",
        "runtime.rollback", "preview.start", "preview.restart", "preview.stop", "dart.media", "dart.capture", "dart.reload", "dart.list", "dart.start",
        "dart.read", "dart.input", "dart.cancel")

    @JvmStatic fun invoke(context: Context, project: String, call: ProjectOperation, owner: String?): Any? {
        fun number(key: String, fallback: Long) = call.argument<Number>(key)?.toLong() ?: fallback
        if (call.method.startsWith("packages.")) return PackageCalls.invoke(context, project, call)
        return when (call.method) {
            "dart.media", "dart.capture", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel" ->
                RunnerDartClient.invoke(context, project, requireNotNull(owner), call)
            "files.read", "files.list", "files.search" -> RunnerSourceClient.read(context, project, call)
            "iconSets.list", "iconSets.entries", "iconSets.get", "iconSets.put", "iconSets.remove",
            "iconSets.sources", "iconSets.setFallback", "iconSets.copy", "iconSets.move" ->
                IconSets.invoke(context, project, null, call.method, call.arguments)
            "nativeCatalog.list" -> NativeCatalog.list(context)
            "nativeCatalog.inspect" -> NativeCatalog.inspect(context, requireNotNull(call.argument<String>("name")))
            "nativeCatalog.check" -> NativeCatalog.check(context, project)
            "runtime.current" -> DesktopDeployment.current(context, project)
            "runtime.activate", "runtime.rollback", "preview.start", "preview.restart", "preview.stop" ->
                RuntimeActions.submit(context, project, call)
            "build.start", "build.status", "build.events", "build.cancel" -> BuildProvider.invoke(context, project, call)
            "files.applyPatch" -> if (project == ProfileStore.BUILTIN)
                HostOperations.value(DraftTransfer(context, project).request(call))
                else DraftTransfer.invoke(context, project, call)
            "files.diff", "changes.checkpoint", "changes.list", "changes.restore" ->
                DraftTransfer.invoke(context, project, call)
            "workspace.locations" -> ProjectLogs(context, project).locations()
            "preview.list", "preview.display" -> PreviewLayers.tools(context, project, call)
            "preview.current", "preview.reload", "preview.capture", "preview.frameStats" ->
                PreviewProvider.invoke(context, project, call)
            "diagnostics.read" -> PreviewDiagnostics(context).use {
                it.read(project, call.argument("session"), number("after", 0), number("limit", 40))
            }
            "logs.read", "logs.follow" -> ProjectLogs(context, project).read(
                requireNotNull(call.argument<String>("build")), number("after", 0), number("limit", 16384),
                if (call.method == "logs.follow") number("waitMs", 1500) else 0)
            else -> throw HostError("unsupported", "此工具无法在后台项目会话中运行")
        }
    }
}
