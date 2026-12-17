package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

/** Resolve in scratch space and publish the reviewed portable manifests through the workspace journal. */
internal class PackageResolution @JvmOverloads constructor(
    private val context: Context,
    private val workspace: ProjectWorkspace,
    bundledBase: JSONObject? = null,
    private val commitChanges: ((ProjectOperation) -> Map<*, *>)? = null
) {
    companion object {
        const val STATE = ProjectPackageLock.STATE
        const val GRAPH = ".dart_tool/package_config.json"

        fun forProject(context: Context, project: String, operation: String, name: String?, constraint: String?,
                       preview: Boolean, expected: String?): MutableMap<String, Any?> =
            DraftTransfer.locked(context, project) { transfer ->
                val stage = Files.createTempDirectory(context.cacheDir.toPath(), "package-plan-")
                val added = mutableListOf<String>()
                var committed = false
                try {
                    val requested = if (operation == "packages.link") mapOf("name" to requireNotNull(name)) else emptyMap()
                    val links = transfer.metadata("packages.prepareLinks", requested).getJSONArray("added")
                    for (index in 0 until links.length()) added.add(links.getString(index))
                    val root = Files.createDirectory(stage.resolve("source"))
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(transfer.freeze()).use { ProjectArchive.extract(it, root) }
                    val workspace = ProjectWorkspace(root, stage.resolve("history"))
                    PackageResolution(context, workspace, commitChanges = transfer::invokeLocked)
                        .run(operation, name, constraint, preview, expected).also {
                            if (!preview) {
                                committed = true
                                transfer.metadata("packages.pruneLinks")
                            }
                        }
                } finally {
                    ShellProjects.removeTree(stage)
                    if (!committed && added.isNotEmpty()) transfer.metadata("packages.pruneLinks", mapOf("only" to added))
                }
            }
    }

    // Pub canonicalizes /data/data and /data/user/0 before returning its package locations.
    private val root = workspace.files.root.toRealPath()
    private val library = LocalPackages(context)
    private val previous = if (Files.exists(root.resolve(STATE))) {
        OfflinePub.json(root.resolve(STATE)).also {
            if (it.optInt("version") != 1 || it.optJSONObject("base") == null || it.optJSONObject("shared") == null)
                throw IOException("本地包锁文件损坏或版本不受支持")
        }
    } else JSONObject()
    private val locked = previous.optJSONObject("shared") ?: JSONObject()
    private val base = previous.optJSONObject("base") ?: bundledBase ?: run {
        val lock = root.resolve("pubspec.lock")
        JSONObject().put("graph", OfflinePub.json(root.resolve(GRAPH)))
            .put("lock", if (Files.isRegularFile(lock)) JSONObject(DartPackageSpec.readYaml(lock)) else JSONObject())
    }
    private val selected = sortedMapOf<String, LocalPackages.Release>()
    private val bundledCandidates = mutableMapOf<Path, String>()

    private data class ResolvedGraph(
        val config: JSONObject,
        val declarations: Map<String, Set<String>>,
        val sources: Map<String, Set<String>>,
        val bundled: Map<String, Path>
    )
    private data class ManifestChanges(val shared: JSONObject, val edits: List<Map<String, Any>>)

    @Throws(IOException::class, JSONException::class)
    fun run(operation: String, name: String?, constraint: String?, preview: Boolean, expected: String?): MutableMap<String, Any?> =
        OfflinePub(context, root).use { pub ->
            val overrides = userOverrides()
            val sdk = ProjectSdkDependency.find(root, overrides, name)
            if (operation == "packages.link") {
                val source = root.resolve("packages").resolve(DartPackageSpec.name(name))
                val spec = DartPackageSpec(source, false)
                pub.candidate(source, "path", spec.version, null, null)
            }
            prepare(pub, overrides, sdk)
            val solved = pub.solve(operation, name, constraint)
            val project = WorkspaceManifest.read(root)
            val graph = portableGraph(pub, solved, project.name)
            val changes = changes(pub, graph.config, overrides, sdk, operation, name, constraint)
            val result = review(changes, graph, project.name)
            if (preview) return@use result
            if (expected != null && expected != result["plan"])
                throw HostError("revision_conflict", "依赖或工作副本已改变，请重新查看解析结果")
            if (commitChanges == null) {
                SourceProjectImport.materialize(context, graph.bundled)
                selected.values.forEach(::materialize)
                if (changes.edits.isNotEmpty()) result["change"] = workspace.history.apply(null, changes.edits)
            } else if (changes.edits.isNotEmpty()) {
                val revision = WorkspaceRevision.read(root, byteArrayOf(), "").toHexString()
                val pins = selected.mapValues { (_, item) -> mapOf("version" to item.version(), "digest" to item.digest()) }
                val paths = graph.bundled.mapValues { (_, metadata) -> root.relativize(metadata).toString() }
                result["change"] = commitChanges(ProjectOperation("packages.applyResolution",
                    mapOf("revision" to revision, "packages" to pins, "bundled" to paths, "edits" to changes.edits)))
            }
            result
        }

    private fun prepare(pub: OfflinePub, overrides: Map<String, Any?>, sdk: ProjectSdkDependency?) {
        val available = library.list().associateByTo(linkedMapOf()) { it.name() + "@" + it.version() }
        for (name in locked.keys()) {
            val info = locked.getJSONObject(name)
            val version = info.getString("version")
            val digest = info.getString("digest")
            val source = ProjectPackageLock.mirror(root, name, digest)
            val key = "$name@$version"
            val existing = available[key]
            if (existing != null && existing.digest() != digest)
                throw HostError("version_conflict", "项目与本地库包含内容不同的 $name $version")
            if (ProjectPackageLock.digest(source) != digest)
                throw HostError("integrity_error", "锁定包内容已改变：$name")
            available[key] = LocalPackages.Release(name, version, digest, source, existing?.info() ?: info)
        }
        seed(pub, available, sdk)
        for (release in available.values) {
            if (sdk == null || release.name() != ProjectSdkDependency.NAME) pub.libraryCandidate(release)
        }
        sdk?.stage(pub)
        pub.overrides(overrides)
        val lock = pub.project.resolve("pubspec.lock")
        if (previous.has("pubLock")) OfflinePub.write(lock, previous.getString("pubLock"))
        else if (Files.isRegularFile(root.resolve("pubspec.lock"))) Files.copy(root.resolve("pubspec.lock"), lock)
    }

    private fun portableGraph(pub: OfflinePub, solved: JSONObject, projectName: String): ResolvedGraph {
        val graph = solved.getJSONArray("packages")
        val specs = sortedMapOf<String, DartPackageSpec>()
        val declarations = sortedMapOf<String, MutableSet<String>>()
        val sources = sortedMapOf<String, MutableSet<String>>()
        val needed = sortedMapOf<String, Path>()
        val config = pub.project.resolve(GRAPH).toUri()
        for (index in 0 until graph.length()) {
            val item = graph.getJSONObject(index)
            val name = item.getString("name")
            val path = File(config.resolve(item.getString("rootUri"))).toPath().normalize()
            var actual = root
            var portable = root
            if (path != pub.project) {
                pub.unsupported[path]?.let { throw HostError("unsupported_source", "$name：$it") }
                val candidate = pub.sources[path] ?: throw IOException("解析器返回了未知的包位置：$name")
                actual = candidate.source
                portable = actual
                if (candidate.local != null) {
                    val release = library.fetchSelected(candidate.local, pub.temp)
                    actual = release.source()
                    selected[name] = release
                    portable = ProjectPackageLock.mirror(root, name, release.digest())
                } else if (actual in bundledCandidates) {
                    if (bundledCandidates[actual] != ProjectRevision.ENGINE)
                        throw IOException("该项目需要其他引擎版本中的内置包：$name")
                    needed[name] = actual
                    portable = actual.resolve("source")
                }
            }
            val spec = DartPackageSpec(actual, false)
            specs[name] = spec
            for (cap in spec.capabilities()) {
                declarations.getOrPut(cap) { sortedSetOf() }.add(if (actual == root) projectName else name)
                sources.getOrPut(cap) { sortedSetOf() }.add(if (actual == root) "壳" else "包 · $name")
            }
            val relative = root.relativize(portable).toString().replace(File.separatorChar, '/')
            try {
                item.put("rootUri", URI(null, null, if (relative.isEmpty()) "../" else "../$relative/", null).toASCIIString())
            } catch (invalid: URISyntaxException) {
                throw IOException("包路径无效", invalid)
            }
        }
        val original = DartPackageSpec(root, false)
        original.nativeRequirement()?.let { throw HostError("native_required", "${original.name} 需要 APK 内置 Android 实现：$it") }
        // pub add can change the scratch manifest's direct dependencies.
        specs[original.name] = DartPackageSpec(pub.project, false)
        ProjectNativeDependencies.requireCompatible(NativeCatalog.DEPENDENCIES.issues(original.name, specs, needed.keys))
        return ResolvedGraph(JSONObject().put("configVersion", 2).put("packages", graph), declarations, sources, needed)
    }

    private fun text(path: Path) = WorkspaceFiles.decode(WorkspaceFiles.bytes(path) ?: throw IOException("缺少文件：${path.fileName}"))

    private fun changes(pub: OfflinePub, portable: JSONObject, userOverrides: MutableMap<String, Any?>,
                        sdk: ProjectSdkDependency?, operation: String, name: String?, constraint: String?): ManifestChanges {
        val lock = pub.project.resolve("pubspec.lock")
        val pubLock = text(lock)
        val overrides = DartPackageSpec.mapping(userOverrides["dependency_overrides"])
        if (sdk != null) {
            sdk.restoreManifest(pub)
            overrides[ProjectSdkDependency.NAME] = sdk.declaration()
        }
        val shared = JSONObject()
        for (release in selected.values) {
            val relative = root.relativize(ProjectPackageLock.mirror(root, release.name(), release.digest())).toString()
            pub.stageOverride(release, Paths.get(relative))
            overrides[release.name()] = mapOf("path" to relative)
            shared.put(release.name(), release.info())
        }
        if (overrides.isNotEmpty()) userOverrides["dependency_overrides"] = overrides
        val overrideText = if (userOverrides.isEmpty()) null else JSONObject(userOverrides).toString(2).replace("\\/", "/") + "\n"
        var portableLock = pubLock
        if (selected.isNotEmpty() || sdk != null) {
            OfflinePub.write(pub.project.resolve("pubspec_overrides.yaml"), requireNotNull(overrideText))
            if (sdk != null) pub.solve(operation, name, constraint) else pub.solve("packages.resolve", null, null)
            portableLock = text(lock)
        }
        val state = JSONObject().put("version", 1).put("base", base).put("shared", shared).put("pubLock", pubLock)
        if (sdk != null) state.put("sdkOverride", JSONObject(sdk.declaration()))
        val edits = buildList {
            fun edit(path: String, value: String?) {
                val before = WorkspaceFiles.bytes(workspace.files.resolve(path, false))
                if (before.contentEquals(value?.toByteArray())) return
                val row = linkedMapOf<String, Any>("path" to path, "operation" to if (value == null) "delete" else "write",
                    "expectedRevision" to WorkspaceFiles.revision(before))
                if (value != null) row["text"] = value
                add(row)
            }
            edit("pubspec.yaml", text(pub.project.resolve("pubspec.yaml")))
            edit(GRAPH, portable.toString(2) + "\n")
            edit("pubspec.lock", portableLock)
            edit("pubspec_overrides.yaml", overrideText)
            edit(STATE, state.toString(2) + "\n")
        }
        return ManifestChanges(shared, edits)
    }

    private fun review(changes: ManifestChanges, graph: ResolvedGraph, projectName: String): MutableMap<String, Any?> {
        val config = root.resolve(GRAPH)
        val before = if (Files.isRegularFile(config)) ShellCapabilities.fromProject(root, projectName, config).sources() else emptyMap()
        val added = (graph.declarations.keys - before.keys).sorted()
        val removed = (before.keys - graph.declarations.keys).sorted()
        val origins = graph.declarations.mapValues { it.value.toList() }
        val additions = graph.sources.mapValues { (cap, owners) -> owners.filterNot { it in before[cap].orEmpty() } }
            .filterValues { it.isNotEmpty() }
        val review = JSONArray().put(JSONArray(changes.edits)).put(JSONObject(origins)).put(JSONObject(additions))
            .put(JSONArray(removed)).put(JSONArray(added))
        return linkedMapOf("changed" to changes.edits.isNotEmpty(), "packages" to HostOperations.value(changes.shared),
            "addedCapabilities" to added, "removedCapabilities" to removed, "declarations" to origins,
            "addedSources" to additions, "plan" to WorkspaceFiles.revision(review.toString().toByteArray()))
    }

    private fun seed(pub: OfflinePub, available: MutableMap<String, LocalPackages.Release>, sdk: ProjectSdkDependency?) {
        val packages = base.getJSONObject("graph").getJSONArray("packages")
        val locks = base.getJSONObject("lock").optJSONObject("packages")
        for (index in 0 until packages.length()) {
            val item = packages.getJSONObject(index)
            val name = item.getString("name")
            if (sdk != null && name == ProjectSdkDependency.NAME) continue
            var source = ProjectPackageLock.resolveDirectory(root.resolve(GRAPH).toUri(), item.getString("rootUri"), root)
            if (source == root) continue
            if (item.has("bundledEngine")) {
                val complete = source.resolve("source")
                if (Files.isDirectory(complete)) source = complete else bundledCandidates[source] = item.getString("bundledEngine")
            }
            val row = locks?.optJSONObject(name)
            if (row == null) {
                pub.candidate(source, "hosted", DartPackageSpec(source, false).version, null, null)
                continue
            }
            pub.candidate(source, row.getString("source"), row.getString("version"), row.optJSONObject("description")?.optString("sha256", null), null)
            if (item.optBoolean("hostSdk") && name == ProjectSdkDependency.NAME && row.getString("source") == "path")
                available.getOrPut(name + "@" + row.getString("version")) { LocalPackages.describeSource(source) }
        }
    }

    private fun userOverrides(): MutableMap<String, Any?> {
        val file = root.resolve("pubspec_overrides.yaml")
        if (!Files.exists(file)) return linkedMapOf()
        val fields = DartPackageSpec.readYaml(file)
        val overrides = DartPackageSpec.mapping(fields["dependency_overrides"])
        previous.optJSONObject("sdkOverride")?.let {
            if (HostOperations.value(it) == overrides[ProjectSdkDependency.NAME]) overrides.remove(ProjectSdkDependency.NAME)
        }
        for (name in locked.keys()) {
            val dir = ProjectPackageLock.mirror(root, name, locked.getJSONObject(name).getString("digest"))
            if (mapOf("path" to root.relativize(dir).toString()) == overrides[name]) overrides.remove(name)
        }
        if (overrides.isEmpty()) fields.remove("dependency_overrides") else fields["dependency_overrides"] = overrides
        return fields
    }

    private fun materialize(release: LocalPackages.Release) {
        val destination = ProjectPackageLock.mirror(root, release.name(), release.digest())
        if (Files.isDirectory(destination)) {
            if (ProjectPackageLock.digest(destination) != release.digest())
                throw HostError("integrity_error", "已锁定的源码被修改：${release.name()}")
            return
        }
        Files.createDirectories(destination.parent)
        val stage = Files.createTempDirectory(context.cacheDir.toPath(), "package-copy-")
        try {
            PackageSources.copy(release.source(), stage)
            if (ProjectPackageLock.digest(stage) != release.digest()) throw HostError("integrity_error", "包内容校验失败：${release.name()}")
            Files.move(stage, destination, ATOMIC_MOVE)
        } finally {
            ShellProjects.removeTree(stage)
        }
    }
}
