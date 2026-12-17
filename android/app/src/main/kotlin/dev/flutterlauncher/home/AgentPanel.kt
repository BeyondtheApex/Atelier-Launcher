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
import androidx.compose.ui.text.font.FontWeight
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
        val host=activity.resources.configuration
        val compact=host.screenWidthDp<=760 || host.screenWidthDp<=960 && host.screenHeightDp<=480
        var reading by remember { mutableStateOf<AgentReading?>(null) }
        var contextPage by remember { mutableStateOf(false) }
        val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
        DisposableEffect(reading != null) {
            geometry.fullscreen(reading != null)
            onDispose { geometry.fullscreen(false) }
        }
        androidx.activity.compose.BackHandler(enabled = state.tab != "chat") { state.tab = "chat" }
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
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(start=8.dp,end=12.dp),verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.weight(1f).then(geometry.drag(false) {state.tab="chat"}).semantics {onClick {state.tab="chat";true}}.padding(vertical=3.dp,horizontal=5.dp)) {
                        Text(stringResource(R.string.studio_agent),fontWeight=FontWeight.Bold,fontSize=if(compact) 14.sp else 17.sp)
                        Text(state.title,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if(compact) {
                        AgentButton(R.drawable.agent_history,R.string.ui_conversations){if(state.tab=="history")state.tab="chat" else state.browse()}
                        AgentButton(R.drawable.agent_settings,R.string.agent_session_settings){state.tab=if(state.tab=="settings")"chat" else "settings"}
                    }
                    AgentButton(R.drawable.agent_add,R.string.ui_new_conversation){state.select(null)}
                    AgentButton(R.drawable.agent_collapse,R.string.ui_collapse,click=::pause)
                }
                HorizontalDivider()
                if(!compact) Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                    for((tab,label) in listOf("chat" to R.string.studio_agent_chat,"history" to R.string.ui_conversations,"settings" to R.string.agent_session_settings))
                        TextButton(onClick={if(tab=="history")state.browse() else state.tab=tab}){Text(stringResource(label),fontWeight=if(tab==state.tab)FontWeight.Bold else FontWeight.Normal)}
                }
                if(state.notice.isNotEmpty()) Text(state.notice,Modifier.fillMaxWidth().clickable {state.notice=""}.padding(horizontal=8.dp),
                    color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (state.tab) {
                        "settings" -> AgentSettings(state, Modifier.fillMaxSize().padding(bottom=48.dp), ::settings)
                        "history" -> AgentHistory(state, Modifier.fillMaxSize().padding(bottom=48.dp), ::archive)
                        else -> Column(Modifier.fillMaxSize()) {
                            pages.SaveableStateProvider("feed-${state.session}") {
                                AgentFeed(state, Modifier.weight(1f).fillMaxWidth(), ::settings) { reading = it }
                            }
                            Composer(compact)
                        }
                    }
                    Box(Modifier.align(Alignment.BottomEnd).padding(end=1.dp, bottom=5.dp)) {
                        AgentContextGauge(state, geometry) { contextPage = true }
                    }
                }
            }
        }
    }

    @Composable private fun Composer(compact: Boolean) {
        var expanded by remember { mutableStateOf(false) }
        androidx.activity.compose.BackHandler(enabled = compact && expanded) { expanded = false }
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth().padding(start=if (compact) 7.dp else 10.dp, end=47.dp, bottom=if (compact) 7.dp else 10.dp),
            shape = RoundedCornerShape(if (compact) 10.dp else 14.dp),
            color = colors.surface,
            border = BorderStroke(1.dp, colors.outlineVariant)
        ) {
            Column(Modifier.padding(if (compact) 3.dp else 8.dp)) {
                if (state.image.isNotEmpty()) Row(verticalAlignment=Alignment.CenterVertically) {
                    AgentPhoto(AgentImages.file(activity,state.owner,state.image),state.background)
                    TextButton(onClick=state::removeImage,enabled=!state.sending) { Text(stringResource(R.string.agent_remove)) }
                }
                if (compact) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        AgentButton(R.drawable.studio_plus,R.string.studio_input_tools) { expanded = !expanded }
                        MessageField(Modifier.weight(1f))
                        SendButton()
                    }
                } else MessageField(Modifier.fillMaxWidth().heightIn(min=48.dp))
                if (expanded || !compact) {
                    if (compact) HorizontalDivider()
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        if (state.model?.images == true) ImageOptions()
                        TextButton(onClick={state.tab="settings"}, modifier=Modifier.weight(1f,fill=false)) {
                            Text(state.model?.name ?: stringResource(R.string.agent_model), maxLines=1, overflow=TextOverflow.Ellipsis)
                        }
                        if (!compact) { Spacer(Modifier.weight(1f)); SendButton() }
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
                var attached = false
                content.consume { item ->
                    val uri = item.uri
                    if (attached || uri?.scheme != "content") false else {
                        state.attach(uri, content)
                        attached = true
                        true
                    }
                }
            }
        }
        LaunchedEffect(state) { snapshotFlow { state.editor.text.toString() }.collect { state.saveDraft() } }
        BasicTextField(
            state = state.editor,
            modifier = modifier.then(receiver).padding(horizontal=4.dp).semantics { contentDescription = prompt },
            enabled = !state.sending,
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
        else FilledIconButton(onClick={state.send()}, enabled=state.loaded && !state.sending && !state.imageBusy && state.model!=null) {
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
                    AgentImagePicker.open(activity){uri -> if(!closed && id==state.session){open();uri?.let{state.attach(it)}}}
                })
                DropdownMenuItem({Text(stringResource(R.string.agent_paste))},{
                    expanded=false
                    val clip=activity.getSystemService(ClipboardManager::class.java).primaryClip
                    val uri=clip?.takeIf {it.description.hasMimeType("image/*") && it.itemCount>0}?.getItemAt(0)?.uri
                    if(uri==null) state.notice=activity.getString(R.string.agent_no_clip_image) else state.attach(uri)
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
