package dev.atelier.launcher

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.icu.text.AlphabeticIndex
import android.icu.text.Collator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.LruCache
import io.flutter.plugin.common.EventChannel
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** An application entry is a launcher activity in a specific Android user profile. */
internal class AppCatalog(private val context: Context, private val names: AppNames, private val sets: IconSets) : EventChannel.StreamHandler {
    private val launcher = requireNotNull(context.getSystemService(LauncherApps::class.java))
    private val users = requireNotNull(context.getSystemService(UserManager::class.java))
    private val currentSerial = users.getSerialNumberForUser(Process.myUserHandle())
    @JvmField val shortcuts = AppShortcuts(launcher)
    @JvmField val packs = IconPacks(context)
    private val configuration = Configuration(context.resources.configuration)
    private val main = Handler(Looper.getMainLooper())
    private var changes: EventChannel.EventSink? = null
    private var shortcutChanges: EventChannel.EventSink? = null
    private var resumed = false
    @Volatile private var registered = false
    private var iconGeneration = 0

    private data class IconKey(val profile: Long, val component: ComponentName, val style: IconPacks.Style, val revision: String)
    private data class PackageKey(val user: UserHandle, val pkg: String)
    private data class AppKey(val profile: Long, val id: ComponentName)
    // The directory worker publishes a snapshot for the separate icon worker.
    @Volatile private var catalog = emptyMap<AppKey, LauncherActivityInfo>()
    private val icons = object : LruCache<IconKey, ByteArray>(4 * 1024 * 1024) {
        override fun sizeOf(key: IconKey, value: ByteArray) = value.size
    }
    private val resourceVersion = AtomicLong()
    private val packageVersions = ConcurrentHashMap<PackageKey, Long>()
    private val profileVersions = ConcurrentHashMap<UserHandle, Long>()

    companion object {
        @JvmStatic fun component(value: String) = ComponentName.unflattenFromString(value) ?: throw IllegalArgumentException("Invalid activity component")

        private fun removable(app: LauncherActivityInfo) = app.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0
        private fun iconSize(context: Context) = (48 * context.resources.displayMetrics.density).roundToInt().coerceIn(48, 192)

        @JvmStatic fun iconBytes(context: Context, image: Drawable): ByteArray {
            val size = iconSize(context)
            val pixels = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            try {
                image.setBounds(0, 0, size, size)
                image.draw(Canvas(pixels))
                return ByteArrayOutputStream().use { bytes ->
                    pixels.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                    bytes.toByteArray()
                }
            } finally {
                pixels.recycle()
            }
        }
    }

    private fun environment() = context.resources.configuration.run {
        "$densityDpi/$uiMode/${locales.toLanguageTags()}/$layoutDirection/${resourceVersion.get()}"
    }

    private fun iconRevision(app: LauncherActivityInfo, environment: String, times: MutableMap<String, Long>): String {
        val source = app.applicationInfo.sourceDir
        val apk = times.getOrPut(source) { File(source).lastModified() }
        val key = PackageKey(app.user, app.componentName.packageName)
        return "$environment/${profileVersions[app.user] ?: 0}/${source.hashCode()}/$apk/${packageVersions[key] ?: 0}"
    }

    private fun sourceRevision(chain: List<String>, times: MutableMap<String, Long>, vectorRevision: (String) -> String): String = buildString {
        for (id in chain) {
            append('/').append(id.length).append(':').append(id).append('/')
            if (id.startsWith("set:")) append(vectorRevision(id.substring(4)))
            else {
                val pack = id.substring(4)
                val update = times.getOrPut(pack) {
                    try { context.packageManager.getPackageInfo(pack, 0).lastUpdateTime }
                    catch (_: PackageManager.NameNotFoundException) { 0L }
                }
                append(update).append('/').append(packageVersions[PackageKey(Process.myUserHandle(), pack)] ?: 0L)
            }
        }
    }

