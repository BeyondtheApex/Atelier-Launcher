package dev.atelier.launcher

import android.content.Context
import android.database.DatabaseUtils
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

internal class StorageUsage(private val context: Context, private val profile: String, private val project: String) {
    private val files = context.filesDir.toPath()

    private fun bytes(folder: Path): Long {
        if (!Files.isDirectory(folder)) return 0
        return Files.walk(folder).use { entries ->
            entries.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.mapToLong { it.toFile().length() }.sum()
        }
    }
    private fun crops(store: ProfileStore, clear: Boolean): Long {
        val asset = ProfileWallpaper(context, store, profile).read().asset() ?: return 0
        val folder = context.cacheDir.toPath().resolve("wallpaper-crops-v1")
        if (!asset.matches(Regex("[0-9a-f]{64}")) || !Files.isDirectory(folder)) return 0
        return Files.newDirectoryStream(folder, "${asset}_*.jpg").use { entries ->
            entries.sumOf { entry ->
                val size = entry.toFile().length()
                if (!clear || Files.deleteIfExists(entry)) size else 0L
            }
        }
    }
    private fun indexes(clear: Boolean): Long {
        if (ProfileStore.BUILTIN == project) return 0
        var size = 0L
        for (parent in listOf("builds", "jit-builds")) {
            val directory = files.resolve(parent).resolve(project)
            val index = directory.resolve(".index")
            if (!Files.isDirectory(index)) continue
            if (!clear) {
                size += bytes(index)
                continue
            }
            try {
                FileChannel.open(directory.resolve(".compile.lock"), StandardOpenOption.WRITE, StandardOpenOption.CREATE).use { channel ->
                    val lock = channel.tryLock() ?: throw HostError("busy", "项目正在构建，稍后可重试清理")
                    lock.use {
                        size += bytes(index)
                        ShellProjects.removeTree(index)
                    }
                }
            } catch (_: OverlappingFileLockException) { throw HostError("busy", "项目正在构建，稍后可重试清理") }
        }
        return size
    }

    @Throws(IOException::class) fun inspect(instance: String?): Map<String, Any> = ProfileStore(context).use { store ->
        val refs = "SELECT asset FROM asset_refs WHERE profile=?" + if (instance == null) "" else " AND instance=?"
        val scopes = if (instance == null) arrayOf(profile) else arrayOf(profile, instance)
        val originals = DatabaseUtils.longForQuery(store.readableDatabase,
            "SELECT COALESCE(SUM(bytes),0) FROM asset_objects WHERE id IN ($refs)", scopes)
        val index = indexes(false)
        val databases = DatabaseCatalog.Lease(context, profile).use {
            val db = store.writableDatabase
            DatabaseCatalog.migrate(context, db, profile)
            if (instance != null) scopes[1] = ScopedDatabases.component(instance)
            val sql = "SELECT DISTINCT file FROM db_refs WHERE profile=?" + if (instance == null) "" else " AND scope=?"
            db.rawQuery(sql, scopes).use { rows ->
                var total = 0L
                while (rows.moveToNext()) total += files.resolve(rows.getString(0)).toFile().length()
                total
            }
        }
        val wallpaper = ProfileWallpaper(context, store, profile)
        val photo = wallpaper.renderer.assets.resolve(wallpaper.read().asset())
        val db = store.readableDatabase
        val owner = CommonProfiles.owner(db, profile)
        val config = ConfigSize.payload(db, profile, instance) +
            if (owner != profile && (instance == null || CommonProfiles.shared(instance)))
                ConfigSize.payload(db, owner, instance) else 0L
        mapOf("assetBytes" to originals, "wallpaperBytes" to (photo?.length() ?: 0L), "configBytes" to config,
            "databaseBytes" to databases, "sourceBytes" to (if (project != ProfileStore.BUILTIN && ShellProjects(context).installed(project))
                ShellProjects(context).get(project).catalog?.getLong("bytes") ?: bytes(ProjectWorkspace.projects(context).resolve(project)) else 0L),
            "buildBytes" to (listOf("builds", "jit-builds", "formal-builds").sumOf { bytes(files.resolve(it).resolve(project)) } - index).coerceAtLeast(0),
            "cacheBytes" to index + crops(store, false))
    }

    @Throws(IOException::class) fun clear(): Map<String, Any> = ProfileStore(context).use { store ->
        mapOf("freedBytes" to indexes(true) + crops(store, true) + UserAssets.collect(context) + DatabaseCatalog.collect(store))
    }
}
