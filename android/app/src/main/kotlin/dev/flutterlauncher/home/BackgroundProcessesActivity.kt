package dev.flutterlauncher.home

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import org.json.JSONObject

class BackgroundProcessesActivity : ComponentActivity() {
    private var settings by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shell = WorkspaceWindow(this) { Processes() }
        shell.menuAction(R.drawable.studio_sliders, R.string.bg_settings) { settings = true }
        ManagerWindow.installShell(this, shell)
    }

    @Composable private fun Processes() {
        var snapshot by remember { mutableStateOf<JSONObject?>(null) }
        var failure by remember { mutableStateOf("") }
        var connectionIssue by remember { mutableStateOf<Int?>(null) }
        var selected by rememberSaveable { mutableStateOf(intent.getStringExtra("run")) }
        val scope = rememberCoroutineScope()
        suspend fun refresh() {
            snapshot = withContext(Dispatchers.IO) { RunnerDartClient.directory(this@BackgroundProcessesActivity) }
        }
        LaunchedEffect(Unit) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    try { refresh(); failure = ""; connectionIssue = null }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        snapshot = null
                        failure = e.localizedMessage.orEmpty()
                        connectionIssue = when ((e as? HostError)?.code) {
                            "runner_bind_rejected" -> R.string.runner_bind_rejected
                            "runner_unavailable" -> R.string.runner_unavailable
                            else -> null
                        }
                    }
                    delay(1500)
                }
            }
        }
        val rows = snapshot?.getJSONArray("runs")
        val runs = (0 until (rows?.length() ?: 0)).map { rows!!.getJSONObject(it) }
        val row = runs.find { it.getString("run") == selected }
        BackHandler(selected != null) { selected = null }
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val issue = connectionIssue
            if (issue != null) RunnerConnectionHelp(issue)
            else if (failure.isNotEmpty()) Text(failure)
            if (snapshot == null && failure.isEmpty()) LinearProgressIndicator()
            snapshot?.let { Text(stringResource(R.string.bg_capacity, it.getInt("active"), it.getInt("limit"))) }
            if (selected != null) {
                TextButton(onClick = { selected = null }) { Text(stringResource(R.string.ui_back)) }
                if (row == null) Text(stringResource(R.string.bg_gone))
                else key(selected) { Console(row) }
            } else {
                if (snapshot != null && runs.isEmpty()) Text(stringResource(R.string.bg_empty))
                LazyColumn { items(runs, key = { it.getString("run") }) { item ->
                    WorkspaceRow(R.drawable.studio_terminal, entry(item), describe(item),
                        { selected = item.getString("run") })
                } }
            }
        }
        if (settings) {
            var value by rememberSaveable { mutableStateOf(snapshot?.getInt("limit")?.toString().orEmpty()) }
            val count = value.toIntOrNull()
            var error by remember { mutableStateOf("") }
            WorkspaceDialog(onDismissRequest = { settings = false }, title = { Text(stringResource(R.string.bg_settings)) },
                text = { Column {
                    OutlinedTextField(value, { value = it }, singleLine = true, label = { Text(stringResource(R.string.bg_limit)) })
                    if (error.isNotBlank()) Text(error)
                } }, confirmButton = { TextButton(enabled = count != null && count in 1..64, onClick = {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { RunnerDartClient.configure(this@BackgroundProcessesActivity, count!!) }
                            refresh()
                            settings = false
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.localizedMessage.orEmpty() }
                    }
                }) { Text(stringResource(android.R.string.ok)) } },
                dismissButton = { TextButton(onClick = { settings = false }) { Text(stringResource(android.R.string.cancel)) } })
        }
    }

    private fun entry(row: JSONObject) = row.getString("entry").let {
        if (it == "<source>") getString(R.string.bg_inline) else it
    }

    private fun describe(row: JSONObject): String {
        val pid = row.getInt("pid")
        val state = row.getString("state")
        val status = when (state) {
            "compiling" -> R.string.bg_compiling
            "running" -> R.string.bg_running
            "done" -> R.string.ui_completed
            "failed" -> R.string.ui_execution_failed
            "cancelled" -> R.string.bg_cancelled
            "timeout" -> R.string.bg_timeout
            else -> R.string.ui_interrupted
        }
        val mode = if (row.getString("mode") == "render") R.string.bg_render else R.string.bg_console
        return listOfNotNull(getString(mode), getString(status), if (pid > 0) "PID $pid" else null,
            if (row.isNull("exitCode")) null else "exit " + row.getInt("exitCode"),
            ManagerWindow.timestamp(this, row.getLong("started"))).joinToString(" · ")
    }

    @Composable private fun ColumnScope.Console(row: JSONObject) {
        val id = row.getString("run")
        var text by remember { mutableStateOf("") }
        var input by rememberSaveable { mutableStateOf("") }
        var message by remember { mutableStateOf("") }
        var pending by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        fun send(stop: Boolean, eof: Boolean) {
            val payload = if (eof) input else input + "\n"
            pending = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val remote = RunnerDartClient.handle(this@BackgroundProcessesActivity, id)
                        if (stop) remote.cancel() else remote.input(payload, eof)
                    }
                    if (!stop) input = ""
                    message = ""
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.localizedMessage.orEmpty() }
                finally { pending = false }
            }
        }
        LaunchedEffect(id) {
            var cursor = 0
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    val handle = withContext(Dispatchers.IO) { RunnerDartClient.handle(this@BackgroundProcessesActivity, id) }
                    while (isActive) {
                        val packet = withContext(Dispatchers.IO) { JSONObject(handle.read(cursor, false)) }
                        cursor = packet.getInt("cursor")
                        val events = packet.getJSONArray("events")
                        if (events.length() > 0) text = (text + buildString {
                            if (packet.getBoolean("lost")) appendLine("…")
                            for (i in 0 until events.length()) {
                                val event = events.getJSONObject(i)
                                append("[" + event.getString("stream") + "] ").append(event.getString("text"))
                            }
                        }).takeLast(131072)
                        delay(if (packet.getBoolean("more")) 10 else 450)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.localizedMessage.orEmpty() }
            }
        }
        Text(entry(row), style = MaterialTheme.typography.titleMedium)
        Text(describe(row))
        val project = row.getString("project")
        Text((if (project == "scratch") stringResource(R.string.bg_no_project) else project) + " · " + row.getString("caller"), style = MaterialTheme.typography.bodySmall)
        SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(text, fontFamily = FontFamily.Monospace)
        }
        val state = row.getString("state")
        val isRender = row.optString("mode") == "render"
        var frame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
        if (isRender && state == "running") {
            TextButton(enabled = !pending, onClick = {
                pending = true
                scope.launch {
                    try {
                        frame = withContext(Dispatchers.IO) {
                            val info = RunnerDartClient.frame(this@BackgroundProcessesActivity, id)
                            android.graphics.BitmapFactory.decodeFile(RunnerDartClient.frames(this@BackgroundProcessesActivity)
                                .resolve(info.getValue("capture") as String).path)
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = e.localizedMessage.orEmpty() }
                    finally { pending = false }
                }
            }) { Text(stringResource(R.string.bg_capture)) }
            frame?.let { androidx.compose.foundation.Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().height(220.dp)) }
        }
        val writable = !isRender && state == "running" && !row.getBoolean("eof") && !pending
        if (message.isNotBlank()) Text(message)
        if (!isRender) OutlinedTextField(input, { input = it }, enabled = writable, modifier = Modifier.fillMaxWidth(), label = { Text("stdin") })
        Row {
            if (!isRender) TextButton(enabled = writable, onClick = { send(false, false) }) { Text(stringResource(R.string.bg_send)) }
            if (!isRender) TextButton(enabled = writable, onClick = { send(false, true) }) { Text("EOF") }
            TextButton(enabled = !pending && state in setOf("compiling", "running"), onClick = { send(true, false) }) {
                Text(stringResource(R.string.bg_stop))
            }
        }
    }
}
