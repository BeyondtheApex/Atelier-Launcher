package dev.flutterlauncher.home

/** New host operations stay local until explicitly reviewed for remote project access. */
internal object LinkPolicy {
    val previews = setOf("preview.start", "preview.restart", "preview.stop")
    val operations = previews + setOf(
        "files.list", "files.search", "files.read", "files.applyPatch", "files.diff",
        "changes.checkpoint", "changes.list", "changes.restore", "workspace.locations",
        "preview.list", "preview.display", "preview.current", "preview.reload", "preview.capture", "preview.frameStats",
        "diagnostics.read", "logs.read", "logs.follow", "packages.list", "packages.checkout",
        "packages.inspect", "packages.publishLocal", "packages.add", "packages.update",
        "packages.remove", "packages.resolve", "nativeCatalog.list", "nativeCatalog.inspect",
        "nativeCatalog.check", "build.start", "build.status", "build.events", "build.cancel",
        "dart.capture", "dart.reload", "dart.list", "dart.start", "dart.read", "dart.input", "dart.cancel"
    )
}
