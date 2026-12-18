package dev.flutterlauncher.home

import org.json.JSONArray
import org.json.JSONObject
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** All calls run under the project's lock. Replay a durable intent before serving another reader. */
class WorkspaceHistory(private val files: WorkspaceFiles, private val state: Path) {
    private val objects = state.resolve("objects")
    private val records = state.resolve("records")
    private val pending = state.resolve("pending.json")

    private fun json(path: Path) = JSONObject(Files.readAllBytes(path).toString(Charsets.UTF_8))

    private fun replace(path: Path, bytes: ByteArray) {
        Files.createDirectories(path.parent)
        val tmp = state.resolve("write.tmp")
        FileOutputStream(tmp.toFile()).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        Files.move(tmp, path, REPLACE_EXISTING, ATOMIC_MOVE)
    }

    private fun save(path: Path, value: JSONObject) = replace(path, value.toString().toByteArray())

    private fun record(id: String?): Path {
        if (!validCheckpointId(id)) throw HostError("invalid_argument", "修改记录 ID 无效")
        return records.resolve(id)
    }

    private fun load(id: String?): JSONObject {
        val path = record(id)
        if (!Files.isRegularFile(path)) throw HostError("checkpoint_missing", "当前项目没有这项修改记录")
        return json(path)
    }

    private fun fresh(label: String?): JSONObject {
        if (label.isNullOrBlank() || label.length > 160) throw HostError("invalid_argument", "请提供 1 至 160 个字符的修改说明")
        val now = System.currentTimeMillis()
        return JSONObject().put("id", "$now-${UUID.randomUUID()}").put("createdMs", now)
            .put("label", label).put("restored", false).put("files", JSONObject())
    }

    private fun summary(point: JSONObject) = mutableMapOf<String, Any>(
        "id" to point.getString("id"), "label" to point.getString("label"), "createdMs" to point.getLong("createdMs"),
        "restored" to point.getBoolean("restored"), "fileCount" to point.getJSONObject("files").length())

    fun checkpoint(label: String?): Map<String, Any> {
        val point = fresh(label)
        save(record(point.getString("id")), point)
        return summary(point)
    }

    fun list(after: String, limit: Int): Map<String, Any?> {
        val items = mutableListOf<Map<String, Any>>()
        if (Files.isDirectory(records)) {
            val paths = Files.newDirectoryStream(records).use { it.sortedDescending() }
            for (path in paths) {
                val id = path.fileName.toString()
                if (after.isNotEmpty() && id >= after) continue
                if (items.size == limit) return WorkspaceFiles.page(items, items.last()["id"] as String)
                items.add(summary(json(path)))
            }
        }
        return WorkspaceFiles.page(items, null)
    }

    private fun objectPath(revision: String): Path {
        if (!digest.matches(revision)) throw IOException("无效的内容摘要")
        return objects.resolve(revision)
    }

    private fun blob(revision: String): ByteArray? =
        if (revision == WorkspaceFiles.ABSENT || revision == EMPTY_DIR) null else WorkspaceFiles.bytes(objectPath(revision))

    private fun store(bytes: ByteArray?): String {
        val revision = WorkspaceFiles.revision(bytes)
        if (bytes != null && !Files.exists(objects.resolve(revision))) replace(objects.resolve(revision), bytes)
        return revision
    }

    // File imports can be much larger than a text edit. Stream both versions
    // through the same journal so interrupted writes and undo still work.
    fun fileRevision(name: String): String {
        reserve(mutableSetOf(), name, mutableMapOf())
        val file = files.resolve(name, false)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw HostError("revision_conflict", "文件已移除或改变")
        return digestFile(file)
    }

