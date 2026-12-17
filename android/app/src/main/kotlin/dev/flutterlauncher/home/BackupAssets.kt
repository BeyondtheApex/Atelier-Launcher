package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The archive keeps one immutable file per digest and scoped references in its JSONL rows. */
internal object BackupAssets {
    private val digestPattern = Regex("[0-9a-f]{64}")

    @JvmStatic fun write(context: Context, db: SQLiteDatabase, profile: String, options: BackupProfiles.Options,
                         archive: Path, rows: BufferedWriter, captured: MutableSet<String>) {
        if (!options.instances && !options.personal) return
        val objects = context.filesDir.toPath().resolve("asset-objects")
        db.rawQuery("SELECT instance,asset,name,mime FROM asset_refs WHERE profile=? ORDER BY instance,asset",
            arrayOf(profile)).use { cursor ->
            while (cursor.moveToNext()) {
                val instance = cursor.getString(0)
                if (instance.isEmpty() && !options.personal) continue
                val digest = cursor.getString(1)
                if (captured.add(digest)) {
                    val directory = Files.createDirectories(archive.resolve("assets"))
                    ProjectBackups.linkOrCopy(objects.resolve(digest), directory.resolve(digest))
                }
                val row = JSONObject().put("type", "asset").put("instance", instance).put("id", digest)
                    .put("name", cursor.getString(2)).put("mime", cursor.getString(3))
                rows.write(row.toString())
                rows.newLine()
            }
        }
    }

    @JvmStatic fun read(context: Context, db: SQLiteDatabase?, profile: String, row: JSONObject, archive: Path,
                        captured: MutableSet<String>) {
        val digest = row.getString("id")
        if (!digestPattern.matches(digest)) throw IOException("用户资产摘要无效")
        val instance = row.getString("instance")
        if (instance.isNotEmpty()) ScopedValues.instance(instance)
        val name = row.getString("name")
        val mime = row.getString("mime")
        val saved = archive.resolve("assets").resolve(digest)
        val first = captured.add(digest)
        if (first && !Files.isRegularFile(saved)) throw IOException("备份缺少引用的用户资产：$digest")
        if (db == null) return
        if (first) {
            val directory = Files.createDirectories(context.filesDir.toPath().resolve("asset-objects"))
            val target = directory.resolve(digest)
            db.execSQL("INSERT OR IGNORE INTO asset_objects VALUES(?,?)", arrayOf(digest, Files.size(saved)))
            if (!Files.exists(target)) {
                try {
                    Files.createLink(target, saved)
                } catch (failure: Exception) {
                    if (failure !is IOException && failure !is UnsupportedOperationException) throw failure
                    Files.newInputStream(saved).use { input ->
                        ImportedFile.read(input, directory, 100L * 1024 * 1024).use { file ->
                            if (file.digest != digest) throw IOException("用户资产内容校验失败")
                            file.publish()
                        }
                    }
                }
            }
        }
        db.execSQL("INSERT INTO asset_refs VALUES(?,?,?,?,?)", arrayOf(profile, instance, digest, name, mime))
    }
}
