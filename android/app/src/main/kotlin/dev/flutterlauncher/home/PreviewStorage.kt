package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.RemoteException
import dev.flutterlauncher.contract.ICalendarNotice
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall

/** Only the host selects whether a renderer sees sample values or its user-approved draft profile. */
internal class PreviewStorage(
    private val context: Context, private val session: String, private val project: String,
    private val draft: String?, private val slot: String?
) : PreviewFixture(session, "storage", R.string.preview_storage_source, mapOf(
    FixtureMode.SAMPLE to R.string.preview_storage_sample, FixtureMode.DEVICE to R.string.preview_storage_draft
)), AutoCloseable {
    private val sampleDatabases = SampleDatabases()
    private val sampleAssets = mutableSetOf<String>()
    private val sampleBytes = "Sample launcher asset\n".toByteArray()
    private val sampleId = WorkspaceFiles.revision(sampleBytes)
    private val sampleFont by lazy { context.assets.open("flutter_assets/assets/HomeSans.ttf").use { it.readBytes() } }
    private val sampleFontId by lazy { WorkspaceFiles.revision(sampleFont) }
    private val projects = SampleProjects(project)
    private var draftDatabases: ScopedDatabases? = null

    private val watchers = mutableMapOf<String, ICalendarNotice>()
    private val database = lazy {
        val db = SQLiteDatabase.create(null)
        try {
            db.setMaximumSize(8L * 1024 * 1024)
            db.setForeignKeyConstraintsEnabled(true)
            db.execSQL("CREATE TABLE profiles(id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO profiles VALUES(?)", arrayOf(session))
            ScopedValues.create(db)
            db
        } catch (failure: Exception) {
            db.close()
            throw failure
        }
    }
    private val samples by lazy { ScopedValues(database.value) { _, _, _, wallpaper ->
        changed(false)
        if (wallpaper) changed(true)
    } }
    private var receiver: StorageEvents? = null

    @Synchronized private fun changed(wallpaper: Boolean) {
        val iterator = watchers.entries.iterator()
        while (iterator.hasNext()) {
            val (operation, notice) = iterator.next()
            if ((operation == "wallpaper.watch") == wallpaper) {
                try { notice.changed() } catch (_: RemoteException) { iterator.remove() }
            }
        }
    }

    @Synchronized fun observe(operation: String, listen: Boolean, notice: ICalendarNotice) {
        require(operation in watches)
        if (listen) {
            watchers.put(operation, notice)?.let { previous ->
                if (previous.asBinder() != notice.asBinder()) runCatching { previous.ended() }
            }
            if (!simulated && receiver == null) {
                receiver = StorageEvents(context, requireNotNull(draft), Runnable {}, Runnable {}, Runnable {}).also {
                    fun sink(wallpaper: Boolean) = object : EventChannel.EventSink {
                        override fun success(value: Any?) = changed(wallpaper)
                        override fun error(code: String, message: String?, details: Any?) {}
                        override fun endOfStream() {}
                    }
                    it.storage.onListen(null, sink(false))
                    it.wallpaper.onListen(null, sink(true))
                }
            }
            notice.changed()
        } else if (watchers[operation]?.asBinder() == notice.asBinder()) {
            watchers.remove(operation)
            if (watchers.isEmpty()) releaseReceiver()
        }
    }

    override fun fixture(call: MethodCall): Any? {
        if (call.method == "storage.clearCache") return mapOf("freedBytes" to 0L)
        if (call.method == "storage.usage") {
            val instance = StorageCalls.instance(call)
            return mapOf("assetBytes" to if (instance in sampleAssets) sampleBytes.size else 0,
                "wallpaperBytes" to 0L, "backupBytes" to 0L, "databaseBytes" to 0L,
                "sourceBytes" to 0L, "buildBytes" to 0L, "cacheBytes" to 0L)
        }
        if (call.method in exports) return mapOf("uri" to "preview-export://sample/${call.method}")
        if (call.method in projectOperations || call.method in profileOperations) return projects.handle(call)
        if (call.method == "fonts.list") return listOf(
            mapOf("id" to FontLibrary.SYSTEM, "label" to context.getString(R.string.font_system), "bytes" to 0),
            mapOf("id" to sampleFontId, "label" to "HomeSans.ttf", "bytes" to sampleFont.size)
        )
        if (call.method == "fonts.read") {
            val id = call.argument<String>("id")
            if (id == null || !Regex("[a-f0-9]{64}").matches(id)) throw HostError("invalid_argument", "Invalid imported font ID")
            if (id != sampleFontId) throw HostError("font_missing", "Font is not in this preview source")
            return sampleFont
        }
        if (call.method in databaseOperations) return sampleDatabases.handle(call)
        val instance = StorageCalls.instance(call)
        if (call.method.startsWith("wallpaper.")) {
            val state = samples.read(session, "", WallpaperLayout.KEYS, true)
            val layout = WallpaperLayout.read(state.values())
            return when (call.method) {
                "wallpaper.get", "wallpaper.watch" -> layout.result(layout.mode() != "photo" || layout.asset() != null)
                "wallpaper.colors" -> mapOf("mode" to layout.mode(), "argb" to listOf(0xff445588L, 0xff556699L))
                "wallpaper.openSystemPicker" -> null
                "wallpaper.applyToSystem" -> layout.result(true)
                "wallpaper.setLocal" -> {
                    val original = if ((call.arguments as? Map<*, *>)?.isNotEmpty() == true) layout else WallpaperLayout.photo(sampleId)
                    val next = StorageCalls.adjustPhoto(call, original)
                    samples.write(session, "", state.revision(), next.settings(), emptyList())
                    next.result(true)
                }
                "wallpaper.setMode" -> {
                    val next = layout.mode(requireNotNull(call.argument("mode")))
                    if (next.mode() == "photo" && next.asset() == null) throw HostError("asset_missing", "模拟配置没有壁纸图片")
                    samples.write(session, "", state.revision(), next.settings(), emptyList())
                    next.result(true)
                }
                else -> throw HostError("unsupported", call.method)
            }
        }
        if (call.method.startsWith("assets.")) {
            val metadata = mapOf("id" to sampleId, "name" to "sample.txt", "mime" to "text/plain", "bytes" to sampleBytes.size)
            return when (call.method) {
                "assets.import" -> {
                    AssetCalls.picker(call)
                    if (instance !in sampleAssets && sampleAssets.size >= 256) throw HostError("storage_full", "模拟资产库已满")
                    sampleAssets.add(instance)
                    metadata
                }
                "assets.list" -> {
                    if (AssetCalls.number(call, "limit", 64, 256) == 0L) throw HostError("invalid_argument", "资产分页范围无效")
                    if (instance in sampleAssets && call.argument<String>("after").orEmpty() < sampleId) listOf(metadata) else emptyList<Any>()
                }
                "assets.open", "assets.remove" -> {
                    if (instance !in sampleAssets || call.argument<String>("id") != sampleId) throw HostError("asset_missing", "当前作用域没有此资产")
                    if (call.method == "assets.remove") { sampleAssets.remove(instance); null } else {
                        val offset = AssetCalls.number(call, "offset", 0, sampleBytes.size.toLong()).toInt()
                        val limit = AssetCalls.number(call, "limit", 65536, 1048576).toInt()
                        if (limit == 0) throw HostError("invalid_argument", "资产读取范围无效")
                        val next = minOf(sampleBytes.size, offset + limit)
                        mapOf("data" to sampleBytes.copyOfRange(offset, next), "next" to next, "more" to (next < sampleBytes.size))
                    }
                }
                else -> throw HostError("unsupported", "未知资产操作")
            }
        }
        if (call.method == "config.get") {
            val snapshot = samples.read(session, instance, null, true)
            return if (call.argument<Boolean>("includeRevision") == true)
                snapshot.result().apply { put("profile", session) } else snapshot.values()
        }
        return StorageCalls.scoped(call, instance, session, samples) { }
    }

    private fun draftId(store: ProfileStore): String {
        if (draft == null || slot == null || !PreviewProfiles.owns(store, draft, project, slot))
            throw HostError("preview_unavailable", "预览配置已结束")
        return draft
    }

    fun wallpaperOrigin() = WallpaperFrame.origin(slot, session)

    fun wallpaperIntent(activity: android.app.Activity, local: Boolean) = ProfileStore(context).use {
        WallpaperActivity.intent(activity, project, draftId(it), if (local) "select" else "publish")
            .putExtra(WallpaperFrame.ORIGIN, wallpaperOrigin())
    }

    fun assets() = ProfileStore(context).use { UserAssets(context, draftId(it)) }

    fun fromDraft(call: MethodCall): Any? = ProfileStore(context).use { store ->
        val draft = draftId(store)
        if (call.method == "storage.usage") return@use StorageUsage(context, draft, project).inspect(StorageCalls.instance(call))
        if (call.method == "storage.clearCache") return@use StorageUsage(context, draft, project).clear()
        if (call.method == "fonts.list") return@use FontLibrary(context).list()
        if (call.method == "fonts.read") return@use FontLibrary(context).read(call.argument("id"))
        if (call.method.startsWith("assets.")) return@use AssetCalls.query(UserAssets(context, draft), call)
        if (call.method in databaseOperations) {
            val databases = draftDatabases ?: ScopedDatabases(context, draft).also { draftDatabases = it }
            return@use databases.handle(call)
        }
        val calls = StorageCalls(context, store, draft)
        if (call.method == "wallpaper.colors") return@use calls.wallpaper.colors()
        if (call.method == "config.get") {
            val args = mutableMapOf<Any?, Any?>().apply { putAll(call.arguments as Map<*, *>) }
            args["includeWallpaperPath"] = false
            calls.configuration(MethodCall(call.method, args)).reply()
        } else calls.handle(call)
    }

    private fun releaseReceiver() {
        receiver?.close()
        receiver = null
    }

    @Synchronized override fun invalidate() {
        projects.reset()
        sampleDatabases.close()
        draftDatabases?.close()
        draftDatabases = null
        watchers.values.forEach { runCatching { it.ended() } }
        watchers.clear()
        releaseReceiver()
    }

    companion object {
        val profileOperations = setOf("profiles.list", "profiles.create", "profiles.clone", "profiles.select",
            "profiles.remove", "backups.list", "backups.create", "backups.restore")
        val projectOperations = setOf("projects.list", "projects.describe", "projects.inspectArchive", "projects.import",
            "projects.replace", "projects.create", "projects.clone", "projects.remove", "packages.import")
        val exports = setOf("projects.export", "workspace.export", "logs.export")
        val watches = setOf("storage.watch", "config.watch", "wallpaper.watch")
        val databaseOperations = setOf("storage.openDatabase", "storage.query", "storage.transaction", "storage.closeDatabase")
        val binaryOperations = databaseOperations + setOf("assets.list", "assets.open", "assets.remove", "fonts.list", "fonts.read")
    }

    override fun close() {
        invalidate()
        if (database.isInitialized()) database.value.close()
    }
}
