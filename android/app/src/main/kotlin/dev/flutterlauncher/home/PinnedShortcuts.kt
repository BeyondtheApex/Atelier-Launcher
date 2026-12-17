package dev.flutterlauncher.home

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.pm.LauncherApps
import android.content.pm.ShortcutInfo
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONException
import java.io.IOException
import java.util.Locale
import java.util.UUID

/** Multiple placements may share a system pin. Live labels belong to accessible Android profiles. */
internal class PinnedShortcuts(private val context: Context, private val store: ProfileStore, private val profile: String) {
    private val launcher = requireNotNull(context.getSystemService(LauncherApps::class.java))
    private val users = requireNotNull(context.getSystemService(UserManager::class.java))

    companion object {
        const val SCOPE = "launcher.pinned-shortcuts/v1"
        private const val REFERENCED = "EXISTS(SELECT 1 FROM scope_values WHERE instance='$SCOPE' AND value=? " +
            "UNION ALL SELECT 1 FROM shortcut_accepts WHERE reference=?)"
        private val handles = Regex("[0-9a-f]{16}-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val namespaces = Regex("[0-9a-f]{64}")

        @JvmStatic fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE shortcut_releases(reference TEXT PRIMARY KEY) WITHOUT ROWID")
            db.execSQL("CREATE TRIGGER shortcut_deleted AFTER DELETE ON scope_values WHEN OLD.instance='$SCOPE' " +
                "BEGIN INSERT OR IGNORE INTO shortcut_releases VALUES(OLD.value); END")
            db.execSQL("CREATE INDEX shortcut_references ON scope_values(value) WHERE instance='$SCOPE'")
        }

        @JvmStatic fun createJournal(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE shortcut_accepts(handle TEXT PRIMARY KEY,profile TEXT NOT NULL REFERENCES profiles(id)" +
                " ON DELETE CASCADE,reference TEXT NOT NULL) WITHOUT ROWID")
            db.execSQL("CREATE TRIGGER shortcut_accept_deleted AFTER DELETE ON shortcut_accepts BEGIN " +
                "INSERT OR IGNORE INTO shortcut_releases VALUES(OLD.reference); END")
        }

        @JvmStatic fun validHandle(key: String) = handles.matches(key)

        @JvmStatic @Throws(IOException::class)
        fun validateStored(key: String, text: String, kind: Int) {
            try {
                if (kind == 0 && validHandle(key) && Reference.parse(text).encode() == text) return
            } catch (_: HostError) {
                // Archive import reports malformed references as an I/O error.
            }
            throw IOException("备份中的固定快捷方式无效")
        }
    }

    private data class Reference(val user: String, val publisher: String, val id: String) {
        fun encode() = JSONArray(listOf(user, publisher, id)).toString()

        companion object {
            fun parse(text: String): Reference {
                try {
                    val ref = JSONArray(text)
                    val user = ref.opt(0)
                    val publisher = ref.opt(1)
                    val id = ref.opt(2)
                    if (ref.length() == 3 && user is String && (user == "self" || namespaces.matches(user)) &&
                        publisher is String && publisher.isNotEmpty() && id is String && id.isNotEmpty()) {
                        return Reference(user, publisher, id)
                    }
                } catch (_: JSONException) {
                    // The same wire error covers invalid syntax and invalid fields.
                }
                throw HostError("invalid_reference", "快捷方式引用无效")
            }
        }
    }

    private fun namespace(user: UserHandle): String {
        if (user == Process.myUserHandle()) return "self"
        val device = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        val serial = users.getSerialNumberForUser(user)
        if (device == null || serial < 0) throw HostError("profile_unavailable", "无法识别 Android 资料")
        return WorkspaceFiles.revision("$device/$serial".toByteArray(Charsets.UTF_8))
    }

    private fun accessible() = launcher.profiles.filter { users.isUserUnlocked(it) && !users.isQuietModeEnabled(it) }.associateBy(::namespace)

    private fun requireHome() {
        if (!HomeRole.held(context) || !launcher.hasShortcutHostPermission())
            throw HostError("home_role_required", "请先将 Launcher 设为系统默认桌面")
    }