    fun list(): List<Map<String, Any>> {
        val locale = context.resources.configuration.locales[0]
        val index = AlphabeticIndex<String>(locale).addLabels(Locale.ENGLISH).buildImmutableIndex()
        val result = mutableListOf<Map<String, Any>>()
        val generation = synchronized(icons) { iconGeneration }
        val byKey = mutableMapOf<AppKey, LauncherActivityInfo>()
        val apkTimes = mutableMapOf<String, Long>()
        val env = environment()
        val music = context.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC), 0
        ).mapTo(mutableSetOf()) { it.activityInfo.packageName }
        for (profile in launcher.profiles) {
            val serial = users.getSerialNumberForUser(profile)
            if (serial < 0 || users.isQuietModeEnabled(profile) || !users.isUserUnlocked(profile)) continue
            val kind = profileKind(profile)
            val activities = launcher.getActivityList(null, profile)
            val overrides = names.read(profile, serial, activities)
            val defaultIcon = sets.defaultSource().takeIf { it != "system" }?.let { mapOf("source" to it) }
            for (app in activities) {
                val component = app.componentName
                byKey[AppKey(serial, component)] = app
                var label = app.label.toString().trim { it <= ' ' }.ifEmpty { component.packageName }
                val row = mutableMapOf<String, Any>("component" to component.flattenToShortString(), "profile" to serial,
                    "profileKind" to kind, "systemLabel" to label, "canRequestUninstall" to removable(app))
                if (component.packageName in music || app.applicationInfo.category == ApplicationInfo.CATEGORY_AUDIO)
                    row["audioApp"] = true
                val icon = overrides[AppNames.iconKey(component)] as? Map<*, *> ?: defaultIcon
                if (icon != null) row["icon"] = icon
                val saved = overrides[AppNames.key(component)] as? Map<*, *>
                val custom = saved?.get("displayName") as? String
                if (!custom.isNullOrEmpty()) {
                    label = custom
                    row["displayName"] = custom
                }
                (saved?.get("aliases") as? List<*>)?.let { row["aliases"] = it.filterIsInstance<String>() }
                var revision = iconRevision(app, env, apkTimes)
                val pack = icon?.get("pack") as? String
                if (icon != null && "source" !in icon && !pack.isNullOrEmpty())
                    revision += sourceRevision(listOf("apk:$pack"), apkTimes) { "" }
                val bucket = index.getBucket(index.getBucketIndex(label))
                row["iconRevision"] = revision
                row["label"] = label
                row["group"] = if (bucket.labelType == AlphabeticIndex.Bucket.LabelType.NORMAL) bucket.label else "#"
                result.add(row)
            }
        }
        val order = Collator.getInstance(locale)
        result.sortWith { a, b ->
            val group = order.compare(a["group"] as String, b["group"] as String)
            if (group != 0) group else order.compare(a["label"] as String, b["label"] as String)
        }
        synchronized(icons) { if (generation == iconGeneration) catalog = byKey }
        return result
    }

    fun profile(serial: Long): UserHandle {
        if (serial == currentSerial && serial >= 0) return Process.myUserHandle()
        val user = users.getUserForSerialNumber(serial)
        if (user == null || user !in launcher.profiles || users.isQuietModeEnabled(user) || !users.isUserUnlocked(user))
            throw HostError("app_unavailable", "Android 用户资料不可用")
        return user
    }

    fun launch(name: String, serial: Long) = launcher.startMainActivity(component(name), profile(serial), null, null)
    fun details(name: String, serial: Long) = launcher.startAppDetailsActivity(component(name), profile(serial), null, null)

    fun profiles(): List<Map<String, Any>> = buildList {
        for (user in launcher.profiles) {
            val serial = users.getSerialNumberForUser(user)
            if (serial < 0) continue
            val quiet = users.isQuietModeEnabled(user)
            val unlocked = users.isUserUnlocked(user)
            val kind = profileKind(user)
            if (kind != "private" || (!quiet && unlocked))
                add(mapOf("profile" to serial, "current" to (user == Process.myUserHandle()), "kind" to kind, "quiet" to quiet, "unlocked" to unlocked))
        }
    }

    private fun profileKind(user: UserHandle): String {
        if (user == Process.myUserHandle()) return "current"
        if (Build.VERSION.SDK_INT < 35) return "other"
        return when (launcher.getLauncherUserInfo(user)?.userType) {
            UserManager.USER_TYPE_PROFILE_MANAGED -> "work"
            UserManager.USER_TYPE_PROFILE_PRIVATE -> "private"
            UserManager.USER_TYPE_PROFILE_CLONE -> "clone"
            else -> "other"
        }
    }

    private fun activity(id: ComponentName, user: UserHandle) = launcher.getActivityList(id.packageName, user).find { it.componentName == id }
        ?: throw HostError("app_unavailable", "此资料内已找不到该应用")

    fun uninstallIntent(name: String, serial: Long): Intent {
        val user = profile(serial)
        val id = component(name)
        if (!removable(activity(id, user))) throw HostError("not_removable", "此应用由系统提供，请查看系统应用详情")
        val intent = Intent(Intent.ACTION_DELETE, Uri.fromParts("package", id.packageName, null)).putExtra(Intent.EXTRA_USER, user)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
        val handler = context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)
            .firstOrNull()?.activityInfo ?: throw HostError("unsupported", "设备没有系统卸载界面")
        return intent.setClassName(handler.packageName, handler.name)
    }

    fun setNames(name: String, serial: Long, label: String, aliases: List<String>, icon: Map<String, Any>?) {
        val user = profile(serial)
        val id = component(name)
        activity(id, user)
        names.set(user, serial, id, label, aliases, icon)
    }

    fun icon(name: String, serial: Long, appearance: Map<*, *>?): ByteArray? {
        val user = profile(serial)
        val id = component(name)
        val generation = synchronized(icons) { iconGeneration }
        val app = iconActivity(user, serial, id) ?: return null
        val style = IconPacks.Style.from(appearance)
        val requested = if (appearance?.get("source") == null && style.pack.isEmpty()) sets.defaultSource() else IconRoutes.requested(appearance, style)
        val chain = if (requested == IconRoutes.SYSTEM) emptyList() else sets.routes().chain(requested)
        val env = environment()
        val times = mutableMapOf<String, Long>()
        fun revision() = iconRevision(app, env, times) + sourceRevision(chain, times) { sets.revision(it, id.packageName) }
        val key = IconKey(serial, id, style, revision())
        icons.get(key)?.let { return it }
        val resources = context.resources
        val density = resources.displayMetrics.densityDpi
        val source = source(chain, style, id, density)
        val image = if (source == null && style.tint == null && style.crop == "original") app.getBadgedIcon(density)
        else {
            val base = source ?: app.getIcon(density)
            val rendered = if (base is VectorArtwork) base.styled(resources, style, iconSize(context))
                else IconPacks.render(resources, base, style, iconSize(context))
            context.packageManager.getUserBadgedIcon(rendered, user)
        }
        val encoded = iconBytes(context, image)
        synchronized(icons) {
            if (generation != iconGeneration) return null
            if (chain.none { it.startsWith("set:") } || key.revision == revision()) icons.put(key, encoded)
        }
        return encoded
    }

    fun revisions(entries: List<Map<String, Any>>): List<String> {
        if (entries.size > 256) throw HostError("invalid_argument", "每批最多 256 个来源修订")
        val routes = sets.routes()
        val defaultSource = sets.defaultSource()
        val times = mutableMapOf<String, Long>()
        val vectors = mutableMapOf<String, Map<String, String>>()
        return entries.map { entry ->
            val pkg = component(entry["component"] as String).packageName
            val chain = routes.chain(IconRoutes.source(entry["source"] as? String ?: defaultSource))
            sourceRevision(chain, times) { set -> vectors.getOrPut(set) { sets.revisions(set) }[pkg].orEmpty() }
        }
    }

    private fun source(chain: List<String>, style: IconPacks.Style, id: ComponentName, density: Int): Drawable? {
        for (source in chain) {
            val image = if (source.startsWith("set:")) sets.resolve(source.substring(4), id.packageName)?.drawable
            else packs.resolve(IconPacks.Style(source.substring(4), if (source == chain.first()) style.drawable else "", style.crop, style.tint), id, density)
            if (image != null) return image
        }
        return null
    }

    private fun iconActivity(user: UserHandle, serial: Long, id: ComponentName): LauncherActivityInfo? =
        (if (registered) catalog[AppKey(serial, id)] else null) ?: launcher.getActivityList(id.packageName, user).find { it.componentName == id }

    fun layers(entries: List<Map<String, Any>>, requestedSize: Long): Map<String, Any> {
        if (requestedSize !in 16L..192L || entries.size !in 1..12) throw HostError("invalid_argument", "每批 1–12 个图标，每格 16–192 像素")
        val sheet = IconSheet(requestedSize.toInt())
        var routes: IconRoutes? = null
        val defaultSource by lazy { sets.defaultSource() }
        val density = context.resources.displayMetrics.densityDpi
        for (entry in entries) {
            val serial = (entry["profile"] as Number).toLong()
            val user = try { profile(serial) } catch (error: HostError) {
                if (error.code != "app_unavailable") throw error
                sheet.missing()
                continue
            }
            val id = component(entry["component"] as String)
            val app = iconActivity(user, serial, id)
            if (app == null) {
                sheet.missing()
                continue
            }
            val style = IconPacks.Style.from(entry)
            val requested = if (entry["source"] == null && style.pack.isEmpty()) defaultSource
                else IconRoutes.requested(entry, style)
            val source = if (requested == IconRoutes.SYSTEM) null else {
                val active = routes ?: sets.routes().also { routes = it }
                source(active.chain(requested), style, id, density)
            }
            if (entry["layers"] != false) sheet.layers(context, source ?: app.getIcon(density), user)
            else if (source == null) sheet.flat(app.getBadgedIcon(density))
            else sheet.flat(context.packageManager.getUserBadgedIcon(source, user))
        }
        return sheet.encode()
    }

    private val notifyChanges = Runnable { changes?.success(null) }
    private val notifyShortcuts = Runnable { if (resumed) shortcutChanges?.success(null) }

    private fun changed() {
        packs.clear()
        synchronized(icons) {
            iconGeneration++
            catalog = emptyMap()
        }
        directoryChanged()
        scheduleShortcutRefresh()
    }

    fun directoryChanged() {
        main.removeCallbacks(notifyChanges)
        main.postDelayed(notifyChanges, 100)
    }

    fun scheduleShortcutRefresh() {
        if (!resumed || shortcutChanges == null) return
        main.removeCallbacks(notifyShortcuts)
        main.postDelayed(notifyShortcuts, 80)
    }

    fun setResumed(value: Boolean) {
        resumed = value
        updateRegistration()
        if (value) scheduleShortcutRefresh() else main.removeCallbacks(notifyShortcuts)
    }

    @JvmField val shortcutUpdates: EventChannel.StreamHandler = object : EventChannel.StreamHandler {
        override fun onListen(args: Any?, sink: EventChannel.EventSink) {
            shortcutChanges = sink
            updateRegistration()
        }
        override fun onCancel(args: Any?) {
            shortcutChanges = null
            main.removeCallbacks(notifyShortcuts)
            updateRegistration()
        }
    }

    fun configurationChanged(next: Configuration) {
        val mask = ActivityInfo.CONFIG_LOCALE or ActivityInfo.CONFIG_LAYOUT_DIRECTION or ActivityInfo.CONFIG_DENSITY or
            ActivityInfo.CONFIG_UI_MODE or ActivityInfo.CONFIG_ASSETS_PATHS
        if (configuration.updateFrom(next) and mask != 0) {
            resourceVersion.incrementAndGet()
            changed()
        }
    }

    private val callback = object : LauncherApps.Callback() {
        override fun onShortcutsChanged(pkg: String, shortcuts: List<ShortcutInfo>, user: UserHandle) = scheduleShortcutRefresh()
        private fun packagesChanged(packages: Array<out String>, user: UserHandle) {
            for (pkg in packages) packageVersions.merge(PackageKey(user, pkg), 1L, Long::plus)
            changed()
        }
        override fun onPackageAdded(pkg: String, user: UserHandle) = packagesChanged(arrayOf(pkg), user)
        override fun onPackageRemoved(pkg: String, user: UserHandle) = packagesChanged(arrayOf(pkg), user)
        override fun onPackageChanged(pkg: String, user: UserHandle) = packagesChanged(arrayOf(pkg), user)
        override fun onPackagesAvailable(packages: Array<String>, user: UserHandle, replacing: Boolean) = packagesChanged(packages, user)
        override fun onPackagesUnavailable(packages: Array<String>, user: UserHandle, replacing: Boolean) = packagesChanged(packages, user)
    }

    private val profileChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val user = intent.getParcelableExtra<UserHandle>(Intent.EXTRA_USER)
            if (user != null) profileVersions.merge(user, 1L, Long::plus) else resourceVersion.incrementAndGet()
            changed()
        }
    }

    private fun registerProfileChanges() {
        val filter = IntentFilter().apply {
            addAction("android.intent.action.ACTION_PREFERRED_ACTIVITY_CHANGED")
            addAction(Intent.ACTION_MANAGED_PROFILE_ADDED)
            addAction(Intent.ACTION_MANAGED_PROFILE_REMOVED)
            addAction(Intent.ACTION_MANAGED_PROFILE_AVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNAVAILABLE)
            addAction(Intent.ACTION_MANAGED_PROFILE_UNLOCKED)
            if (Build.VERSION.SDK_INT >= 31) {
                addAction(Intent.ACTION_PROFILE_ACCESSIBLE)
                addAction(Intent.ACTION_PROFILE_INACCESSIBLE)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(profileChanges, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(profileChanges, filter)
    }

    private fun updateRegistration() {
        val needed = resumed && (changes != null || shortcutChanges != null)
        if (needed == registered) return
        if (needed) {
            launcher.registerCallback(callback, main)
            registerProfileChanges()
            changed()
        } else {
            launcher.unregisterCallback(callback)
            context.unregisterReceiver(profileChanges)
            main.removeCallbacks(notifyChanges)
        }
        registered = needed
    }

    override fun onListen(args: Any?, sink: EventChannel.EventSink) {
        changes = sink
        updateRegistration()
        sink.success(null)
    }

    override fun onCancel(args: Any?) {
        changes = null
        updateRegistration()
        main.removeCallbacks(notifyChanges)
    }
}