    fun replaceFile(name: String, expected: String, input: java.io.InputStream): Map<String, Any> {
        if (fileRevision(name) != expected) throw HostError("revision_conflict", "文件已改变，请重新选择")
        Files.createDirectories(objects)
        val tmp = state.resolve("write.tmp")
        fun storeStream(stream: java.io.InputStream): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            FileOutputStream(tmp.toFile()).use { out ->
                java.security.DigestOutputStream(out, hash).let { stream.copyTo(it, 65536) }
                out.fd.sync()
            }
            val revision = hash.digest().toHexString()
            Files.move(tmp, objectPath(revision), REPLACE_EXISTING, ATOMIC_MOVE)
            return revision
        }
        val after = storeStream(input)
        if (after == expected) return mapOf("changed" to false)
        if (!Files.exists(objectPath(expected))) {
            val before = Files.newInputStream(files.resolve(name, false)).use(::storeStream)
            if (before != expected) throw HostError("revision_conflict", "文件已改变，请重新选择")
        }
        val point = fresh("替换文件")
        point.getJSONObject("files").put(name, change(name, expected, after))
        return commit(point, JSONArray().put(change(name, expected, after))).apply { put("changed", true) }
    }

    private fun revision(path: Path): String {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return WorkspaceFiles.ABSENT
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) return digestFile(path)
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw HostError("invalid_scope", "无效文件")
        return Files.newDirectoryStream(path).use { if (it.iterator().hasNext()) "directory" else EMPTY_DIR }
    }

    private class Edit(val path: String, val before: ByteArray?, val after: ByteArray?, val directory: Boolean = false)

    private fun reserve(seen: MutableSet<String>, name: String, detail: MutableMap<String, Any>) {
        if (name == ".launcher/packages" || name.startsWith(".launcher/packages/"))
            throw HostError("immutable_package", "锁定的包版本只读", detail)
        if (seen.any { it == name || it.startsWith("$name/") || name.startsWith("$it/") }) {
            detail["reason"] = "overlapping_paths"
            throw HostError("invalid_argument", "同批路径不能重复或相互包含", detail)
        }
        seen.add(name)
    }

    private fun editedBytes(edit: Map<*, *>, original: String?, detail: MutableMap<String, Any>): ByteArray? {
        val text = edit["text"]
        val search = edit["oldText"]
        val replacement = edit["newText"]
        when (edit["operation"]) {
            "delete" -> if (edit.size == 3) return null
            "write" -> if (edit.size == 4 && text is String) return text.toByteArray()
            "replace" -> if (edit.size == 5 && search is String && search.isNotEmpty() && replacement is String) {
                val start = original?.indexOf(search) ?: -1
                if (original == null || start < 0 || original.indexOf(search, start + 1) >= 0) {
                    val count = generateSequence(start) { original?.indexOf(search, it + 1) }.takeWhile { it >= 0 }.count()
                    detail["matches"] = count
                    detail["reason"] = when {
                        count > 1 -> "multiple_matches"
                        original?.replace("\r\n", "\n")?.contains(search.replace("\r\n", "\n")) == true -> "line_endings"
                        else -> "not_found"
                    }
                    throw HostError("text_mismatch", "待替换文本须在文件中恰好出现一次", detail)
                }
                if (original.length.toLong() - search.length + replacement.length > WorkspaceFiles.MAX_BYTES)
                    throw HostError("too_large", "文本超过 4 MiB")
                return original.replaceRange(start, start + search.length, replacement).toByteArray()
            }
        }
        throw HostError("invalid_argument", "write 需要 text，replace 需要非空 oldText 和 newText，delete 只需要路径和修订")
    }

    fun apply(id: String?, edits: List<*>, receipt: String? = null): Map<String, Any> {
        if (edits.size !in 1..64) throw HostError("invalid_argument", "一次可修改 1 至 64 个文件")
        val point = if (id == null) fresh("编辑工作副本") else load(id)
        if (point.getBoolean("restored")) throw HostError("checkpoint_closed", "此记录已撤销")
        val tracked = point.getJSONObject("files")
        val generation = files.root.fileName.toString()
        if (receipt != null && (point.has("agentWrites") && point.getString("generation") != generation ||
                !point.has("agentWrites") && tracked.length() > 0))
            throw HostError("checkpoint_closed", "请为本轮修改创建新记录")
        val stale = mutableListOf<Map<String, Any>>()
        val batch = mutableListOf<Edit>()
        val seen = mutableSetOf<String>()
        var size = 0L
        for ((index, edit) in edits.withIndex()) {
            if (edit !is Map<*, *> || edit["path"] !is String || edit["expectedRevision"] !is String)
                throw HostError("invalid_argument", "每项编辑需要 path 和 expectedRevision")
            val name = edit["path"] as String
            val expected = edit["expectedRevision"] as String
            val detail = mutableMapOf<String, Any>("edit" to index + 1, "path" to name, "expectedRevision" to expected)
            reserve(seen, name, detail)
            val file = files.resolve(name, false)
            val directory = edit["operation"] == "rmdir"
            if (directory && (edit.size != 3 || expected != EMPTY_DIR))
                throw HostError("invalid_argument", "移除空目录需要 empty-directory 修订", detail)
            val before = if (directory) null else WorkspaceFiles.bytes(file)
            val current = if (directory) revision(file) else WorkspaceFiles.revision(before)
            detail["actualRevision"] = current
            val trackedRevision = tracked.optJSONObject(name)?.getString("after")
            if (current != expected || trackedRevision != null && current != trackedRevision) {
                if (trackedRevision != null) detail["checkpointRevision"] = trackedRevision
                stale.add(detail)
                continue
            }
            var after: ByteArray? = null
            if (edit["operation"] == "move") {
                val target = edit["destination"]
                if (before == null || edit.size != 4 || target !is String)
                    throw HostError("invalid_argument", "移动需要已有文件和 destination", detail)
                detail["destination"] = target
                reserve(seen, target, detail)
                val destRevision = revision(files.resolve(target, false))
                if (destRevision != WorkspaceFiles.ABSENT || tracked.has(target) && tracked.getJSONObject(target).getString("after") != destRevision) {
                    detail["destinationRevision"] = destRevision
                    throw HostError("revision_conflict", "目标路径已占用或改变", detail)
                }
                batch.add(Edit(target, null, before))
                size += before.size
            } else if (!directory) {
                after = editedBytes(edit, before?.let(WorkspaceFiles::decode), detail)
            }
            if (after != null && after.size > WorkspaceFiles.MAX_BYTES) throw HostError("too_large", "文本超过 4 MiB")
            size += (before?.size ?: 0) + (after?.size ?: 0)
            if (size > 16L * 1024 * 1024) throw HostError("too_large", "单批编辑的内容超过 16 MiB")
            batch.add(Edit(name, before, after, directory))
        }
        if (stale.isNotEmpty()) throw HostError("revision_conflict", "文件修订已改变", mapOf("paths" to stale.map { it.getValue("path") }, "edits" to stale))
        val writes = JSONArray()
        for (edit in batch) {
            val before = if (edit.directory) EMPTY_DIR else store(edit.before)
            val after = store(edit.after)
            if (before == after) continue
            val first = tracked.optJSONObject(edit.path)?.getString("before") ?: before
            if (first == after) tracked.remove(edit.path) else tracked.put(edit.path, change(edit.path, first, after))
            writes.put(change(edit.path, before, after))
        }
        if (writes.length() == 0) return summary(point).apply {
            if (id == null) put("id", "")
            put("changed", false)
            put("revisions", emptyMap<String, String>())
        }
        if (receipt != null || point.has("agentWrites")) {
            val receipts = point.optJSONArray("agentWrites") ?: JSONArray()
            point.put("generation", generation).put("agentWrites", receipts.put(receipt.orEmpty()))
        }
        return commit(point, writes).apply { put("changed", true) }
    }

    private fun change(path: String, before: String, after: String) =
        JSONObject().put("path", path).put("before", before).put("after", after)

    private fun headPath(name: String) = state.resolve("heads").resolve(WorkspaceFiles.revision(name.toByteArray()))
    private fun head(name: String): String {
        val path = headPath(name)
        return if (Files.notExists(path)) "" else Files.readAllBytes(path).decodeToString()
    }

    private fun commit(point: JSONObject, writes: JSONArray): MutableMap<String, Any> {
        // Distinct stamps detect another writer even when it later restores identical bytes.
        val stamp = UUID.randomUUID().toString()
        val tracked = point.getJSONObject("files")
        for (i in 0 until writes.length()) {
            val write = writes.getJSONObject(i)
            val path = write.getString("path")
            write.put("head", stamp)
            if (point.has("agentWrites") && !point.getBoolean("restored")) {
                val previous = point.optJSONObject("heads") ?: JSONObject().also { point.put("heads", it) }
                val mark = previous.optJSONObject(path)
                val current = head(path)
                if (mark != null && mark.getString("after") != current)
                    throw HostError("revision_conflict", "修改记录之间有其他写入：$path")
                if (tracked.has(path)) previous.put(path, change(path, mark?.getString("before") ?: current, stamp))
                else previous.remove(path)
            }
        }
        save(pending, JSONObject().put("point", point).put("writes", writes))
        recover()
        val revisions = (0 until writes.length()).associate { index ->
            val edit = writes.getJSONObject(index)
            edit.getString("path") to edit.getString("after")
        }
        return summary(point).apply { put("revisions", revisions) }
    }

    fun recover() {
        if (!Files.exists(pending)) return
        val journal = json(pending)
        if (journal.has("generation") && journal.getString("generation") != files.root.fileName.toString())
            throw IOException("工作副本已替换，无法继续撤销")
        val writes = journal.getJSONArray("writes")
        for (index in 0 until writes.length()) {
            val edit = writes.getJSONObject(index)
            val target = files.resolve(edit.getString("path"), false)
            val current = revision(target)
            val after = edit.getString("after")
            if (current == after) continue
            if (current != edit.getString("before")) throw IOException("恢复期间文件已在宿主外被修改：" + edit.getString("path"))
            when (after) {
                EMPTY_DIR -> Files.createDirectories(target)
                WorkspaceFiles.ABSENT -> Files.deleteIfExists(target)
                else -> {
                    Files.createDirectories(target.parent)
                    val tmp = state.resolve("write.tmp")
                    FileOutputStream(tmp.toFile()).use { out ->
                        Files.copy(objectPath(after), out)
                        out.fd.sync()
                    }
                    Files.move(tmp, target, REPLACE_EXISTING, ATOMIC_MOVE)
                }
            }
        }
        for (index in 0 until writes.length()) {
            val edit = writes.getJSONObject(index)
            if (edit.has("head")) replace(headPath(edit.getString("path")), edit.getString("head").toByteArray())
        }
        val points = journal.optJSONArray("points") ?: JSONArray().put(journal.getJSONObject("point"))
        for (index in 0 until points.length()) {
            val point = points.getJSONObject(index)
            save(record(point.getString("id")), point)
        }
        Files.delete(pending)
    }

    // Called under the runner project lock for both preview and confirmation.
    // Only the host supplies the receipts, never the model or a conversation archive.
    fun undoAgent(receipts: Map<String, List<String>>, expected: String?): Map<String, Any> {
        fun conflict(path: String): Nothing = throw HostError("revision_conflict", "无法确认修改归属或文件已改变：$path")
        val generation = files.root.fileName.toString()
        val points = JSONArray()
        var replay = expected != null
        val byPath = sortedMapOf<String, MutableList<Pair<JSONObject, JSONObject>>>()
        val identity = JSONArray().put(generation)
        for ((id, tokens) in receipts.toSortedMap()) {
            val point = load(id)
            val stored = point.optJSONArray("agentWrites") ?: conflict(id)
            if (tokens.isEmpty() || tokens.any { it.isBlank() } || stored.length() != tokens.size ||
                tokens.indices.any { stored.getString(it) != tokens[it] } ||
                point.optString("generation") != generation || point.getString("id") != id) conflict(id)
            if (point.getBoolean("restored")) {
                if (!point.optBoolean("agentUndone")) conflict(id)
                if (point.optString("undoToken") != expected) replay = false
                continue
            }
            replay = false
            identity.put(id).put(JSONArray(tokens))
            val tracked = point.getJSONObject("files")
            for (name in tracked.keys()) {
                val mark = point.optJSONObject("heads")?.optJSONObject(name) ?: conflict(name)
                byPath.getOrPut(name) { mutableListOf() }.add(tracked.getJSONObject(name) to mark)
            }
            points.put(point.put("restored", true).put("agentUndone", true))
        }
        val writes = JSONArray()
        val actions = linkedMapOf<String, String>()
        val seen = mutableSetOf<String>()
        for ((name, changes) in byPath) {
            reserve(seen, name, mutableMapOf())
            if (name == ".dart_tool/package_config.json") conflict(name)
            val target = files.resolve(name, false)
            var ancestor = target
            while (ancestor != files.root) {
                if (Files.isSymbolicLink(ancestor)) conflict(name)
                ancestor = ancestor.parent
            }
            val current = revision(target)
            var revision = current
            var stamp = head(name)
            identity.put(name).put(current).put(stamp)
            // Follow the per-file chain, independent of wall clocks and checkpoint creation order.
            while (changes.isNotEmpty()) {
                val link = changes.singleOrNull { it.second.getString("after") == stamp } ?: conflict(name)
                changes.remove(link)
                if (link.first.getString("after") != revision) conflict(name)
                revision = link.first.getString("before")
                stamp = link.second.getString("before")
            }
            if (revision != EMPTY_DIR && revision != WorkspaceFiles.ABSENT &&
                WorkspaceFiles.revision(WorkspaceFiles.bytes(objectPath(revision))) != revision) conflict(name)
            identity.put(revision).put(stamp)
            writes.put(change(name, current, revision).put("head", stamp))
            if (current != revision) actions[name] = when {
                revision == WorkspaceFiles.ABSENT -> "delete"
                current == WorkspaceFiles.ABSENT -> "restore"
                else -> "revert"
            }
        }
        val token = WorkspaceFiles.revision(identity.toString().toByteArray())
        if (expected != null) {
            if (replay && receipts.isNotEmpty()) return mapOf("token" to expected, "actions" to actions)
            if (token != expected) conflict("preview")
            if (points.length() == 0) return mapOf("token" to token, "actions" to actions)
            for (i in 0 until points.length()) points.getJSONObject(i).put("undoToken", token)
            save(pending, JSONObject().put("generation", generation).put("points", points).put("writes", writes))
            recover()
        }
        return mapOf("token" to token, "actions" to actions)
    }

    fun restore(id: String?): Map<String, Any> {
        val point = load(id)
        if (point.getBoolean("restored")) return summary(point).apply { put("revisions", emptyMap<String, String>()) }
        val tracked = point.getJSONObject("files")
        val writes = JSONArray()
        val conflicts = mutableListOf<String>()
        for (name in tracked.keys()) {
            val edit = tracked.getJSONObject(name)
            val expected = edit.getString("after")
            if (revision(files.resolve(name, false)) != expected) conflicts.add(name)
            writes.put(change(name, expected, edit.getString("before")))
        }
        if (conflicts.isNotEmpty()) throw HostError("revision_conflict", "以下文件已改变：" + conflicts.joinToString("、"), mapOf("paths" to conflicts))
        return commit(point.put("restored", true), writes)
    }

    fun diff(id: String?, name: String?): Map<String, Any?> {
        val entries = load(id).getJSONObject("files")
        if (name == null) return mapOf("paths" to entries.keys().asSequence().sorted().toList())
        val edit = entries.optJSONObject(name) ?: throw HostError("not_changed", "此记录中没有此文件")
        val result = mutableMapOf<String, Any?>("path" to name)
        for (side in listOf("before", "after")) {
            val revision = edit.getString(side)
            result[side + "Revision"] = revision
            result[side] = blob(revision)?.let(WorkspaceFiles::decode)
        }
        return result
    }

    private fun diffInput(revision: String): String =
        if (revision == EMPTY_DIR || revision == WorkspaceFiles.ABSENT) "/dev/null" else objectPath(revision).toString()

    fun hunks(id: String?, name: String?, offset: Int, limit: Int): Map<String, Any?> {
        if (name == null) return diff(id, null)
        if (offset < 0 || limit !in 1..32768) throw HostError("invalid_argument", "无效差异游标或分页大小")
        val edit = load(id).getJSONObject("files").optJSONObject(name) ?: throw HostError("not_changed", "检查点没有此文件")
        val before = edit.getString("before")
        val after = edit.getString("after")
        val diff = java.io.File("/system/bin/diff")
        if (!diff.canExecute()) {
            val (page, next) = WorkspaceDiff.page(name, blob(before)?.let(WorkspaceFiles::decode).orEmpty(),
                blob(after)?.let(WorkspaceFiles::decode).orEmpty(), offset, limit)
            return mapOf("path" to name, "beforeRevision" to before, "afterRevision" to after, "hunk" to page, "next" to next)
        }
        val process = ProcessBuilder(diff.path, "-a", "-U", "3", "-L", "a/$name", "-L", "b/$name",
            diffInput(before), diffInput(after)).redirectErrorStream(true).start()
        try {
            return process.inputStream.reader(Charsets.UTF_8).use { reader ->
                var remaining = offset.toLong()
                while (remaining > 0) {
                    val skipped = reader.skip(remaining)
                    if (skipped == 0L) break
                    remaining -= skipped
                }
                val page = CharArray(limit + 2)
                var size = 0
                while (size < page.size) {
                    val count = reader.read(page, size, page.size - size)
                    if (count < 0) break
                    size += count
                }
                var used = minOf(limit, size)
                if (used in 1 until size && page[used - 1].isHighSurrogate()) used += if (used == 1) 1 else -1
                if (size == used && process.waitFor() > 1) throw IOException("无法生成文件差异")
                mapOf("path" to name, "beforeRevision" to before, "afterRevision" to after,
                    "hunk" to page.concatToString(0, used), "next" to if (size > used) offset + used else null)
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException(error)
        } finally {
            process.destroy()
        }
    }

    companion object {
        fun digestFile(path: Path): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hash.update(buffer, 0, n)
                }
            }
            return hash.digest().toHexString()
        }

        private const val EMPTY_DIR = "empty-directory"
        private val digest = Regex("[0-9a-f]{64}")
        private val checkpointId = Regex("[0-9]{13}-[0-9a-f-]{36}")
        @JvmStatic fun validCheckpointId(id: String?): Boolean = id != null && checkpointId.matches(id)

        fun writeArchive(state: Path, archive: Path) {
            ZipOutputStream(Files.newOutputStream(archive).buffered()).use { zip ->
                // Android 8 rejects a ZIP with no entries. This directory is valid even before the first edit.
                zip.putNextEntry(ZipEntry("objects/"))
                zip.closeEntry()
                for (kind in listOf("objects", "records")) {
                    val area = state.resolve(kind)
                    if (!Files.isDirectory(area, NOFOLLOW_LINKS)) continue
                    Files.newDirectoryStream(area).use { entries ->
                        for (entry in entries) {
                            require(Files.isRegularFile(entry, NOFOLLOW_LINKS))
                            zip.putNextEntry(ZipEntry("$kind/${entry.fileName}"))
                            Files.copy(entry, zip)
                            zip.closeEntry()
                        }
                    }
                }
            }
        }

        fun validateArchive(stage: Path) {
            val objects = stage.resolve("objects")
            val records = stage.resolve("records")
            Files.newDirectoryStream(stage).use { roots ->
                require(roots.all { it in setOf(objects, records) && Files.isDirectory(it, NOFOLLOW_LINKS) })
            }
            if (Files.isDirectory(objects)) Files.newDirectoryStream(objects).use { entries ->
                for (file in entries) {
                    require(Files.isRegularFile(file, NOFOLLOW_LINKS))
                    require(file.fileName.toString() == digestFile(file))
                }
            }
            val paths = WorkspaceFiles(stage.resolve("paths"))
            if (Files.isDirectory(records)) Files.newDirectoryStream(records).use { entries ->
                for (file in entries) {
                    val id = file.fileName.toString()
                    require(validCheckpointId(id) && Files.isRegularFile(file, NOFOLLOW_LINKS))
                    val record = JSONObject(Files.readAllBytes(file).toString(Charsets.UTF_8))
                    require(record.getString("id") == id && record.getString("label").length in 1..160)
                    record.getLong("createdMs")
                    record.getBoolean("restored")
                    val changes = record.getJSONObject("files")
                    for (name in changes.keys()) {
                        paths.resolve(name, false)
                        require(name != ".launcher/packages" && !name.startsWith(".launcher/packages/"))
                        val change = changes.getJSONObject(name)
                        require(change.getString("path") == name)
                        for (side in listOf("before", "after")) {
                            val hash = change.getString(side)
                            require(hash == WorkspaceFiles.ABSENT || hash == EMPTY_DIR ||
                                digest.matches(hash) && Files.isRegularFile(objects.resolve(hash), NOFOLLOW_LINKS))
                        }
                    }
                }
            }
        }
    }
}
