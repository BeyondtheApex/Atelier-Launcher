package dev.flutterlauncher.home

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.content.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*


internal class AgentPanel(private val activity: Activity, scope: AgentOverlay.Scope, private val dismissed: (() -> Unit)? = null) {
    private val state = AgentPanelState(activity,scope)
    private val dialog = ComponentDialog(activity,R.style.StudioWindow)
    private val geometry = AgentPanelGeometry(activity,dialog)
    private var closed = false
    val isOpen get() = dialog.isShowing
    fun decor() = requireNotNull(dialog.window).decorView
    init {
        dialog.setOnDismissListener { if (!isOpen) { onHidden(); if (!closed) dismissed?.invoke() } }
    }
    fun open() {
        if (closed || isOpen || activity.isDestroyed || activity.isFinishing) return
        state.open()
        dialog.setContentView(ComposeView(dialog.context).apply { setContent { WorkspaceTheme { Panel() } } })
        dialog.show()
        requireNotNull(dialog.window).apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(.16f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
        geometry.open()
    }
    private fun onHidden() { geometry.close(); state.pause() }
    fun pause() {
        if (isOpen) {
            dialog.dismiss()
            onHidden()
        }
    }
    fun close() { closed=true; pause(); state.close() }
    fun configurationChanged() { if (isOpen) { pause(); open() } }
    private fun settings() { activity.startActivity(Intent(activity,ModelSettingsActivity::class.java)) }
    private fun archive(id: String?, flags: Map<String,Boolean>) {
        val intent=Intent(if(id==null) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip")
        if(id!=null) intent.putExtra(Intent.EXTRA_TITLE,"conversation-$id.zip")
        AgentImagePicker.document(activity,intent) { uri -> if(!closed) { open(); if(uri!=null) state.archive(id,flags,uri) } }
    }
    @Composable private fun Panel() {
        var reading by remember { mutableStateOf<AgentReading?>(null) }
        var contextPage by remember { mutableStateOf(false) }
        val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        DisposableEffect(reading != null) {
            geometry.fullscreen(reading != null)
            onDispose { geometry.fullscreen(false) }
        }
        androidx.activity.compose.BackHandler(enabled = state.tab != "chat") { state.tab = "chat" }
        state.undoPreview?.let { UndoDialog(it) }
        state.pointPreview?.let { AgentPointReview(state, it) }
        val document = reading
        if (document != null || contextPage) {
            val back = { reading = null; contextPage = false }
            androidx.activity.compose.BackHandler(onBack = back)
            Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(if (document == null) 16.dp else 0.dp)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AgentButton(R.drawable.agent_back, R.string.ui_back, click = back)
                        Text(document?.title ?: stringResource(R.string.agent_context), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        if (document != null) AgentButton(R.drawable.studio_copy, R.string.ui_copy) {
                            activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(document.title, document.body))
                        }
                    }
                    HorizontalDivider()
                    if (document == null) AgentContextGauge(state, geometry, details = true) {}
                    else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        androidx.compose.foundation.text.selection.SelectionContainer { ReadingBody(document) }
                    }
                }
            }
            return
        }
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.background,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(Modifier.fillMaxSize()) {
                val colors = MaterialTheme.colorScheme
                Row(Modifier.fillMaxWidth().background(colors.surface).padding(start = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).height(40.dp).then(geometry.drag(false) { state.tab = "chat" })
                        .semantics { onClick { state.tab = "chat"; true } },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(painterResource(R.drawable.studio_spark), null, Modifier.size(17.dp), tint = colors.primary)
                        when (state.tab) {
                            "chat" -> {
                                Text(stringResource(R.string.studio_agent), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                                Text(state.title, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                            }
                            else -> Text(stringResource(if (state.tab == "history") R.string.ui_conversations else R.string.agent_session_settings),
                                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    HeaderAction(R.drawable.agent_history, R.string.ui_conversations, state.tab == "history") {
                        if (state.tab == "history") state.tab = "chat" else state.browse()
                    }
                    HeaderAction(R.drawable.agent_settings, R.string.agent_session_settings, state.tab == "settings") {
                        state.tab = if (state.tab == "settings") "chat" else "settings"
                    }
                    HeaderAction(R.drawable.agent_add, R.string.ui_new_conversation) { state.select(null) }
                    HeaderAction(R.drawable.agent_collapse, R.string.ui_collapse, click = ::pause)
                }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
                if (state.undoBusy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                if(state.notice.isNotEmpty()) Text(state.notice,Modifier.fillMaxWidth().clickable {state.notice=""}.padding(horizontal=8.dp),
                    color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (state.tab) {
                        "settings" -> AgentSettings(state, Modifier.fillMaxSize().padding(bottom=48.dp), ::settings)
                        "history" -> AgentHistory(state, Modifier.fillMaxSize().padding(bottom=48.dp), ::archive)
                        else -> pages.SaveableStateProvider("feed-${state.session}") {
                            Column(Modifier.fillMaxSize()) {
                                val navigation = key(state.rewindVersion) { rememberAgentNavigation(state) }
                                AgentFeed(state, navigation, Modifier.weight(1f).fillMaxWidth(), ::settings) { reading = it }
                                if (state.staleProjects.isNotEmpty()) {
                                    val names = state.staleProjects.joinToString { state.projectNames[it] ?: it }
                                    Text(stringResource(R.string.agent_point_stale, names),
                                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
                                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                }
                                Composer(navigation)
                            }
                        }
                    }
                    Box(Modifier.align(Alignment.BottomEnd).padding(end=1.dp, bottom=5.dp)) {
                        AgentContextGauge(state, geometry) { contextPage = true }
                    }
                }
            }
        }
    }

    @Composable private fun UndoDialog(preview: org.json.JSONObject) {
        val project = preview.getString("project")
        val turn = preview.getString("turn")
        val edit = preview.getBoolean("edit")
        val close = { state.undoPreview = null }
        WorkspaceDialog(onDismissRequest = close, title = { Text(stringResource(R.string.agent_undo_title)) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (project.isNotEmpty()) Text(state.projectNames[project] ?: project, style = MaterialTheme.typography.titleSmall)
                Text(state.turns[turn]?.prompt.orEmpty(), maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.agent_undo_scope, preview.getInt("rounds")), style = MaterialTheme.typography.bodySmall)
                if (edit) Text(stringResource(R.string.agent_edit_note), color = MaterialTheme.colorScheme.primary)
                val excluded = AgentStore.strings(preview.getJSONArray("other"))
                if (excluded.isNotEmpty()) Text(stringResource(R.string.agent_undo_excluded, excluded.joinToString()),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                val actions = preview.getJSONObject("actions")
                if (actions.length() == 0) Text(stringResource(R.string.agent_no_file_changes))
                for (path in actions.keys()) {
                    val action = when (actions.getString(path)) {
                        "delete" -> R.string.agent_undo_delete
                        "restore" -> R.string.agent_undo_restore
                        else -> R.string.agent_undo_revert
                    }
                    Text(stringResource(action, path), style = MaterialTheme.typography.bodySmall)
                }
            }
        }, confirmButton = {
            Button(onClick = { state.undo(turn, edit, preview) }) { Text(stringResource(if (edit) R.string.agent_edit_confirm else R.string.agent_undo_confirm)) }
        }, dismissButton = { Close(close) })
    }

    @Composable private fun HeaderAction(icon: Int, label: Int, selected: Boolean = false, click: () -> Unit) {
        val colors = MaterialTheme.colorScheme
        IconButton(onClick = click, modifier = Modifier.size(36.dp, 40.dp)) {
            Icon(painterResource(icon), stringResource(label), Modifier.size(18.dp),
                tint = if (selected) colors.primary else colors.onSurfaceVariant)
        }
    }

    @Composable private fun Composer(navigation: AgentNavigation) {
        var expanded by remember { mutableStateOf(false) }
        var models by remember { mutableStateOf(false) }
        var toolDialog by remember { mutableStateOf(false) }
        if (toolDialog) AgentToolTree(state, false) { toolDialog = false }
        androidx.activity.compose.BackHandler(enabled = expanded) { expanded = false }
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 44.dp, bottom = 5.dp),
            shape = RoundedCornerShape(16.dp), color = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant)
        ) {
            Column(Modifier.padding(2.dp)) {
                if (state.photos.isNotEmpty()) LazyRow(contentPadding = PaddingValues(4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(state.photos, key = { it.id }) { photo ->
                        Box {
                            AgentPhoto(AgentImages.file(activity, state.owner, photo.id), photo.background)
                            Box(Modifier.align(Alignment.TopEnd).size(32.dp)
                                .clickable(enabled = !state.sending) { state.removeImage(photo) }
                                .padding(3.dp), contentAlignment = Alignment.TopEnd) {
                                Icon(painterResource(R.drawable.agent_add), stringResource(R.string.agent_remove),
                                    Modifier.size(19.dp).background(Color.Black.copy(alpha = .72f), CircleShape)
                                        .padding(3.dp).rotate(45f), tint = Color.White)
                            }
                        }
                    }
                }
                if (state.imageBusy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                if (state.incompatibleImages) Text(stringResource(R.string.agent_image_unsupported),
                    Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(36.dp)) {
                        Icon(painterResource(R.drawable.studio_plus), stringResource(R.string.studio_input_tools),
                            Modifier.size(18.dp).rotate(if (expanded) 45f else 0f), tint = colors.primary)
                    }
                    MessageField(Modifier.weight(1f))
                    SendButton()
                }
                if (expanded) {
                    HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = colors.outlineVariant.copy(alpha = .55f))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.model?.images == true) ImageOptions()
                        Box(Modifier.weight(1f)) {
                            TextButton(onClick = { models = true }, enabled = state.canConfigure && state.models.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.height(38.dp)) {
                                Text(state.model?.name ?: stringResource(R.string.agent_no_models),
                                    Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelMedium)
                                Icon(painterResource(R.drawable.agent_collapse), stringResource(R.string.agent_current_model), Modifier.size(15.dp))
                            }
                            AgentModelMenu(state, models, defaults = false) { models = false }
                        }
                        if (state.scope.nativePanel && state.order.isNotEmpty()) AgentPoints(state) { expanded = false }
                        if (state.order.isNotEmpty()) navigation.Buttons()
                    }
                    if (state.scope.nativePanel || state.session == null) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (state.scope.nativePanel) Box(Modifier.weight(1f)) {
                                AgentEffortMenu(state.effort, enabled = state.canConfigure && state.model != null) { level ->
                                    state.model?.let { state.configureChat(it, level, state.selection) }
                                }
                            }
                            TextButton(onClick = { toolDialog = true }, enabled = state.canConfigure && state.model?.tools == true,
                                contentPadding = PaddingValues(horizontal = 6.dp), modifier = Modifier.height(38.dp)) {
                                Icon(painterResource(R.drawable.studio_box), null, Modifier.size(16.dp))
                                Text(stringResource(R.string.agent_tools) + " · " +
                                    if (state.model?.tools == true) state.selection.size.toString() else "—",
                                    Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable private fun MessageField(modifier: Modifier) {
        val colors = MaterialTheme.colorScheme
        val prompt = stringResource(R.string.ui_ask_about_or_edit_this_project)
        val receiver = if (state.model?.images != true || state.sending) Modifier else Modifier.contentReceiver { content ->
            if (!content.hasMediaType(MediaType.Image)) content else {
                content.consume { item ->
                    val uri = item.uri
                    if (uri?.scheme != "content") false else {
                        state.attach(uri, content)
                        true
                    }
                }
            }
        }
        LaunchedEffect(state) { snapshotFlow { state.editor.text.toString() }.collect { state.saveDraft() } }
        val focus = remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(state.editVersion) {
            if (state.editVersion > 0 && state.text.isNotBlank()) focus.requestFocus()
        }
        BasicTextField(
            state = state.editor,
            modifier = modifier.focusRequester(focus).then(receiver).padding(horizontal=4.dp).semantics { contentDescription = prompt },
            enabled = !state.sending && !state.undoBusy,
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines=4),
            textStyle = MaterialTheme.typography.bodyMedium.copy(color=colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            decorator = { field -> Box(contentAlignment=Alignment.CenterStart) {
                if (state.text.isEmpty()) Text(prompt, color=colors.onSurfaceVariant, fontSize=13.sp, maxLines=1, overflow=TextOverflow.Ellipsis)
                field()
            } }
        )
    }

    @Composable private fun SendButton() {
        if (state.running) AgentButton(R.drawable.agent_stop,R.string.ui_cancel_turn,click=state::stop)
        else FilledIconButton(onClick = { state.send() }, modifier = Modifier.size(38.dp),
            enabled = state.loaded && !state.configuring && !state.sending && !state.imageBusy && !state.incompatibleImages && state.model != null &&
                (state.photos.isNotEmpty() || state.editor.text.isNotBlank())) {
            Icon(painterResource(R.drawable.agent_send),stringResource(R.string.ui_send_task),Modifier.size(18.dp))
        }
    }

    @Composable private fun ImageOptions() {
        var expanded by remember { mutableStateOf(false) }
        Box {
            AgentButton(R.drawable.agent_image,R.string.agent_attach) { expanded=true }
            DropdownMenu(expanded,{expanded=false}) {
                DropdownMenuItem({Text(stringResource(R.string.agent_frame))},{expanded=false;state.attach(null)},enabled=activity is HomeActivity)
                DropdownMenuItem({Text(stringResource(R.string.agent_pick))},{
                    expanded=false
                    val id=state.session
                    AgentImagePicker.open(activity) { uris ->
                        if (!closed && id == state.session) {
                            open()
                            uris.forEach { state.attach(it) }
                        }
                    }
                })
                DropdownMenuItem({Text(stringResource(R.string.agent_paste))},{
                    expanded=false
                    val clip=activity.getSystemService(ClipboardManager::class.java).primaryClip
                    val uris = if (clip?.description?.hasMimeType("image/*") == true)
                        (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri?.takeIf { uri -> uri.scheme == "content" } }
                    else emptyList()
                    if (uris.isEmpty()) state.notice = activity.getString(R.string.agent_no_clip_image)
                    else uris.forEach { state.attach(it) }
                })
            }
        }
    }
}

@Composable internal fun AgentButton(icon:Int,label:Int,enabled:Boolean=true,click:()->Unit) {
    IconButton(onClick=click,enabled=enabled,modifier=Modifier.size(36.dp,42.dp)){
        Icon(painterResource(icon),stringResource(label),Modifier.size(18.dp))
    }
}
