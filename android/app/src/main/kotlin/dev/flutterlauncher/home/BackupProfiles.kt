package dev.flutterlauncher.home

import android.content.ComponentName
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Process
import android.os.UserManager
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Portable profile rows are exported from one SQLite snapshot. Android grants and IDs stay local. */
internal object BackupProfiles {
    data class Options(@get:JvmName("personal") val personal: Boolean, @get:JvmName("settings") val settings: Boolean,
                       @get:JvmName("instances") val instances: Boolean, @get:JvmName("photos") val photos: Boolean)
    data class Summary(@get:JvmName("profiles") val profiles: Int, @get:JvmName("widgets") val widgets: Int,
                       @get:JvmName("values") val values: Int, @get:JvmName("photos") val photos: Set<String>,
                       @get:JvmName("assets") val assets: Set<String>, @get:JvmName("databases") val databases: Set<String>)

    private fun owner(context: Context) = requireNotNull(context.getSystemService(UserManager::class.java)).getSerialNumberForUser(Process.myUserHandle())

    private fun BufferedWriter.emit(row: JSONObject) {
        write(row.toString())
        newLine()
    }

    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun write(context: Context, project: String, options: Options, destination: Path): Summary {
        val photos = mutableSetOf<String>()
        val assets = mutableSetOf<String>()
        var profiles = 0
        var widgets = 0
        var values = 0
        val owner = owner(context)
        val fields = BackupFields(options, owner)
        ProfileStore(context).use { store ->
            Files.newBufferedWriter(destination).use { out ->
                BackupDatabases(store).use { databases ->
                    databases.pin(project, options)
                    val db = store.readableDatabase
                    if (Build.VERSION.SDK_INT >= 35) db.beginTransactionReadOnly() else db.beginTransactionNonExclusive()
                    try {
                        for (profile in store.forProject(project)) {
                            val id = profile.id()
                            out.emit(JSONObject().put("type", "profile").put("name", profile.name()).put(DataFormat.KEY, ProfileFormats.current(db, id)))
                            profiles++
                            values += writeScopes(db, id, fields, photos, out)
                            BackupAssets.write(context, db, id, options, destination.parent, out, assets)
                            databases.writeRows(db, id, options, out)
                            for (widget in WidgetPlacements(store, id).list()) {
                                if (widget.state == "bindingNew") continue
                                out.emit(JSONObject().put("type", "widget").put("key", widget.key).put("provider", widget.provider)
                                    .put("owner", widget.user == owner).put("label", widget.label).put("height", widget.height))
                                widgets++
                            }
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    return Summary(profiles, widgets, values, photos, assets, databases.save(destination.parent))
                }
            }
        }
    }

    private fun writeScopes(db: SQLiteDatabase, profile: String, fields: BackupFields, photos: MutableSet<String>, out: BufferedWriter): Int {
        var count = 0
        db.rawQuery("SELECT instance,revision FROM scope_revisions WHERE profile=? ORDER BY instance", arrayOf(profile)).use { scopes ->
            while (scopes.moveToNext()) {
                val instance = scopes.getString(0)
                if (!fields.includesScope(instance)) continue
                out.emit(JSONObject().put("type", "scope").put("instance", instance).put("revision", scopes.getLong(1)))
                db.rawQuery("SELECT name,value,kind FROM scope_values WHERE profile=? AND instance=? ORDER BY name", arrayOf(profile, instance)).use { rows ->
                    while (rows.moveToNext()) {
                        val value = fields.encode(instance, rows.getString(0), rows.getString(1), rows.getInt(2), photos) ?: continue
                        out.emit(value)
                        count++
                    }
                }
            }
        }
        return count
    }

    /** Bound each JSON record before allocating a whole line, including an unterminated last line. */
    private class Rows(private val reader: BufferedReader) {
        private val block = CharArray(8192)
        private var offset = 0
        private var size = 0

        fun next(): String? {
            val text = StringBuilder()
            while (size >= 0) {
                if (offset == size) {
                    size = reader.read(block)
                    offset = 0
                    if (size < 0) break
                }
                val start = offset
                while (offset < size && block[offset] != '\n') offset++
                if (text.length + offset - start > 2 * 1024 * 1024) throw IOException("备份配置行过大")
                text.append(block, start, offset - start)
                if (offset < size) {
                    offset++
                    return text.toString()
                }
            }
            return if (text.isEmpty()) null else text.toString()
        }
    }

    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun read(context: Context, input: Path, project: String, db: SQLiteDatabase?, restored: Map<String, String>): Summary =
        read(context, input, project, project, db, restored)

    @JvmStatic @Throws(IOException::class, JSONException::class)
    fun read(context: Context, input: Path, request: String, project: String, db: SQLiteDatabase?, restored: Map<String, String>): Summary {
        val owner = owner(context)
        val photos = mutableSetOf<String>()
        val assets = mutableSetOf<String>()
        val databases = mutableSetOf<String>()
        var profiles = 0
        var widgets = 0
        var values = 0
        var position = 0
        var profile: String? = null
        var instance: String? = null
        val iconDigests = mutableMapOf<String, String>()
        val iconRevisions = mutableMapOf<String, String>()
        fun verifyIcons() {
            if (iconDigests != iconRevisions) throw IOException("备份图标与修订不匹配")
            iconDigests.clear()
            iconRevisions.clear()
        }
        Files.newBufferedReader(input).use { reader ->
            val rows = Rows(reader)
            while (true) {
                val row = JSONObject(rows.next() ?: break)
                val type = row.getString("type")
                if (type != "value" && (iconDigests.isNotEmpty() || iconRevisions.isNotEmpty())) verifyIcons()
                if (type == "profile") {
                    val name = row.getString("name")
                    if (name.isEmpty()) throw IOException("缺少配置名称")
                    val id = if (profiles == 0) "project-$request" else UUID.randomUUID().toString()
                    profile = id
                    profiles++
                    instance = null
                    position = 0
                    val format = DataFormat.read(row)
                    if (db != null) {
                        db.execSQL("INSERT INTO profiles VALUES(?,?,?)", arrayOf(id, project, name))
                        ProfileFormats.set(db, id, format)
                    }
                    continue
                }
                val id = profile ?: throw IOException("配置记录缺少所属桌面")
                when (type) {
                    "scope" -> {
                        val scope = row.getString("instance")
                        instance = scope
                        if (scope.isNotEmpty()) ScopedValues.instance(scope)
                        val revision = row.getLong("revision")
                        if (revision < 0 || revision == Long.MAX_VALUE) throw IOException("存储修订无效")
                        db?.execSQL("INSERT INTO scope_revisions VALUES(?,?,?)", arrayOf<Any>(id, scope, revision))
                    }
                    "value" -> {
                        val scope = instance ?: throw IOException("备份中的键值无效")
                        val key = row.getString("key")
                        val kind = row.getInt("kind")
                        val text = if (key == "pins" && scope.isEmpty() && row.has("pins")) BackupFields.restoredPins(row.getJSONArray("pins"), owner) else row.getString("text")
                        if (scope == PinnedShortcuts.SCOPE) PinnedShortcuts.validateStored(key, text, kind)
                        if (IconSets.owns(scope)) {
                            IconSets.validateStored(scope, key, text, kind)
                            if (key.startsWith("rev:")) iconRevisions[key.substring(4)] = text
                            if (kind == 1) iconDigests[key] = WorkspaceFiles.revision(text.toByteArray(Charsets.UTF_8))
                        }
                        if (key.isEmpty() || key.length > 256 || '\u0000' in key || text.length > 262144 || kind !in 0..1)
                            throw IOException("备份中的键值无效")
                        if (kind == 1) {
                            val parser = JSONTokener(text)
                            parser.nextValue()
                            if (parser.nextClean() != '\u0000') throw IOException("备份中的 JSON 值无效")
                        }
                        if (scope.isEmpty() && key == "wallpaperAsset" && text.matches(Regex("[0-9a-f]{64}"))) photos.add(text)
                        db?.execSQL("INSERT INTO scope_values VALUES(?,?,?,?,?)", arrayOf<Any>(id, scope, key, text, kind))
                        values++
                    }
                    "database" -> {
                        instance = null
                        BackupDatabases.readRow(row, id, db, input.parent, databases, restored)
                    }
                    "asset" -> {
                        instance = null
                        BackupAssets.read(context, db, id, row, input.parent, assets)
                    }
                    "widget" -> {
                        instance = null
                        val key = row.getString("key")
                        val provider = row.getString("provider")
                        val height = row.getInt("height")
                        if (UUID.fromString(key).toString() != key || ComponentName.unflattenFromString(provider) == null || height <= 0)
                            throw IOException("小组件位置或提供方无效")
                        db?.execSQL("INSERT INTO widget_layout(profile,placement,provider,user,label,state,height,sort_index) VALUES(?,?,?,?,?,'unbound',?,?)",
                            arrayOf<Any>(id, key, provider, if (row.getBoolean("owner")) owner else -1L, row.getString("label"), height, position))
                        position++
                        widgets++
                    }
                    else -> throw IOException("无法识别的备份配置记录：$type")
                }
            }
        }
        verifyIcons()
        return Summary(profiles, widgets, values, photos, assets, databases)
    }
}
