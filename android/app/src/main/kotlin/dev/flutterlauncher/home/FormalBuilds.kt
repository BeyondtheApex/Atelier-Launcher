package dev.flutterlauncher.home

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.CRC32

/** A build ID names one immutable private copy. Only a separately confirmed deployment can boot it. */
internal object FormalBuilds {
    private const val LIMIT = 512L * 1024 * 1024
    private val members = listOf(BuildManifest.NAME, "declarations.json", "revision.sha256", "libapp.so", ProjectAssets.FILENAME)

    @JvmStatic fun createReviews(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE formal_build_reviews(project TEXT NOT NULL, build TEXT NOT NULL, " +
            "digest TEXT NOT NULL, confirmed_ms INTEGER NOT NULL, PRIMARY KEY(project,build))")
    }

    // The caller commits the user's review and the pending deployment in one transaction.
    @JvmStatic fun recordReview(db: SQLiteDatabase, project: String, build: String, digest: String): Boolean {
        db.execSQL("INSERT OR IGNORE INTO formal_build_reviews(project,build,digest,confirmed_ms) VALUES(?,?,?,?)",
            arrayOf<Any>(project, build, digest, System.currentTimeMillis()))
        return hasReview(db, project, build, digest)
    }

    @JvmStatic fun reviewed(db: SQLiteDatabase, directory: Path): Boolean {
        val manifest = directory.resolve(BuildManifest.NAME)
        if (!Files.isRegularFile(manifest, NOFOLLOW_LINKS) || Files.size(manifest) > 16384) return false
        val digest = WorkspaceFiles.revision(Files.readAllBytes(manifest))
        return hasReview(db, directory.parent.fileName.toString(), directory.fileName.toString(), digest)
    }

    private fun hasReview(db: SQLiteDatabase, project: String, build: String, digest: String): Boolean =
        db.rawQuery("SELECT 1 FROM formal_build_reviews WHERE project=? AND build=? AND digest=?", arrayOf(project, build, digest))
            .use { it.moveToFirst() }

    @JvmStatic fun directory(context: Context, project: String, build: String): Path {
        require(UUID.fromString(project).toString() == project && UUID.fromString(build).toString() == build)
        return context.filesDir.toPath().resolve("formal-builds").resolve(project).resolve(build)
    }

    @Synchronized fun prepare(context: Context, project: String, build: String): String {
        val target = directory(context, project, build)
        val parent = Files.createDirectories(target.parent)
        FileChannel.open(parent.resolve(".lock"), CREATE, WRITE).use { channel ->
            channel.lock().use {
                val staging = parent.resolve(".incoming")
                ShellProjects.removeTree(staging)
                if (!Files.exists(target, NOFOLLOW_LINKS)) {
                    val source = ProjectCompiler(context).build(project, build).receipt.parent
                    val copy = Files.createDirectories(staging.resolve(project).resolve(build))
                    try {
                        copyMembers(context, project, build, source, copy)
                        if (!BuildManifest.compatible(copy)) throw IOException("Invalid AOT build")
                        verifyAssets(copy.resolve(ProjectAssets.FILENAME))
                        ShellCapabilities.load(copy.resolve("declarations.json"))
                        Files.move(copy, target, ATOMIC_MOVE)
                    } finally {
                        ShellProjects.removeTree(staging)
                    }
                }
                if (!BuildManifest.compatible(target)) throw IOException("Invalid stored AOT build")
                return WorkspaceFiles.revision(Files.readAllBytes(target.resolve(BuildManifest.NAME)))
            }
        }
    }

    private fun copyMembers(context: Context, project: String, build: String, source: Path, copy: Path) {
        var remaining = LIMIT
        val buffer = ByteArray(65536)
        for (name in members) {
            val path = source.resolve(name)
            val destination = copy.resolve(name).toFile()
            val member = when (name) {
                "libapp.so" -> dev.flutterlauncher.contract.IRunner.CANDIDATE_CODE
                ProjectAssets.FILENAME -> dev.flutterlauncher.contract.IRunner.CANDIDATE_ASSETS
                else -> null
            }
            val stream = if (member == null) {
                if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > remaining)
                    throw IOException("Invalid build member: $name")
                Files.newInputStream(path, NOFOLLOW_LINKS)
            } else RunnerBuildFiles.input(context, project, build, true, member)
            stream.use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        remaining -= size
                        if (remaining < 0) throw IOException("Build exceeds 512 MiB")
                        output.write(buffer, 0, size)
                    }
                    output.fd.sync()
                }
            }
            if (!destination.setReadOnly()) throw IOException("Cannot protect build member: $name")
        }
    }

    private fun verifyAssets(archive: Path) {
        ZipFile(archive.toFile()).use { zip ->
            val names = mutableSetOf<String>()
            if (zip.size() > 50000) throw IOException("Too many asset entries")
            val buffer = ByteArray(65536)
            var remaining = LIMIT
            for (entry in zip.entries()) {
                val name = entry.name
                if (!name.startsWith("assets/flutter_assets/") || name.length > 1024 || '\\' in name ||
                    name.any { it.code < 32 } || name.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                    !names.add(name) || entry.size !in 0..remaining) throw IOException("Invalid Flutter asset")
                val crc = CRC32()
                var bytes = 0L
                zip.getInputStream(entry).use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        bytes += count
                        if (bytes > entry.size) throw IOException("Invalid asset length")
                        crc.update(buffer, 0, count)
                    }
                }
                if (bytes != entry.size || crc.value != entry.crc) throw IOException("Incomplete asset")
                remaining -= bytes
            }
            if ("assets/flutter_assets/AssetManifest.bin" !in names) throw IOException("Missing Flutter asset manifest")
        }
    }
}
