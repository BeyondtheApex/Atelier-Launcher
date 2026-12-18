package dev.flutterlauncher.runner

import android.app.Service
import android.content.Intent
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Binder
import android.os.Debug
import android.os.ParcelFileDescriptor
import android.os.Process
import dev.flutterlauncher.contract.IResourceResult
import dev.flutterlauncher.contract.IRunner
import dev.flutterlauncher.contract.RunnerPeer
import dev.flutterlauncher.contract.RunnerResources
import dev.flutterlauncher.contract.ResidentWire
import java.io.File

class RunnerService : Service() {
    private val residentSlots = Array(2) { java.util.concurrent.atomic.AtomicBoolean() }
    private val sources by lazy { BuiltinSources(this) }
    private val worker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
        java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue(4))

    private val compiler = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L,
        java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue(2))

    private fun requireHome() {
        if (Binder.getCallingUid() != RunnerPeer.uid(this, RunnerPeer.HOME))
            throw SecurityException("Unexpected caller")
    }

    private val endpoint = object : IRunner.Stub() {
        override fun openLinkFiles(protocolVersion: Int, project: String, generation: String, ticket: String): android.os.Bundle {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            org.apache.sshd.common.util.io.PathUtils.setUserHomeFolderResolver { filesDir.toPath() }
            return RunnerDrafts(this@RunnerService).withLinkRoot(project, generation) { root, active ->
                RunnerLinkFiles.open(project, root, ticket).apply { putString("generation", active) }
            }
        }

        override fun closeLinkFiles(protocolVersion: Int, ticket: String) {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            RunnerLinkFiles.close(ticket)
        }

        override fun startDart(protocolVersion: Int, project: String, path: String?, source: String?,
                               arguments: Array<out String>, id: String, caller: String, mode: String, owner: IBinder): dev.flutterlauncher.contract.IDartRun {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            RunnerDartRun.restore(this@RunnerService)
            return RunnerDartRun.start(this@RunnerService, owner, id, caller, project, path, source, arguments.toList(), mode)
        }
        override fun listDart(protocolVersion: Int, project: String?, caller: String?): String {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            RunnerDartRun.restore(this@RunnerService)
            return RunnerDartRun.list(this@RunnerService, project, caller)
        }
        override fun findDart(protocolVersion: Int, id: String, project: String?, caller: String?): RunnerDartRun? {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            RunnerDartRun.restore(this@RunnerService)
            return RunnerDartRun.find(id, project, caller)
        }
        override fun setDartLimit(protocolVersion: Int, limit: Int) {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            RunnerDartRun.configure(this@RunnerService, limit)
        }
        override fun startResident(protocolVersion: Int, slot: Int, project: String, session: String, revision: String,
                                   entry: String, sourceBytes: Int, sources: ParcelFileDescriptor,
                                   channel: ParcelFileDescriptor) {
            try {
                requireHome()
                require(protocolVersion == IRunner.PROTOCOL_VERSION) { "protocol_mismatch" }
                require(sourceBytes in 1..IRunner.MAX_AOT_BYTES && sources.statSize == sourceBytes.toLong())
                require(slot in residentSlots.indices)
                check(residentSlots[slot].compareAndSet(false, true)) { "slot_busy" }
                kotlin.concurrent.thread(name = "resident-$slot") {
                    // Keep this session's VM at the importance of its resident compiler while another slot builds.
                    val window = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
                        override fun onServiceDisconnected(name: ComponentName) = Unit
                    }
                    var bound = false
                    try {
                        val service = if (slot == 0) RunnerVmService::class.java else SecondRunnerVmService::class.java
                        bound = applicationContext.bindService(Intent(this@RunnerService, service), window, BIND_AUTO_CREATE)
                        check(bound) { "preview_unavailable" }
                        ResidentFrontend(this@RunnerService, slot, project, session, revision, entry).run(sources, channel)
                    } catch (failure: Exception) {
                        runCatching {
                            java.io.DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(channel.dup())).use {
                                ResidentWire.message(it, ResidentWire.SESSION_ERROR, failure.message.orEmpty())
                            }
                        }
                    } finally {
                        if (bound) applicationContext.unbindService(window)
                        sources.close()
                        channel.close()
                        residentSlots[slot].set(false)
                    }
                }
            } catch (failure: Exception) {
                sources.close()
                channel.closeWithError(failure.message ?: "resident_unavailable")
            }
        }

        override fun sampleResources(protocolVersion: Int, result: IResourceResult) =
            resources(protocolVersion, result, clear = false)

        override fun clearSourceCache(protocolVersion: Int, result: IResourceResult) =
            resources(protocolVersion, result, clear = true)

        private fun resources(protocolVersion: Int, result: IResourceResult, clear: Boolean) {
            requireHome()
            if (protocolVersion != IRunner.PROTOCOL_VERSION) {
                result.onProtocolMismatch(IRunner.PROTOCOL_VERSION)
                return
            }
            worker.execute {
                val sample = RunnerResources().apply {
                    val disk = RunnerDisk()
                    workspaceUsage = emptyArray()
                    try {
                        workspaceUsage = disk.workspace(File(filesDir, "projects"))
                        workspaceDiskBytes = workspaceUsage.sumOf { it.allocated }
                    } catch (_: Exception) {
                        workspaceDiskBytes = -1
                    }
                    try {
                        removedSourceBytes = if (clear) DevelopmentCache.bytes(this@RunnerService, clear = true) else 0
                        cleanableSourceBytes = DevelopmentCache.bytes(this@RunnerService, clear = false)
                        compilerDiskBytes = disk.allocated(File(noBackupFilesDir, "compiler"))
                        cacheDiskBytes = disk.allocated(cacheDir)
                        candidateDiskBytes = disk.allocated(File(noBackupFilesDir, "candidates"))
                        sessionDiskBytes = disk.allocated(File(noBackupFilesDir, "jit-sessions"))
                        stagingDiskBytes = disk.allocated(File(noBackupFilesDir, "compilation"))
                        historyDiskBytes = disk.allocated(File(noBackupFilesDir, "changes"))
                    } catch (_: Exception) {
                        cleanableSourceBytes = -1
                        removedSourceBytes = -1
                        compilerDiskBytes = -1
                        cacheDiskBytes = -1
                    }
                    processes = dev.flutterlauncher.contract.UidMemory.sample(this@RunnerService)
                        .map { it.process }.toTypedArray()
                    RunnerDartRun.restore(this@RunnerService)
                    dartRuns = RunnerDartRun.usage(this@RunnerService, processes)
                    dartActive = dartRuns.size
                    dartPssKb = if (dartRuns.any { it.partial } && dartRuns.none { it.pssKb > 0 }) -1 else dartRuns.sumOf { it.pssKb.coerceAtLeast(0) }
                    dartDiskBytes = if (dartRuns.any { it.diskBytes < 0 }) -1 else dartRuns.sumOf { it.diskBytes }
                    processId = Process.myPid()
                    processPssKb = processes.firstOrNull { it.pid == processId }?.pssKb ?: Debug.getPss()
                    apkBytes = File(applicationInfo.sourceDir).length() +
                        applicationInfo.splitSourceDirs.orEmpty().sumOf { File(it).length() }
                    sampledAtMillis = System.currentTimeMillis()
                }
                try { result.onSample(sample) } catch (_: android.os.RemoteException) {
                    // The requesting manager process can disappear during a sample.
                }
            }
        }

        override fun latestBuildLog(protocolVersion: Int, project: String): String {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            return RunnerCandidates(this@RunnerService, project).latestLog()
        }

        override fun openBuildFile(protocolVersion: Int, project: String, build: String, aot: Boolean, member: Int): ParcelFileDescriptor? {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            return RunnerCandidates(this@RunnerService, project).open(build, aot, member)
        }

        override fun compileProject(protocolVersion: Int, project: String, build: String, aot: Boolean, sourceBytes: Int, entry: String,
                                    sources: ParcelFileDescriptor, reply: ParcelFileDescriptor) {
            submit(protocolVersion, sources, reply) {
                require(sourceBytes in 1..IRunner.MAX_AOT_BYTES && sources.statSize == sourceBytes.toLong())
                RunnerCompiler(this@RunnerService).compile(project, build, sources, entry, aot, reply)
            }
        }

        override fun solvePackages(protocolVersion: Int, operation: String, packageName: String?, constraint: String?,
                                   metadata: ParcelFileDescriptor, reply: ParcelFileDescriptor) {
            submit(protocolVersion, metadata, reply) {
                RunnerCompiler(this@RunnerService).solve(metadata, operation, packageName, constraint, reply)
            }
        }

        override fun packageOperation(protocolVersion: Int, operation: Int, name: String, version: String,
                                      archive: ParcelFileDescriptor?, reply: ParcelFileDescriptor) {
            submit(protocolVersion, archive, reply) {
                PackageLibrary(this@RunnerService).serve(operation, name, version, archive, reply)
            }
        }

        override fun exportSdkPackages(protocolVersion: Int, names: Array<String>, reply: ParcelFileDescriptor) {
            submit(protocolVersion, null, reply) {
                sources.exportPackages(names, reply)
            }
        }

        override fun importProjectDocument(protocolVersion: Int, document: ParcelFileDescriptor, reply: ParcelFileDescriptor) {
            submit(protocolVersion, document, reply) {
                ProjectDocuments.receive(this@RunnerService, document, reply)
            }
        }

        override fun reviewArchive(protocolVersion: Int, review: String, operation: Int,
                                   archive: ParcelFileDescriptor?, reply: ParcelFileDescriptor) {
            submit(protocolVersion, archive, reply) {
                ProjectDocuments.review(this@RunnerService, review, operation, archive, BuildOutput(reply))
            }
        }

        override fun openRender(protocolVersion: Int, project: String, generation: String, filename: String): ParcelFileDescriptor {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION && generation.isNotEmpty())
            return RunnerDrafts(this@RunnerService).withLinkRoot(project, generation) { root, _ ->
                val file = dev.flutterlauncher.home.RenderFiles.path(root, filename)
                ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }

        override fun saveRender(protocolVersion: Int, project: String, generation: String, filename: String, source: ParcelFileDescriptor) {
            source.use {
                requireHome()
                require(protocolVersion == IRunner.PROTOCOL_VERSION && generation.isNotEmpty())
                require(filename.length in 1..100 && filename.matches(Regex("""[\p{L}\p{N} _-]+\.(png|mp4)""")))
                RunnerDrafts(this@RunnerService).withLinkRoot(project, generation) { root, _ ->
                    val kind = if (filename.endsWith(".png")) "images" else "videos"
                    val dest = dev.flutterlauncher.home.WorkspaceFiles(root).resolve("renders/$kind/$filename", false)
                    java.nio.file.Files.createDirectories(dest.parent)
                    val temp = java.nio.file.Files.createTempFile(dest.parent, ".media-", ".part")
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(source.dup()).use { input ->
                            java.nio.file.Files.newOutputStream(temp).use { input.copyTo(it, 65536) }
                        }
                        java.nio.file.Files.move(temp, dest)
                    } finally { java.nio.file.Files.deleteIfExists(temp) }
                }
            }
        }

        override fun draftGeneration(protocolVersion: Int, project: String): String {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            return RunnerDrafts(this@RunnerService).existing(project)
        }

        override fun freezeDraft(protocolVersion: Int, project: String, generation: String, template: Boolean): ParcelFileDescriptor {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            return RunnerDrafts(this@RunnerService).freeze(project, generation, template)
        }

        override fun captureBuildInputs(protocolVersion: Int, project: String, compilerPrefix: ByteArray,
                                        localizationCompiler: String, includeArchive: Boolean): dev.flutterlauncher.contract.DraftBuildInputs {
            requireHome()
            require(protocolVersion == IRunner.PROTOCOL_VERSION)
            require(compilerPrefix.size in 1..512 && localizationCompiler.length <= 128)
            return RunnerDrafts(this@RunnerService).buildInputs(project, compilerPrefix, localizationCompiler, includeArchive)
        }

        override fun draftArchive(protocolVersion: Int, project: String, revision: String, operation: Int,
                                  archive: ParcelFileDescriptor?, reply: ParcelFileDescriptor) {
            submit(protocolVersion, archive, reply) {
                RunnerDrafts(this@RunnerService).transfer(project, revision, operation, archive, BuildOutput(reply))
            }
        }

        private fun submit(protocolVersion: Int, sources: ParcelFileDescriptor?, reply: ParcelFileDescriptor,
                           executor: java.util.concurrent.Executor = compiler, work: () -> Unit) {
            try {
                requireHome()
                if (protocolVersion != IRunner.PROTOCOL_VERSION) throw IllegalArgumentException("protocol_mismatch")
                executor.execute {
                    try {
                        work()
                    } catch (e: Exception) {
                        runCatching { reply.closeWithError(e.message?.take(512) ?: "generator_failure") }
                    } finally {
                        sources?.close()
                        reply.close()
                    }
                }
            } catch (e: Exception) {
                sources?.close()
                reply.closeWithError(when (e) {
                    is SecurityException -> "identity_mismatch"
                    is IllegalArgumentException -> "protocol_mismatch"
                    else -> "busy"
                })
            }
        }

        override fun workspaceChange(protocolVersion: Int, project: String, operation: String, arguments: ParcelFileDescriptor,
                                     reply: ParcelFileDescriptor) {
            // SFTP editor saves and text tools should not wait behind an unrelated AOT compiler.
            val executor = if (operation == "workspace.replaceFile" || operation.startsWith("files.") ||
                operation == "changes.list" || operation == "changes.checkpoint" || operation == "project.summary") worker else compiler
            submit(protocolVersion, arguments, reply, executor) {
                val response = try {
                    RunnerDrafts(this@RunnerService).change(project, operation, arguments)
                } catch (error: dev.flutterlauncher.home.HostError) {
                    org.json.JSONObject().put("error", error.code).put("message", error.message)
                        .put("details", org.json.JSONObject.wrap(error.details))
                }
                ParcelFileDescriptor.AutoCloseOutputStream(reply.dup()).bufferedWriter().use { it.write(response.toString()) }
            }
        }

        override fun readDraft(protocolVersion: Int, project: String, operation: Int, path: String, after: String,
                               query: String, limit: Int, revisions: Boolean, reply: ParcelFileDescriptor) {
            submit(protocolVersion, null, reply, worker) {
                val response = try {
                    val value = RunnerDrafts(this@RunnerService).read(project, operation, path, after, query, limit, revisions)
                    org.json.JSONObject().put("value", org.json.JSONObject(value))
                } catch (error: Exception) {
                    org.json.JSONObject().put("error", dev.flutterlauncher.home.HostError.from(error).code)
                }
                ParcelFileDescriptor.AutoCloseOutputStream(reply.dup()).bufferedWriter().use { it.write(response.toString()) }
            }
        }

        override fun readBuiltin(protocolVersion: Int, operation: Int, path: String, after: String, query: String,
                                 limit: Int, revisions: Boolean, reply: ParcelFileDescriptor) {
            try {
                requireHome()
                if (protocolVersion != IRunner.PROTOCOL_VERSION) {
                    reply.closeWithError("protocol_mismatch")
                    return
                }
                worker.execute {
                    try {
                        sources.write(operation, path, after, query, limit, revisions, reply)
                    } catch (e: Exception) {
                        runCatching { reply.closeWithError("runner_failure") }
                    } finally {
                        reply.close()
                    }
                }
            } catch (e: Exception) {
                reply.closeWithError(if (e is SecurityException) "identity_mismatch" else "busy")
            }
        }
    }

    override fun onDestroy() {
        RunnerLinkFiles.closeAll()
        compiler.shutdown()
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent) = endpoint
}
