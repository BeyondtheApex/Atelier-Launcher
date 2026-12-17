package dev.flutterlauncher.contract

/** Stable operations available to a host-bound preview session. */
enum class CatalogQuery(val wire: Int, val method: String, val workspace: Boolean = false) {
    HOST_INFO(1, "host.info"), CAPABILITIES(2, "host.capabilities"), HOST_DESCRIBE(3, "host.describe"),
    TOOLS(4, "tools.list"), TOOL_DESCRIBE(5, "tools.describe"), DECLARATIONS(6, "access.declarations"),
    APPS(7, "apps.list"), PROFILES(8, "apps.profiles"), ICON(9, "apps.icon"),
    PACKS(10, "icons.listPacks"), RESOLVE(11, "icons.resolve"), REVISIONS(12, "icons.revisions"),
    LAYERS(13, "icons.layers"), NAMES(14, "apps.setNames"),
    SETS(15, "iconSets.list"), SET_ENTRIES(16, "iconSets.entries"), SET_GET(17, "iconSets.get"),
    SET_PUT(18, "iconSets.put"), SOURCES(19, "iconSets.sources"), FALLBACK(20, "iconSets.setFallback"),
    SET_COPY(21, "iconSets.copy"), SET_MOVE(22, "iconSets.move"), SET_REMOVE(23, "iconSets.remove"),
    SOURCE_LIST(24, "files.list", true), SOURCE_READ(25, "files.read", true), SOURCE_SEARCH(26, "files.search", true),
    SOURCE_PATCH(27, "files.applyPatch", true), SOURCE_DIFF(28, "files.diff", true),
    CHECKPOINT(29, "changes.checkpoint", true), CHANGES(30, "changes.list", true), RESTORE_CHANGE(31, "changes.restore", true),
    LOCATIONS(32, "workspace.locations", true), LOG_READ(33, "logs.read", true), LOG_FOLLOW(34, "logs.follow", true),
    NATIVE_LIST(35, "nativeCatalog.list", true), NATIVE_INSPECT(36, "nativeCatalog.inspect", true), NATIVE_CHECK(37, "nativeCatalog.check", true),
    PACKAGE_LIST(38, "packages.list", true), PACKAGE_INSPECT(39, "packages.inspect", true),
    PACKAGE_CHECKOUT(40, "packages.checkout", true), PACKAGE_PUBLISH(41, "packages.publishLocal", true),
    PACKAGE_USAGE(42, "packages.usage", true), PACKAGE_ADD(43, "packages.add", true), PACKAGE_UPDATE(44, "packages.update", true),
    PACKAGE_REMOVE(45, "packages.remove", true), PACKAGE_RESOLVE(46, "packages.resolve", true),
    BUILD_START(47, "build.start", true), BUILD_STATUS(48, "build.status", true), BUILD_EVENTS(49, "build.events", true),
    BUILD_CANCEL(50, "build.cancel", true), SHORTCUTS(51, "shortcuts.list"),
    DIAGNOSTICS(52, "diagnostics.read", true), DEPLOYMENT(53, "runtime.current", true),
    REQUEST_ACTIVATION(54, "runtime.activate", true), REQUEST_ROLLBACK(55, "runtime.rollback", true),
    REQUEST_PREVIEW(56, "preview.start", true), REQUEST_RESTART(57, "preview.restart", true),
    REQUEST_STOP(58, "preview.stop", true),
    PREVIEW_CURRENT(59, "preview.current", true), PREVIEW_FRAMES(60, "preview.frameStats", true),
    PREVIEW_RELOAD(61, "preview.reload", true), PREVIEW_CAPTURE(62, "preview.capture", true),
    DEBUG_CONNECTION(63, "debug.connection", true), DEBUG_CLOSE(64, "debug.close", true),
    ACCESS_HISTORY(65, "access.history"),
    PIN_REQUEST(66, "shortcuts.handlePin"), PLACEMENTS(67, "shortcuts.placements"),
    PLACEMENT_ICON(68, "shortcuts.placementIcon"), REMOVE_PLACEMENT(69, "shortcuts.removePlacement");

    companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
        val byMethod = entries.associateBy { it.method }
        val byWire = entries.associateBy { it.wire }
    }
}
