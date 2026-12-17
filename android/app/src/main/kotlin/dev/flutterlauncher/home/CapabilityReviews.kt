package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.TreeMap

/** Each device-local review records the exact operations and contributing packages. */
internal object CapabilityReviews {
    @JvmStatic fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE capability_reviews(project TEXT NOT NULL, digest TEXT NOT NULL, scope TEXT NOT NULL, PRIMARY KEY(project,digest))")
        db.execSQL("CREATE TABLE legacy_capability_builds(project TEXT NOT NULL,build TEXT NOT NULL,PRIMARY KEY(project,build))")
    }

    @JvmStatic fun migrate(db: SQLiteDatabase) {
        create(db)
        db.execSQL("INSERT OR IGNORE INTO legacy_capability_builds SELECT project,build FROM deployment WHERE slot IN ('active','previous') AND build<>''")
        db.execSQL("INSERT OR IGNORE INTO legacy_capability_builds SELECT p.project,b.build FROM profile_builds b JOIN profiles p ON p.id=b.profile WHERE b.build<>''")
    }

    fun accept(context: Context, project: String, caps: ShellCapabilities) = save(context, project, caps, true)
    fun remember(context: Context, project: String, caps: ShellCapabilities) = save(context, project, caps, false)

    private fun save(context: Context, project: String, caps: ShellCapabilities, newest: Boolean) {
        val scope = caps.scope()
        ProfileStore(context).use { store ->
            val conflict = if (newest) "REPLACE" else "IGNORE"
            store.writableDatabase.execSQL("INSERT OR $conflict INTO capability_reviews VALUES(?,?,?)", arrayOf(project, digest(scope), scope))
        }
    }

    private fun digest(scope: String) = WorkspaceFiles.revision(scope.toByteArray(Charsets.UTF_8))

    @JvmStatic @Throws(IOException::class)
    fun additions(db: SQLiteDatabase, project: String, build: String?, caps: ShellCapabilities): Map<String, List<String>> {
        val sources = caps.sources()
        if (project == ProfileStore.BUILTIN || sources.isEmpty()) return emptyMap()
        if (build != null) db.rawQuery("SELECT 1 FROM legacy_capability_builds WHERE project=? AND build=?", arrayOf(project, build)).use {
            if (it.moveToFirst()) return emptyMap()
        }
        db.rawQuery("SELECT 1 FROM capability_reviews WHERE project=? AND digest=?", arrayOf(project, digest(caps.scope()))).use {
            if (it.moveToFirst()) return emptyMap()
        }
        try {
            val prior = db.rawQuery("SELECT scope FROM capability_reviews WHERE project=? ORDER BY rowid DESC LIMIT 1", arrayOf(project)).use {
                if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
            }
            val added = TreeMap<String, List<String>>()
            for ((operation, contributors) in sources) {
                val owners = contributors.toMutableList()
                prior.optJSONArray(operation)?.let { accepted ->
                    for (index in 0 until accepted.length()) owners.remove(accepted.getString(index))
                }
                if (owners.isNotEmpty()) added[operation] = owners
            }
            return added
        } catch (invalid: JSONException) { throw IOException("已确认的能力记录损坏", invalid) }
    }

    fun require(context: Context, project: String, build: String?, caps: ShellCapabilities) {
        ProfileStore(context).use { store ->
            if (additions(store.readableDatabase, project, build, caps).isNotEmpty())
                throw HostError("review_required", "请先在管理页确认此版本新增的能力及来源")
        }
    }

    fun built(context: Context, project: String, build: String): ShellCapabilities {
        val receipt = ProjectCompiler(context).build(project, build).receipt
        if (!BuildManifest.candidate(receipt.parent)) throw IOException("请先为当前引擎重新编译")
        return ShellCapabilities.load(receipt.resolveSibling("declarations.json"))
    }
}
