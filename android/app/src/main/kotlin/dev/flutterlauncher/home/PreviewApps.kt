package dev.flutterlauncher.home

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.RemoteException
import dev.flutterlauncher.contract.ICalendarNotice
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import java.util.Locale

internal class PreviewApps(
    private val context: Context, private val previewId: String, private val project: String, private val draft: String?, private val slot: String?
) : PreviewFixture(previewId, "apps", R.string.preview_apps_source, mapOf(
    FixtureMode.SAMPLE to R.string.preview_apps_sample, FixtureMode.MANY to R.string.preview_apps_many,
    FixtureMode.EMPTY to R.string.preview_apps_empty, FixtureMode.DENIED to R.string.preview_contacts_denied,
    FixtureMode.MISSING to R.string.preview_contacts_missing, FixtureMode.DEVICE to R.string.preview_apps_device
)), AutoCloseable {
    private var sampleDb: android.database.sqlite.SQLiteDatabase? = null
    private var sampleSets: IconSets? = null
    private fun fixtureSets(): IconSets {
        sampleSets?.let { return it }
        val db = android.database.sqlite.SQLiteDatabase.create(null)
        try {
            db.setMaximumSize(8L * 1024 * 1024)
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO profiles VALUES(?)", arrayOf(previewId))
            ScopedValues.create(db)
            val sets = IconSets(db, ScopedValues(db) { _, _, _, _ -> }, previewId)
            sampleDb = db
            sampleSets = sets
            return sets
        } catch (failure: Exception) { db.close(); throw failure }
    }

    private val observers = mutableMapOf<String, ICalendarNotice>()
    private var samplePin: String? = null
    private var store: ProfileStore? = null
    private var device: AppCatalog? = null
    private val overrides = mutableMapOf<Int, Map<String, Any?>>()
    private var sampleHomeHeld = false
    private val count get() = when (mode) { FixtureMode.EMPTY -> 0; FixtureMode.MANY -> 200; else -> 3 }

    private fun deviceCatalog(): AppCatalog {
        val profileStore = store ?: ProfileStore(context).also { store = it }
        if (draft == null || slot == null || !PreviewProfiles.owns(profileStore, draft, project, slot))
            throw HostError("preview_unavailable", "预览配置已结束")
        return device ?: AppCatalog(context, AppNames(context, profileStore.values(), draft),
            IconSets(profileStore, draft)).also { device = it }
    }

    fun fromDevice(call: MethodCall): Any? {
        val catalog = deviceCatalog()
        if (call.method in placementOperations) {
            val pins = PinnedShortcuts(context, requireNotNull(store), requireNotNull(draft))
            fun handle() = requireNotNull(call.argument<String>("handle"))
            return when (call.method) {
                "shortcuts.placements" -> pins.list()
                "shortcuts.placementIcon" -> pins.icon(handle())
                "shortcuts.openPlacement" -> { pins.launch(handle()); null }
                "shortcuts.removePlacement" -> { pins.remove(handle()); changed("shortcuts.watch"); null }
                else -> throw HostError("no_request", context.getString(R.string.ui_no_pending_shortcut_request))
            }
        }
        if (call.method.startsWith("iconSets.")) {
            val result = IconSets.invoke(context, project, requireNotNull(draft), call.method, call.arguments as Map<*, *>)
            if (call.method !in ProjectTools.READ_ONLY) catalog.directoryChanged()
            return result
        }
        fun serial() = requireNotNull(call.argument<Number>("profile")).toLong()
        fun component() = requireNotNull(call.argument<String>("component"))
        return when (call.method) {
            "home.status" -> HomeRole.status(context)
            "apps.launch", "apps.details" -> {
                try {
                    if (call.method == "apps.launch") catalog.launch(component(), serial())
                    else catalog.details(component(), serial())
                } catch (failure: RuntimeException) {
                    throw HostError("app_unavailable", failure.message ?: component())
                }
                null
            }
            "shortcuts.launch" -> {
                catalog.shortcuts.launch(AppCatalog.component(component()), catalog.profile(serial()), requireNotNull(call.argument("id")))
                null
            }
            "apps.list" -> catalog.list()
            "apps.profiles" -> catalog.profiles()
            "shortcuts.list" -> catalog.shortcuts.list(AppCatalog.component(component()), catalog.profile(serial()))
            "apps.icon", "icons.resolve" -> catalog.icon(component(), serial(), call.argument("icon"))
            "icons.listPacks" -> catalog.packs.list()
            "icons.layers" -> catalog.layers(requireNotNull(call.argument("entries")), requireNotNull(call.argument<Number>("pixels")).toLong())
            "icons.revisions" -> catalog.revisions(requireNotNull(call.argument("entries")))
            "apps.setNames" -> {
                catalog.setNames(component(), serial(), requireNotNull(call.argument<String>("displayName")),
                    call.argument<List<String>>("aliases").orEmpty(), call.argument<Map<String, Any>>("icon"))
                catalog.directoryChanged()
                null
            }
            else -> throw HostError("unsupported", call.method)
        }
    }

    private fun component(index: Int) = "dev.flutterlauncher.sample$index/.Main"

    fun uninstallIntent(call: MethodCall) = deviceCatalog().uninstallIntent(requireNotNull(call.argument("component")),
        requireNotNull(call.argument<Number>("profile")).toLong())
    private fun entry(index: Int): Map<String, Any?> {
        val label = String.format(Locale.ROOT, "Preview app %03d", index)
        return mapOf("component" to component(index), "profile" to 0L, "profileKind" to "current",
            "label" to label, "systemLabel" to label, "group" to "P", "canRequestUninstall" to false,
            "iconRevision" to "sample-$index") + overrides[index].orEmpty()
    }

    private fun index(component: Any?, profile: Any?): Int? {
        if ((profile as? Number)?.toLong() != 0L || component !is String) return null
        val value = component.removePrefix("dev.flutterlauncher.sample").substringBefore('/').toIntOrNull() ?: return null
        return value.takeIf { it in 1..count && component == component(it) }
    }

    private fun image(index: Int) = ColorDrawable(android.graphics.Color.rgb((index * 61) % 180 + 32, 104, (index * 43) % 160 + 48))

    private fun artwork(index: Int, selection: Map<*, *>?): Pair<android.graphics.drawable.Drawable, String> {
        val style = IconPacks.Style.from(selection)
        val sets = sampleSets
        if (sets != null) {
            val routes = sets.routes().chain(IconRoutes.requested(selection, style))
            for (source in routes) if (source.startsWith("set:")) {
                val art = sets.resolve(source.substring(4), component(index).substringBefore('/'))
                if (art != null) return art.drawable to art.revision
            }
        }
        return image(index) to "sample-$index"
    }

    private val placementOperations = setOf("shortcuts.handlePin", "shortcuts.placements", "shortcuts.placementIcon",
        "shortcuts.openPlacement", "shortcuts.removePlacement")

    private fun samplePlacement(call: MethodCall): Any? {
        if (call.method == "shortcuts.handlePin") {
            if (count == 0) throw HostError("no_request", context.getString(R.string.ui_no_pending_shortcut_request))
            return samplePin ?: java.util.UUID.randomUUID().toString().also { samplePin = it; changed("shortcuts.watch") }
        }
        if (call.method == "shortcuts.placements") return listOfNotNull(samplePin?.let {
            mapOf("handle" to it, "label" to "Sample shortcut", "enabled" to true, "component" to component(1), "profile" to 0L)
        })
        if (samplePin == null || call.argument<String>("handle") != samplePin) throw HostError("invalid_scope", "快捷方式不属于此预览来源")
        return when (call.method) {
            "shortcuts.placementIcon" -> AppCatalog.iconBytes(context, image(1))
            "shortcuts.removePlacement" -> { samplePin = null; changed("shortcuts.watch"); null }
            else -> null // A simulated launch has no system side effects.
        }
    }

    override fun fixture(call: MethodCall): Any? {
        if (call.method in placementOperations) return samplePlacement(call)
        if (call.method.startsWith("iconSets.")) {
            val args = call.arguments as Map<*, *>
            if (args["profileId"] != null && args["profileId"] != previewId) throw HostError("invalid_scope", "只能访问当前预览配置")
            val sets = fixtureSets()
            val db = requireNotNull(sampleDb)
            db.beginTransactionNonExclusive()
            val value = try {
                sets.handle(call.method, args, context.getString(R.string.icons_system)) { emptyList() }
                    .also { db.setTransactionSuccessful() }
            } finally { db.endTransaction() }
            if (call.method !in ProjectTools.READ_ONLY) changed()
            return value
        }
        fun selected() = index(call.argument<String>("component"), call.argument<Number>("profile"))
        return when (call.method) {
            "home.status", "home.requestRole" -> {
                if (call.method == "home.requestRole") sampleHomeHeld = true
                mapOf("available" to true, "held" to sampleHomeHeld)
            }
            "apps.launch", "apps.details", "apps.requestUninstall", "shortcuts.launch" -> {
                val item = selected() ?: throw HostError("app_unavailable", "应用未包含在当前模拟目录")
                if (call.method == "apps.requestUninstall") throw HostError("not_removable", "模拟应用不支持卸载")
                if (call.method == "shortcuts.launch" && call.argument<String>("id") != "sample-$item")
                    throw HostError("unavailable", "快捷方式未包含在当前模拟目录")
                null
            }
            "apps.list" -> (1..count).map(::entry)
            "apps.profiles" -> listOf(mapOf("profile" to 0L, "current" to true, "kind" to "current", "quiet" to false, "unlocked" to true))
            "shortcuts.list" -> selected()?.let { id ->
                listOf(mapOf("id" to "sample-$id", "label" to "Preview shortcut $id", "rank" to 0,
                    "manifest" to true, "dynamic" to false, "pinned" to false, "enabled" to true))
            }.orEmpty()
            "apps.icon", "icons.resolve" -> selected()?.let { AppCatalog.iconBytes(context, artwork(it, call.argument("icon")).first) }
            "icons.listPacks" -> emptyList<Any>()
            "icons.revisions" -> {
                val entries = requireNotNull(call.argument<List<Map<String, Any?>>>("entries"))
                if (entries.size > 256) throw HostError("invalid_argument", "每批最多 256 个来源修订")
                entries.map { row ->
                    val index = index(row["component"], row["profile"] ?: 0L)
                    index?.let { artwork(it, row).second } ?: "missing"
                }
            }
            "icons.layers" -> {
                val entries = requireNotNull(call.argument<List<Map<String, Any?>>>("entries"))
                val size = requireNotNull(call.argument<Number>("pixels")).toLong()
                if (size !in 16..192 || entries.size !in 1..12) throw HostError("invalid_argument", "每批 1–12 个图标，每格 16–192 像素")
                val sheet = IconSheet(size.toInt())
                for (row in entries) {
                    val index = index(row["component"], row["profile"])
                    if (index == null) sheet.missing() else {
                        val icon = artwork(index, row).first
                        if (row["layers"] == false) sheet.flat(icon) else sheet.layers(context, icon, android.os.Process.myUserHandle())
                    }
                }
                sheet.encode()
            }
            "apps.setNames" -> {
                val index = selected() ?: throw HostError("app_unavailable", "模拟应用不可用")
                val name = requireNotNull(call.argument<String>("displayName")).trim()
                val aliases = call.argument<List<String>>("aliases").orEmpty()
                if (name.length > 128 || aliases.size > 16 || aliases.any { it.length > 64 })
                    throw HostError("invalid_argument", "显示名或别名过长")
                val row = overrides[index].orEmpty().toMutableMap()
                if (name.isEmpty()) { row.remove("displayName"); row.remove("label") }
                else { row["displayName"] = name; row["label"] = name }
                row["aliases"] = aliases
                call.argument<Map<String, Any?>>("icon")?.let { icon ->
                    if (icon.isEmpty()) row.remove("icon") else { IconPacks.Style.from(icon); row["icon"] = icon }
                }
                overrides[index] = row
                changed()
                null
            }
            else -> throw HostError("unsupported", call.method)
        }
    }

    private fun changed(operation: String = "apps.watch") {
        val remote = observers[operation] ?: return
        try { remote.changed() } catch (_: RemoteException) { observers.remove(operation) }
    }

    private fun handler(catalog: AppCatalog, operation: String): EventChannel.StreamHandler =
        if (operation == "shortcuts.watch") catalog.shortcutUpdates else catalog

    fun observe(operation: String, remote: ICalendarNotice, listen: Boolean) {
        if (!listen && observers[operation]?.asBinder() != remote.asBinder()) return
        device?.let { handler(it, operation).onCancel(null) }
        if (listen) {
            observers[operation] = remote
            attach(operation, remote)
        } else observers.remove(operation)
    }

    fun attachObserver() {
        observers.toMap().forEach { (operation, remote) -> attach(operation, remote) }
    }

    private fun attach(operation: String, remote: ICalendarNotice) {
        try {
            requireAvailable()
            if (simulated) changed(operation) else {
                val catalog = deviceCatalog()
                catalog.setResumed(true)
                handler(catalog, operation).onListen(null, object : EventChannel.EventSink {
                    override fun success(value: Any?) { if (observers[operation] === remote) changed(operation) }
                    override fun error(code: String, message: String?, details: Any?) { remote.failed(code) }
                    override fun endOfStream() { remote.ended() }
                })
            }
        } catch (error: Exception) {
            runCatching { remote.failed(HostError.from(error).code) }
        }
    }

    override fun invalidate() {
        sampleHomeHeld = false
        samplePin = null
        device?.shortcutUpdates?.onCancel(null)
        device?.onCancel(null)
        device?.setResumed(false)
        device = null
        store?.close()
        store = null
        overrides.clear()
        sampleSets = null
        sampleDb?.close()
        sampleDb = null
    }

    override fun close() {
        invalidate()
        observers.values.forEach { runCatching { it.ended() } }
        observers.clear()
    }
}
