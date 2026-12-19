package dev.flutterlauncher.home

import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Package management is a local UI. Only snapshots cross the application boundary. */
class SourcePackagesActivity : ComponentActivity() {
    private val runner by lazy { DraftTransfer(applicationContext, ProfileStore.BUILTIN) }
    private var items by mutableStateOf(listOf<String>())
    private var busy by mutableStateOf(false)
    private var notice by mutableStateOf("")
    private var selected by mutableStateOf("")
    private var dialog by mutableStateOf("")
    private var files by mutableStateOf(mapOf<String, ByteArray>())
    private var newFile by mutableStateOf(false)
    private var path by mutableStateOf("")
    private var editorText by mutableStateOf("")
    private var history by mutableStateOf("")
    private var changes by mutableStateOf("")
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runJob {
            ZipOutputStream(requireNotNull(contentResolver.openOutputStream(uri))).use { zip ->
                for ((name, bytes) in files) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            uri.lastPathSegment.orEmpty()
        }
    }
    private val loadZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runJob {
            val root = Files.createTempDirectory(cacheDir.toPath(), "package-import-")
            try {
                requireNotNull(contentResolver.openInputStream(uri)).use { ProjectArchive.extract(it, root) }
                val spec = DartPackageSpec(root, false)
                val source = mutableMapOf<String, String>()
                Files.walk(root).use { paths -> paths.filter { Files.isRegularFile(it) }.forEach {
                    source[root.relativize(it).toString()] = WorkspaceFiles.decode(Files.readAllBytes(it))
                } }
                runner.metadata("packages.createShared", mapOf("name" to spec.name, "files" to source))
                spec.name
            } finally { SharedSources.deleteTree(root) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val window = WorkspaceWindow(this) { Content() }
        window.action(R.drawable.studio_plus, R.string.shared_create, true) { if (!busy) dialog = "new" }
        window.action(R.drawable.studio_download, R.string.ui_import_package_zip, false) {
            if (!busy) loadZip.launch(arrayOf("application/zip"))
        }
        ManagerWindow.installShell(this, window)
        runJob { "" }
    }

    private fun runJob(next: String = "", task: () -> String) {
        if (busy) return
        busy = true
        dialog = ""
        notice = ""
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val message = task()
                    val entries = runner.metadata("packages.shared").getJSONArray("packages")
                    message to List(entries.length()) { entries.getJSONObject(it).getString("name") }
                }
                items = result.second
                notice = result.first
                dialog = next
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = e.localizedMessage ?: e.javaClass.simpleName }
            finally { busy = false }
        }
    }

    private fun snapshot(): Map<String, ByteArray> {
        val rows = runner.metadata("sources.snapshot", mapOf("name" to selected)).getJSONObject("files")
        return rows.keys().asSequence().associateWith { Base64.decode(rows.getString(it), Base64.DEFAULT) }
    }

    private fun open(name: String) {
        selected = name
        runJob("package") {
            files = snapshot()
            val uses = mutableListOf<String>()
            val projects = ShellProjects(applicationContext).list().associate { it.id() to it.name() } +
                (ProfileStore.BUILTIN to getString(R.string.ui_built_in_portrait_desktop))
            for ((id, title) in projects) {
                val rows = DraftTransfer(applicationContext, id).metadata("packages.shared").getJSONArray("packages")
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    if (row.getString("name") != name) continue
                    val roles = listOfNotNull("YAML".takeIf { row.optBoolean("used") },
                        getString(R.string.shared_active).takeIf { row.optBoolean("linked") })
                    if (roles.isNotEmpty()) uses.add(title + " · " + roles.joinToString(" / "))
                }
            }
            uses.joinToString("\n")
        }
    }

    private fun patch(file: String, text: String?) = runJob("package") {
        val edit = mutableMapOf("path" to file, "expectedRevision" to WorkspaceFiles.revision(files[file]),
            "operation" to if (text == null) "delete" else "write")
        if (text != null) edit["text"] = text
        runner.metadata("sources.patch", mapOf("name" to selected, "edits" to listOf(edit)))
        files = snapshot()
        file
    }

    private val repo get() = noBackupFilesDir.toPath().resolve("package-git").resolve(DartPackageSpec.name(selected))
    private var scanToken = ""
    private fun git(message: String? = null) = runJob("git") {
        val root = Files.createTempDirectory(cacheDir.toPath(), "source-git-")
        try {
            val current = snapshot()
            for ((name, bytes) in current) {
                require(".git" !in name.split('/'))
                val file = WorkspaceFiles(root).resolve(name, false)
                Files.createDirectories(file.parent)
                Files.write(file, bytes)
            }
            Files.createDirectories(repo.parent)
            if (!Files.isRegularFile(repo.resolve(".git/HEAD"))) GitNative.call("init", repo, "main")
            fun scan() = GitNative.call("scan", repo, root.toString()).split('\u0000').dropLast(1)
            var rows = scan()
            if (!message.isNullOrBlank()) {
                if (scanToken != rows.first()) throw HostError("revision_conflict", "源码已经改变，请重新查看")
                val paths = rows.drop(2).chunked(2).map { it.first() }.distinct()
                if (paths.isNotEmpty()) {
                    GitNative.call("stage", repo, root.toString(), scanToken, *paths.toTypedArray())
                    GitNative.call("commit", repo, root.toString(), scan().first(), "Launcher", "launcher@localhost", message)
                    rows = scan()
                }
            }
            scanToken = rows.first()
            changes = rows.drop(2).joinToString("\n")
            history = GitNative.call("history", repo, "30").split('\u0000').dropLast(1).chunked(6)
                .joinToString("\n") { it.first().take(8) + "  " + it[3] }
            files = current
            ""
        } finally { SharedSources.deleteTree(root) }
    }

    @Composable private fun Content() {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (notice.isNotEmpty()) Text(notice)
            WorkspaceSection(R.string.shared_title) {
                WorkspaceRow(R.drawable.studio_plus, stringResource(R.string.shared_create),
                    stringResource(R.string.shared_help), { if (!busy) dialog = "new" })
                items.forEach { name ->
                    WorkspaceRow(R.drawable.studio_box, name, "Dart", { if (!busy) open(name) })
                }
            }
        }
        if (dialog.isEmpty()) return
        val close = { dialog = "" }
        var input by remember(dialog) { mutableStateOf("") }
        WorkspaceDialog(onDismissRequest = close, title = { Text(if (dialog == "new") stringResource(R.string.shared_create) else selected) },
            confirmButton = { Close(close) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    when (dialog) {
                        "package" -> {
                            if (notice.isNotBlank()) Text(notice)
                            Row {
                                TextButton({ dialog = "copy" }) { Text("复制") }
                                TextButton({ export.launch("$selected.zip") }) { Text("导出 ZIP") }
                                TextButton({ git() }) { Text("Git") }
                                TextButton({ dialog = "delete" }) { Text("删除") }
                            }
                            TextButton({ newFile = true; path = ""; editorText = ""; dialog = "edit" }) { Text("＋ 新建文件") }
                            for (file in files.keys.sorted()) TextButton({
                                runCatching { WorkspaceFiles.decode(files.getValue(file)) }.onSuccess {
                                    newFile = false
                                    path = file
                                    editorText = it
                                    dialog = "edit"
                                }.onFailure { notice = "仅支持编辑文本文件" }
                            }) { Text(file) }
                        }
                        "git" -> {
                            Text("Git · main")
                            if (changes.isNotEmpty()) {
                                OutlinedTextField(input, { input = it }, label = { Text("提交说明") })
                                Button({ git(input.trim()) }, enabled = input.isNotBlank()) { Text("提交全部改动到本机") }
                                Text(changes.take(50000))
                            } else Text("没有未提交的修改")
                            Text(history)
                        }
                        "new", "copy" -> {
                            OutlinedTextField(input, { input = it }, label = { Text("新包名") }, singleLine = true)
                            val copy = dialog == "copy"
                            Button({ runJob {
                                if (copy) runner.metadata("sources.copy", mapOf("name" to selected, "newName" to input.trim()))
                                else runner.metadata("packages.createShared", mapOf("name" to input.trim()))
                                input.trim()
                            } }, enabled = input.isNotBlank()) { Text(if (copy) "复制" else "创建") }
                        }
                        "edit" -> {
                            OutlinedTextField(path, { path = it }, readOnly = !newFile, singleLine = true, label = { Text("相对路径") })
                            OutlinedTextField(editorText, { editorText = it }, modifier = Modifier.fillMaxWidth(), minLines = 6, maxLines = 18)
                            Row {
                                Button({ patch(path, editorText) }, enabled = path.isNotBlank() && (!newFile || path !in files)) { Text("保存") }
                                if (!newFile && path in files && path != "pubspec.yaml") TextButton({ dialog = "remove" }) { Text("删除文件") }
                            }
                        }
                        "remove" -> TextButton({ patch(path, null) }) { Text("确认删除 $path") }
                        "delete" -> {
                            Text("永久删除 $selected 的源码和本地 Git 历史？")
                            TextButton({ runJob {
                                runner.metadata("packages.removeShared", mapOf("name" to selected))
                                SharedSources.deleteTree(repo)
                                getString(R.string.shared_deleted, selected)
                            } }) { Text(stringResource(R.string.shared_delete)) }
                        }
                    }
                }
            })
    }
}
