package dev.flutterlauncher.home

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.stream.Stream

internal class ProjectCompiler(context: Context) {
    private val app = context.applicationContext

    data class Build(private val id: String, val receipt: Path) {
        fun id() = id
    }

    fun latest(project: ShellProjects.Project): Build? {
        val builds = File(app.filesDir, "builds/" + project.id()).toPath()
        val selected = readPointer(project.id(), builds.resolve(".latest"), builds, "aot")
        if (selected != null && BuildManifest.candidate(selected.receipt.parent)) return selected
        return compatibleBuilds(project).use { it.findFirst().orElse(null) }
    }

    fun compatibleBuilds(project: ShellProjects.Project): Stream<Build> {
        val builds = File(app.filesDir, "builds/" + project.id())
        val versions = builds.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }.orEmpty()
        return versions.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name }).stream()
            .filter { BuildManifest.candidate(it.toPath()) }
            .map { build(project.id(), it.name) }
    }

    fun build(projectId: String, buildId: String): Build {
        val project = UUID.fromString(projectId)
        val id = UUID.fromString(buildId).toString()
        return Build(id, app.filesDir.toPath().resolve("builds/$project/$id").resolve(BuildManifest.NAME))
    }

    @Throws(IOException::class)
    fun compile(project: ShellProjects.Project, control: BuildControl): Build {
        val id = UUID.fromString(project.id()).toString()
        val area = if (control.mode == "jit") "jit-builds" else "builds"
        val builds = Files.createDirectories(app.filesDir.toPath().resolve(area).resolve(id))
        return synchronized(locks[Math.floorMod(id.hashCode(), locks.size)]) {
            FileChannel.open(builds.resolve(".compile.lock"), CREATE, WRITE).use { channel ->
                channel.lock().use {
                    Files.newDirectoryStream(builds, ".build-*").use { abandoned ->
                        abandoned.forEach(ShellProjects::removeTree)
                    }
                    control.stage("checking")
                    val current = DraftTransfer(app, id).buildInputs(false)
                    control.inputs(current.entry, current.revision)
                    val result = findRevision(id, builds, current.revision, control.mode)
                        ?: compileFresh(id, builds, current.revision, control)
                    try {
                        Files.write(result.receipt.resolveSibling(".last-used"), byteArrayOf())
                    } catch (_: IOException) { /* Last-use metadata can be regenerated. */ }
                    control.publishing(result.id())
                    writePointer(builds.resolve(".latest"), result)
                    result
                }
            }
        }
    }

    private fun compileFresh(project: String, builds: Path, requested: ByteArray, control: BuildControl): Build {
        val stage = Files.createTempDirectory(builds, ".build-")
        try {
            control.stage("snapshot")
            return DraftTransfer(app, project).withFrozenBuild { inputs, declarations, archive ->
                control.inputs(inputs.entry, inputs.revision)
                if (!inputs.revision.contentEquals(requested)) {
                    findRevision(project, builds, inputs.revision, control.mode)?.let { return it }
                }
                control.stage("preparing")
                val id = control.task
                control.log()
                val started = SystemClock.elapsedRealtimeNanos()
                val transfer = stage.resolve("receipt.tmp")
                val hashes = RunnerBuildClient.compile(app, project, archive, inputs.entry, transfer, control)
                Files.delete(transfer)
                val micros = (SystemClock.elapsedRealtimeNanos() - started) / 1000
                Files.write(stage.resolve("revision.sha256"), inputs.revision)
                declarations.save(stage.resolve("declarations.json"))
                BuildManifest.write(stage, project, inputs.entry, inputs.dataFormat, id, inputs.revision, control.mode, micros, hashes)
                val destination = builds.resolve(id)
                control.publishing(id)
                Files.move(stage, destination, ATOMIC_MOVE)
                val result = Build(id, destination.resolve(BuildManifest.NAME))
                index(builds, inputs.revision, result)
                result
            }
        } finally {
            ShellProjects.removeTree(stage)
        }
    }

    private fun findRevision(project: String, builds: Path, revision: ByteArray, mode: String): Build? {
        val cached = readPointer(project, builds.resolve(".index").resolve(BuildManifest.hex(revision)), builds, mode)
        fun matches(dir: Path) = ProjectRevision.matches(dir, revision) && BuildManifest.candidate(dir, mode) &&
            RunnerBuildFiles.available(app, project, dir.fileName.toString(), mode == "aot")
        if (cached != null && matches(cached.receipt.parent)) return cached
        // Recover an artifact published just before process death.
        Files.newDirectoryStream(builds).use { versions ->
            for (candidate in versions) {
                val id = candidate.fileName.toString()
                if (!id.startsWith(".") && matches(candidate))
                    return artifact(project, builds, id, mode).also { index(builds, revision, it) }
            }
        }
        return null
    }

    private fun artifact(project: String, builds: Path, id: String, mode: String): Build {
        val aot = build(project, id)
        return if (mode == "aot") aot else Build(aot.id(), builds.resolve(aot.id()).resolve(BuildManifest.NAME))
    }

    private fun readPointer(project: String, path: Path, builds: Path, mode: String): Build? = try {
        if (Files.isRegularFile(path) && Files.size(path) == 36L)
            artifact(project, builds, Files.readAllBytes(path).toString(Charsets.US_ASCII), mode)
        else null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        private val locks = Array(32) { Any() }


        private fun index(builds: Path, revision: ByteArray, result: Build) {
            val index = Files.createDirectories(builds.resolve(".index"))
            writePointer(index.resolve(BuildManifest.hex(revision)), result)
        }

        private fun writePointer(path: Path, result: Build) {
            val pending = path.resolveSibling(".pending-pointer")
            Files.write(pending, result.id().toByteArray(Charsets.US_ASCII))
            Files.move(pending, path, REPLACE_EXISTING, ATOMIC_MOVE)
        }

        @JvmStatic @Throws(IOException::class)
        fun packageConfig(project: ShellProjects.Project): Path {
            ProjectNativeDependencies.requireCompatible(nativeIssues(project))
            return project.directory().toPath().toRealPath().resolve(PackageResolution.GRAPH)
        }

        @JvmStatic @Throws(IOException::class)
        fun nativeIssues(project: ShellProjects.Project): List<Map<String, Any>> =
            NativeCatalog.DEPENDENCIES.inspect(project.directory().toPath(), project.name())
    }
}