    private fun pinned(user: UserHandle, publisher: String): Map<String, ShortcutInfo> {
        val query = LauncherApps.ShortcutQuery().setPackage(publisher).setQueryFlags(LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
        return launcher.getShortcuts(query, user).orEmpty().associateBy { it.id }
    }

    private fun get(handle: String): Reference {
        val entries = store.values().read(profile, SCOPE, listOf(handle), true).values()
        return Reference.parse(entries[handle] as? String ?: throw HostError("invalid_scope", "此配置没有该快捷方式"))
    }

    fun accept(request: LauncherApps.PinItemRequest): String = PinMutationLock.acquire(context).use {
        requireHome()
        if (!request.isValid) throw HostError("unavailable", "快捷方式固定请求已失效")
        val info = request.shortcutInfo ?: throw HostError("unavailable", "快捷方式固定请求已失效")
        val user = namespace(info.userHandle)
        if (user !in accessible()) throw HostError("profile_unavailable", "资料已锁定或不可用")
        val ref = Reference(user, info.`package`, info.id).encode()
        val handle = String.format(Locale.ROOT, "%016x-%s", System.currentTimeMillis(), UUID.randomUUID())
        val db = store.writableDatabase
        // Journal consent before the Binder call so process death cannot lose an accepted pin.
        db.execSQL("INSERT INTO shortcut_accepts VALUES(?,?,?)", arrayOf(handle, profile, ref))
        if (!request.accept()) {
            db.delete("shortcut_accepts", "handle=?", arrayOf(handle))
            throw HostError("unavailable", "发布方已撤回固定请求")
        }
        finishAccept(profile, handle, ref)
        handle
    }

    private fun finishAccept(target: String, handle: String, ref: String) {
        val db = store.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            ScopedValues(db) { _, _, _, _ -> }.write(target, SCOPE, null, mapOf(handle to ref), emptyList())
            db.delete("shortcut_accepts", "handle=?", arrayOf(handle))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        StorageEvents.publish(context, target, SCOPE, false)
    }

    fun recover() {
        val db = store.writableDatabase
        if (DatabaseUtils.queryNumEntries(db, "shortcut_accepts") == 0L || !HomeRole.held(context)) return
        PinMutationLock.acquire(context).use {
            val profiles = accessible()
            db.rawQuery("SELECT handle,profile,reference FROM shortcut_accepts", null).use { rows ->
                while (rows.moveToNext()) {
                    val text = rows.getString(2)
                    val ref = Reference.parse(text)
                    val user = profiles[ref.user] ?: continue
                    if (ref.id in pinned(user, ref.publisher)) finishAccept(rows.getString(1), rows.getString(0), text)
                    else db.delete("shortcut_accepts", "handle=?", arrayOf(rows.getString(0)))
                }
            }
        }
    }

    fun list(): List<Map<String, Any>> {
        val entries = store.values().read(profile, SCOPE, null, true).values()
        if (entries.isEmpty()) return emptyList()
        requireHome()
        val profiles = accessible()
        val cache = mutableMapOf<Pair<UserHandle, String>, Map<String, ShortcutInfo>>()
        return entries.toSortedMap().map { (handle, text) ->
            val ref = Reference.parse(text as String)
            val user = profiles[ref.user]
            val info = user?.let { cache.getOrPut(it to ref.publisher) { pinned(it, ref.publisher) }[ref.id] }
            buildMap {
                put("handle", handle)
                put("label", info?.shortLabel?.toString() ?: "快捷方式不可用")
                put("enabled", info?.isEnabled == true)
                if (info != null) {
                    put("changedAt", info.lastChangedTimestamp)
                    info.activity?.let {
                        put("component", it.flattenToShortString())
                        put("profile", users.getSerialNumberForUser(user))
                    }
                    info.disabledMessage?.let { put("disabledMessage", it.toString()) }
                }
            }
        }
    }

    private fun resolve(handle: String): ShortcutInfo {
        requireHome()
        val ref = get(handle)
        return accessible()[ref.user]?.let { pinned(it, ref.publisher)[ref.id] }
            ?: throw HostError("shortcut_unavailable", "该位置的快捷方式不可用")
    }

    fun icon(handle: String): ByteArray? = launcher.getShortcutBadgedIconDrawable(resolve(handle), context.resources.displayMetrics.densityDpi)
        ?.let { AppCatalog.iconBytes(context, it) }

    fun launch(handle: String) {
        val info = resolve(handle)
        if (!info.isEnabled) throw HostError("shortcut_disabled", "发布方已停用该快捷方式")
        try {
            launcher.startShortcut(info, null, null)
        } catch (_: ActivityNotFoundException) {
            throw HostError("shortcut_unavailable", "快捷方式已移除或资料已锁定")
        } catch (_: IllegalStateException) {
            throw HostError("shortcut_unavailable", "快捷方式已移除或资料已锁定")
        } catch (_: SecurityException) {
            throw HostError("shortcut_access_denied", "系统已限制该快捷方式的启动")
        }
    }

    fun remove(handle: String) {
        get(handle)
        store.values().write(profile, SCOPE, null, emptyMap<String, Any>(), listOf(handle))
        drain()
    }

    fun drain() {
        val db = store.writableDatabase
        if (DatabaseUtils.queryNumEntries(db, "shortcut_releases") == 0L || !HomeRole.held(context)) return
        PinMutationLock.acquire(context).use {
            val queued = db.rawQuery("SELECT reference FROM shortcut_releases", null).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0)) }
            }
            val profiles = accessible()
            for (text in queued) release(db, profiles, text)
        }
    }

    private fun release(db: SQLiteDatabase, profiles: Map<String, UserHandle>, text: String) {
        val args = arrayOf(text, text, text)
        // A reintroduced reference wins under the same lock used by acceptance and restore.
        if (db.delete("shortcut_releases", "reference=? AND $REFERENCED", args) != 0) return
        val ref = Reference.parse(text)
        val user = profiles[ref.user] ?: return
        try {
            val ids = pinned(user, ref.publisher).keys.toMutableSet()
            if (ids.remove(ref.id)) launcher.pinShortcuts(ref.publisher, ids.toList(), user)
        } catch (_: SecurityException) {
            return
        } catch (_: IllegalStateException) {
            return
        }
        db.delete("shortcut_releases", "reference=? AND NOT $REFERENCED", args)
    }
}
