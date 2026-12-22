package dev.atelier.launcher

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.graphics.drawable.Drawable
import android.os.Build
import org.json.JSONException
import org.json.JSONObject

/** Vector sources and their fallback routes share the profile's scoped-value transaction. */
internal class IconSets(private val db: SQLiteDatabase, private val values: ScopedValues, private val binding: String) {
    private val profile get() = if (db.path == ":memory:" || binding.startsWith("draft-")) binding else CommonProfiles.ICONS
    private val owner get() = CommonProfiles.owner(db, binding)
    fun defaultSource() = values.read(owner, CommonProfiles.LIBRARY, listOf("iconSource"), true).values()["iconSource"] as? String ?: "system"
    constructor(store: ProfileStore, profile: String) : this(store.readableDatabase, store.values(), profile)

    fun routes() = IconRoutes(values.read(owner, SELECTION, null, true).values())

    private fun listSets(): List<String> = db.rawQuery("SELECT DISTINCT instance FROM scope_values " +
        "WHERE profile=? AND instance GLOB 'launcher-icon-set/*' ORDER BY instance", arrayOf(profile)).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0).removePrefix(PREFIX)) }
    }

    @JvmRecord data class Artwork(val revision: String, val drawable: Drawable)

    fun revisions(set: String): Map<String, String> {
        if (set.isEmpty()) return emptyMap()
        return db.rawQuery("SELECT name,value FROM scope_values WHERE profile=? AND instance=? AND name GLOB 'rev:*'",
            arrayOf(profile, PREFIX + set)).use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getString(0).substring(4), rows.getString(1)) }
        }
    }

    fun revision(set: String, packageName: String): String {
        if (set.isEmpty()) return ""
        val key = "rev:$packageName"
        return values.read(profile, PREFIX + set, listOf(key), true).values()[key] as? String ?: ""
    }

    fun resolve(set: String, packageName: String): Artwork? {
        if (set.isEmpty()) return null
        try {
            return db.rawQuery("SELECT v.value,r.value FROM scope_values v JOIN scope_values r " +
                "ON r.profile=v.profile AND r.instance=v.instance AND r.name='rev:'||v.name " +
                "WHERE v.profile=? AND v.instance=? AND v.name=?", arrayOf(profile, PREFIX + set, packageName)).use { row ->
                if (!row.moveToFirst()) null else Artwork(row.getString(1),
                    VectorArtwork.parse(HostOperations.value(JSONObject(row.getString(0))) as Map<*, *>))
            }
        } catch (_: JSONException) { throw HostError("storage_corrupt", "图标源数据损坏") }
    }

    fun handle(method: String, args: Map<*, *>, systemLabel: String, packs: () -> List<Map<String, String>>): Any {
        when (method) {
            "iconSets.list" -> return mapOf("sets" to listSets(), "profileId" to owner)
            "iconSets.sources" -> {
                val choices = buildList {
                    add(mapOf("id" to "system", "label" to systemLabel))
                    for (pack in packs()) add(mapOf("id" to "apk:${pack.getValue("package")}", "label" to pack.getValue("label")))
                    for (set in listSets()) add(mapOf("id" to "set:$set", "label" to set))
                }
                return mapOf("sources" to choices, "rules" to routes().rules.map { (source, fallback) ->
                    mapOf("source" to source, "fallback" to fallback)
                })
            }
            "iconSets.setFallback" -> {
                val source = args["source"] as? String ?: throw HostError("invalid_argument", "无效的图标来源")
                val fallback = args["fallback"] as? String ?: throw HostError("invalid_argument", "无效的替补来源")
                val target = fallback.ifEmpty { IconRoutes.SYSTEM }
                IconRoutes.validate(source, target)
                if (fallback.isNotEmpty() && (source.startsWith("set:") || fallback.startsWith("set:"))) {
                    val sets = listSets()
                    if (listOf(source, fallback).any { it.startsWith("set:") && it.substring(4) !in sets })
                        throw HostError("invalid_argument", "找不到目标图标集")
                }
                routes().checkFallback(source, target)
                if (fallback.isEmpty()) values.write(owner, SELECTION, null, emptyMap<String, Any>(), listOf(source))
                else values.write(owner, SELECTION, null, mapOf(source to fallback), emptyList())
                return mapOf("source" to source, "fallback" to fallback)
            }
        }
        val set = name(args["set"] as? String)
        val scope = PREFIX + set
        if (method == "iconSets.entries") {
            val entries = db.rawQuery("SELECT name FROM scope_values WHERE profile=? AND instance=? AND name GLOB 'rev:*' " +
                "AND name>? ORDER BY name LIMIT 101", arrayOf(profile, scope, "rev:" + (args["after"]?.toString() ?: ""))).use { rows ->
                buildList { while (rows.moveToNext()) add(rows.getString(0).substring(4)) }
            }
            return mapOf("packages" to entries.take(100), "next" to if (entries.size > 100) entries[99] else "")
        }
        val app = pkg(args["package"] as? String)
        val key = "rev:$app"
        return when (method) {
            "iconSets.get" -> {
                val stored = values.read(profile, scope, listOf(app, key), false).values()
                if (stored.isEmpty()) emptyMap<String, Any>()
                else {
                    if (app !in stored || key !in stored) throw HostError("storage_corrupt", "图标源和修订不匹配")
                    mapOf("artwork" to stored[app], "revision" to stored[key])
                }
            }
            "iconSets.copy", "iconSets.move" -> {
                val dest = PREFIX + name(args["toSet"] as? String)
                val destApp = pkg(args["toPackage"] as? String)
                val stored = values.read(profile, scope, listOf(app, key), false).values()
                if (stored.size != 2) throw HostError("invalid_argument", "找不到源图标")
                if (values.read(profile, dest, listOf(destApp), false).values().isNotEmpty())
                    throw HostError("invalid_argument", "目标已有图标")
                values.write(profile, dest, null, mapOf(destApp to stored[app], "rev:$destApp" to stored[key]), emptyList())
                if (method == "iconSets.move") remove(set, app)
                mapOf("package" to destApp, "revision" to stored[key])
            }
            "iconSets.remove" -> { remove(set, app); mapOf("package" to app) }
            "iconSets.put" -> {
                val expected = args["expectedRevision"]
                if (expected != null && expected != revision(set, app))
                    throw HostError("revision_conflict", "图标已更改，请重新打开后编辑")
                val art = args["artwork"] as Map<*, *>
                val json = ScopedValues.encodedJson(art)
                if (json.length > 65536) throw HostError("invalid_argument", "单个图标源超过 64 Ki 字符")
                VectorArtwork.parse(art)
                val revision = WorkspaceFiles.revision(json.toByteArray())
                values.write(profile, scope, null, mapOf(app to art, key to revision), emptyList())
                mapOf("revision" to revision, "package" to app)
            }
            else -> throw HostError("unsupported", method)
        }
    }

    private fun remove(set: String, app: String) {
        val scope = PREFIX + set
        values.write(profile, scope, null, emptyMap<String, Any>(), listOf(app, "rev:$app"))
        if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM scope_values WHERE profile=? AND instance=?)",
                arrayOf(profile, scope)) != 0L) return
        val source = "set:$set"
        val keys = routes().rules.filter { (key, value) -> value == source || key == source }.keys
        for (chunk in keys.chunked(256)) values.write(owner, SELECTION, null, emptyMap<String, Any>(), chunk)
    }

    companion object {
        const val SELECTION = "launcher-icon-fallbacks"
        const val PREFIX = "launcher-icon-set/"
        @JvmStatic fun owns(instance: String?) = instance == SELECTION || instance?.startsWith(PREFIX) == true
        @JvmStatic fun name(raw: String?): String {
            if (raw.isNullOrBlank() || raw.length > 80 || raw.trim() != raw || raw.any(Character::isISOControl))
                throw HostError("invalid_argument", "图标集名称需要 1–80 个字符")
            return raw
        }
        @JvmStatic fun pkg(raw: String?): String {
            if (raw == null || raw.length > 240 || !raw.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)*")))
                throw HostError("invalid_argument", "需要有效的 Android 应用包名")
            return raw
        }
        @JvmStatic @Throws(JSONException::class) fun validateStored(scope: String, key: String, text: String, kind: Int) {
            if (scope == SELECTION) {
                if (kind != 0) throw HostError("invalid_argument", "无效图标集设置")
                IconRoutes.validate(key, text)
            } else {
                name(scope.substring(PREFIX.length))
                if (key.startsWith("rev:")) {
                    pkg(key.substring(4))
                    if (kind != 0 || !text.matches(Regex("[a-f0-9]{64}"))) throw HostError("invalid_argument", "无效图标修订")
                } else {
                    pkg(key)
                    if (kind != 1 || text.length > 65536) throw HostError("invalid_argument", "无效矢量源")
                    VectorArtwork.parse(HostOperations.value(JSONObject(text)) as Map<*, *>)
                }
            }
        }

        @JvmStatic fun invoke(context: Context, project: String, bound: String?, method: String, args: Map<*, *>): Any =
            ProfileStore(context).use { store ->
                val db = store.writableDatabase
                val requested = args["profileId"] as? String
                if (bound != null && requested != null && bound != requested)
                    throw HostError("invalid_scope", "只能访问当前桌面配置的图标集")
                val id = bound ?: requested ?: store.forProject(project).let { choices ->
                    val active = store.active()
                    choices.firstOrNull { it.id() == active }?.id() ?: choices.firstOrNull()?.id()
                    ?: throw HostError("profile_missing", "请先运行项目或指定配置")
                }
                val changed = linkedSetOf<Pair<String,String>>()
                if (Build.VERSION.SDK_INT >= 35 && method in ProjectTools.READ_ONLY) db.beginTransactionReadOnly()
                else db.beginTransactionNonExclusive()
                val result = try {
                    db.rawQuery("SELECT 1 FROM profiles p WHERE p.id=? AND p.project=? AND " +
                        "(EXISTS(SELECT 1 FROM formal_profiles WHERE id=p.id) OR EXISTS(SELECT 1 FROM previews WHERE draft=p.id))",
                        arrayOf(id, project)).use { if (!it.moveToFirst()) throw HostError("invalid_scope", "配置不属于当前项目") }
                    val sets = IconSets(db, ScopedValues(db) { target, scope, _, _ -> changed.add(target to scope) }, id)
                    sets.handle(method, args, context.getString(R.string.icons_system)) { IconPacks(context).list() }
                        .also { db.setTransactionSuccessful() }
                } finally { db.endTransaction() }
                for ((target, scope) in changed) CommonProfiles.notify(context, db, target, scope, false)
                result
            }
    }
}
