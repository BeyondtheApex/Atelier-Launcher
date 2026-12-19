package dev.flutterlauncher.home

import android.graphics.BitmapFactory
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID
import org.json.JSONObject

internal data class AgentReading(val title: String, val body: String, val markdown: Boolean = false, val code: Boolean = false)

@Composable internal fun ReadingBody(doc: AgentReading) {
    when {
        doc.markdown -> AgentMarkdown(doc.body)
        doc.code -> Text(doc.body, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        else -> Text(doc.body, style = MaterialTheme.typography.bodyMedium)
    }
}

internal class AgentNavigation(val list: LazyListState, private val state: AgentPanelState) {
    var follow by mutableStateOf(true)
    var anchor by mutableStateOf<String?>(null)
    var focusedPoint by mutableStateOf<String?>(null)

    @Composable fun Buttons() {
        val scope = rememberCoroutineScope()
        val current = anchor?.let { state.order.indexOf(it) }?.takeIf { it >= 0 }
        val first = list.firstVisibleItemIndex
        val atEnd = follow && !list.canScrollForward
        val previous = when {
            current != null -> current - 1
            atEnd -> state.order.lastIndex
            list.firstVisibleItemScrollOffset > 0 -> first
            else -> first - 1
        }
        val next = if (atEnd) state.order.size else (current ?: first) + 1
        fun jump(index: Int) {
            val id = state.order.getOrNull(index)
            follow = id == null
            focusedPoint = null
            anchor = id
            scope.launch {
                if (id != null) list.scrollToItem(index)
                else if (state.order.isNotEmpty()) list.scrollToItem(state.order.lastIndex, Int.MAX_VALUE)
            }
        }
        IconButton(onClick = { jump(previous) }, enabled = previous in state.order.indices, modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.agent_collapse), stringResource(R.string.agent_previous_prompt), Modifier.size(18.dp).rotate(180f))
        }
        IconButton(onClick = { jump(next) }, enabled = next in state.order.indices || !follow || list.canScrollForward,
            modifier = Modifier.size(36.dp)) {
            Icon(painterResource(R.drawable.agent_collapse),
                stringResource(if (next in state.order.indices) R.string.agent_next_prompt else R.string.agent_latest), Modifier.size(18.dp))
        }
    }
}

@Composable internal fun rememberAgentNavigation(state: AgentPanelState): AgentNavigation {
    val list = rememberLazyListState()
    return rememberSaveable(list, saver = androidx.compose.runtime.saveable.listSaver(
        save = { nav: AgentNavigation -> listOf(nav.follow, nav.anchor.orEmpty()) },
        restore = { saved -> AgentNavigation(list, state).apply {
            follow = saved[0] as Boolean
            anchor = (saved[1] as String).ifEmpty { null }
        } }
    )) { AgentNavigation(list, state) }
}

@Composable internal fun AgentFeed(state: AgentPanelState, navigation: AgentNavigation, modifier: Modifier,
                                  settings: () -> Unit, inspect: (AgentReading) -> Unit) {
    val list = navigation.list
    val positions = remember(state) {
        derivedStateOf { pointPositions(state.order, state.points).groupBy { it.index } }
    }.value
    val context = LocalContext.current
    val jump = state.pointJump
    val last = state.order.lastOrNull()?.let(state.turns::get)
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) {
                navigation.focusedPoint = null
                navigation.anchor = null
                navigation.follow = false
            }
        }
    }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (moving, forward) ->
            if (!moving && !forward && navigation.anchor == null) navigation.follow = true
        }
    }
    LaunchedEffect(state.session, last?.updated, last?.answer?.length, navigation.follow, state.points.size) {
        if (jump == null && navigation.follow && state.order.isNotEmpty()) list.scrollToItem(state.order.lastIndex, Int.MAX_VALUE)
    }
    LaunchedEffect(jump, positions) {
        if (jump == null) return@LaunchedEffect
        val index = positions.entries.find { (_, entries) -> entries.any { it.point.getString("point") == jump } }?.key
        if (index != null) {
            navigation.follow = false
            navigation.anchor = state.order[index]
            navigation.focusedPoint = jump
            list.scrollToItem(index)
        } else state.notice = context.getString(R.string.agent_point_missing)
        state.pointJump = null
    }
    LazyColumn(modifier, state=list, contentPadding=PaddingValues(8.dp), verticalArrangement=Arrangement.spacedBy(5.dp)) {
        if (state.order.isEmpty() && state.loaded) item {
            Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
                Text(stringResource(if (state.models.isEmpty()) R.string.agent_no_models else R.string.studio_chat_start),
                    style=MaterialTheme.typography.titleSmall)
                if (state.models.isEmpty()) TextButton(onClick=settings) { Text(stringResource(R.string.ui_open_model_settings)) }
                else Row { for (label in listOf(R.string.studio_chat_files,if (state.scope.mode == AgentOverlay.Mode.JIT || state.scope.mode == AgentOverlay.Mode.AOT) R.string.studio_chat_preview else R.string.studio_chat_builds)) {
                    val prompt=stringResource(label)
                    TextButton(onClick={state.send(prompt)}) {Text(prompt,fontSize=12.sp)}
                } }
            }
        }
        itemsIndexed(state.order,key={ _, id -> id }) { index, id ->
            state.turns[id]?.let {
                Turn(it, state, settings, inspect, navigation.anchor == id,
                    if (state.scope.nativePanel) positions[index].orEmpty() else emptyList(), navigation.focusedPoint)
            }
        }
    }
}
@Composable private fun Turn(turn: AgentTranscriptTurn,state: AgentPanelState,settings: ()->Unit, inspect: (AgentReading)->Unit,
    selected: Boolean, markers: List<AgentPointPosition>, focused: String?) {
    val ctx=LocalContext.current
    var trace by rememberSaveable(turn.id) { mutableStateOf(false) }
    val color=MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(3.dp)) {
        val ordered = markers.sortedByDescending { it.point.getString("point") == focused }
        if (turn.prompt.isEmpty()) {
            for (marker in ordered) AgentPointMarker(state, marker, focused)
        }
        if (turn.prompt.isNotEmpty()) {
            val message = AgentReading(stringResource(R.string.agent_user_message), turn.prompt)
            var menu by remember { mutableStateOf(false) }
            val eligible = !state.running && turn.id in state.canRewind
            Box(Modifier.align(Alignment.End).padding(start = 16.dp)) {
                MessageBlock(message, if (selected) Modifier.border(1.dp, color.primary, MaterialTheme.shapes.medium)
                    else Modifier, inspect, if (eligible) ({ menu = true }) else null) {
                    for (marker in ordered) AgentPointMarker(state, marker, focused)
                }
                DropdownMenu(menu, { menu = false }) {
                    for (edit in listOf(false, true)) {
                        DropdownMenuItem(text = { Text(stringResource(if (edit) R.string.agent_edit_prompt else R.string.agent_undo)) },
                            enabled = eligible && !state.undoBusy && !state.imageBusy && !state.sending,
                            onClick = { menu = false; state.undo(turn.id, edit) })
                    }
                    DropdownMenuItem(text = { Text(stringResource(R.string.agent_view_full)) },
                        onClick = { menu = false; inspect(message) })
                }
            }
        }
        if (turn.photos.isNotEmpty()) LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
            items(turn.photos) { photo -> AgentPhoto(AgentImages.file(ctx, state.owner, photo.id), photo.background) }
        }
        val phase = when(turn.phase) {
            "user" -> R.string.ui_queued
            "request","model_start" -> R.string.ui_waiting_for_model
            "text","answer" -> R.string.ui_responding
            "tool_call" -> R.string.ui_running
            "tool_result" -> R.string.ui_tool_completed
            "retry" -> R.string.ui_reconnect
            "resumed" -> R.string.ui_resuming
            "cancelling" -> R.string.ui_stopping
            "done" -> R.string.ui_completed
            "error" -> R.string.ui_execution_failed
            "interrupted" -> R.string.ui_task_interrupted
            "cancelled" -> R.string.ui_stopped
            else -> R.string.ui_processing_reply
        }
        val ongoing=state.running && state.turn == turn.id
        var now by remember(turn) { mutableLongStateOf(turn.updated) }
        LaunchedEffect(ongoing) { while(ongoing) { now=System.currentTimeMillis(); delay(1000) } }
        val at=if(ongoing) maxOf(now,turn.updated) else turn.updated
        val summary=buildList {
            add(if(turn.phase in setOf("compression","recovery")) turn.phaseDetail else stringResource(phase))
            add(stringResource(R.string.studio_seconds,((at-turn.started)/1000).coerceAtLeast(0)))
            if(turn.requests>0) add(ctx.resources.getQuantityString(R.plurals.studio_requests,turn.requests,turn.requests))
            if(turn.calls>0) add(ctx.resources.getQuantityString(R.plurals.studio_tool_calls,turn.calls,turn.calls))
            if(ongoing && at-turn.updated>=15000) add(((at-turn.updated)/1000).toString()+stringResource(R.string.ui_s_since_last_output))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text((if (trace) "▾ " else "▸ ") + summary.joinToString(" · "),
                Modifier.weight(1f).clickable { trace = !trace }.padding(vertical = 4.dp),
                color = color.onSurfaceVariant, fontSize = 11.sp)
        }
        if (trace) Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (event in turn.trace) Trace(event, state, inspect)
        }
        if (turn.answer.isNotEmpty()) {
            val message = AgentReading(stringResource(R.string.agent_reply_message), turn.answer, markdown = true)
            MessageBlock(message, Modifier.fillMaxWidth(), inspect)
        }
        if(turn.error.isNotEmpty()) {
            Text(explainAgentError(ctx,turn.error),style=MaterialTheme.typography.bodySmall,color=color.error)
            TextButton(onClick={
                if(turn.phase=="interrupted") state.send(turn.prompt,turn.id)
                else { if(turn.error in setOf("profile_changed","model_missing")) state.select(null); state.text=turn.prompt; state.saveDraft() }
            }) {Text(stringResource(if(turn.phase=="interrupted") R.string.ui_resume_interrupted_task else if(turn.error=="profile_changed") R.string.ui_new_conversation_with_current_settings else R.string.ui_edit_and_retry))}
            if(turn.error.startsWith("http_") || turn.error in setOf("invalid_response","protocol_error","context_limit","provider_context_limit"))
                TextButton(onClick=settings) {Text(stringResource(R.string.ui_open_model_settings))}
        }
    }
}
@Composable private fun MessageBlock(doc: AgentReading, modifier: Modifier, inspect: (AgentReading) -> Unit, actions: (() -> Unit)? = null, header: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val open = { inspect(doc) }
    Surface(modifier.combinedClickable(onClick = open, onLongClickLabel = stringResource(if (actions == null) R.string.agent_view_full else R.string.agent_message_actions), onLongClick = actions ?: open),
        color = if (doc.markdown) colors.surface else colors.primaryContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            header()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(doc.title, style = MaterialTheme.typography.labelSmall, color = colors.primary)
                if (actions != null) Icon(painterResource(R.drawable.agent_rewind), stringResource(R.string.agent_message_actions),
                    Modifier.padding(start = 5.dp).size(14.dp), tint = colors.primary)
            }
            ReadingBody(doc)
        }
    }
}

private fun eventJson(data: JSONObject): String {
    val copy = JSONObject(data.toString())
    val preview = copy.optString("preview").trim()
    val nested = structuredJson(preview)
    if (nested != null) copy.put("preview", nested)
    return copy.toString(2)
}

@Composable private fun Trace(event: AgentTrace, state: AgentPanelState, inspect: (AgentReading) -> Unit) {
    val d = event.data
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val tool = event.kind in setOf("tool_call", "tool_result")
    val reasoning = event.kind == "reasoning_summary"
    val title = when (event.kind) {
        "tool_call" -> stringResource(R.string.agent_tool_invocation)
        "tool_result" -> stringResource(R.string.agent_tool_response)
        "reasoning_summary" -> stringResource(R.string.agent_reasoning)
        "interim" -> stringResource(R.string.agent_interim)
        "request", "model_start" -> stringResource(R.string.ui_waiting_for_model)
        "request_usage" -> stringResource(R.string.context_usage_totals)
        "retry" -> stringResource(R.string.ui_reconnect)
        "done" -> stringResource(R.string.ui_completed)
        else -> d.optString("detail").ifBlank { event.kind }
    }
    val summary = when {
        tool -> listOf(d.optString("operation"), d.optString("outcome"),
            if (d.has("durationMs")) "${d.optLong("durationMs")} ms" else "").filter(String::isNotBlank).joinToString(" · ")
        event.kind == "model_start" && d.has("effort") -> d.optString("detail") + " · " + effortLabel(d.optString("effort"))
        event.kind == "request_usage" -> agentUsage(d)
        event.kind == "retry" -> listOf(stringResource(R.string.agent_retry_attempt, d.optString("detail")),
            d.optString("error"), d.optString("failureStage")).filter(String::isNotBlank).joinToString(" · ")
        else -> d.optString("detail").takeUnless { it == title }.orEmpty()
    }
    val structured = !reasoning && event.kind != "interim"
    val body = remember(event) { if (structured) eventJson(d) else d.optString("detail") }
    val doc = AgentReading(title, body, markdown = !structured, code = structured)
    val ink = when (event.kind) {
        "tool_call" -> colors.primary
        "tool_result" -> if (d.optString("outcome", "ok") == "ok") colorResource(R.color.management_used) else colors.error
        "reasoning_summary" -> colors.tertiary
        else -> colors.onSurfaceVariant
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(6.dp))
        .combinedClickable(onClick = { expanded = !expanded }, onLongClickLabel = stringResource(R.string.agent_view_full),
            onLongClick = { inspect(doc) }).padding(horizontal = 7.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Spacer(Modifier.padding(top = 2.dp).size(width = 3.dp, height = 14.dp).background(ink))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (expanded) {
                Text(body, style = MaterialTheme.typography.bodySmall, fontFamily = if (structured) FontFamily.Monospace else null,
                    maxLines = 5, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { inspect(doc) }) { Text(stringResource(R.string.agent_view_full)) }
            }
        }
        Text(if (expanded) "▾" else "▸", color = ink, style = MaterialTheme.typography.labelSmall)
    }
    val file=when {
        d.optString("image").isNotEmpty() -> AgentImages.file(ctx,state.owner,d.getString("image"))
        d.optString("capture").isNotEmpty() -> runCatching {
            val name = d.getString("capture")
            require(name == UUID.fromString(name.removeSuffix(".png")).toString() + ".png")
            File(PreviewCapture.directory(ctx,d.optString("project",state.owner)),name)
        }.getOrNull()
        else -> null
    }
    if(file!=null) AgentPhoto(file,d.optString("background"))
}
@Composable internal fun AgentPhoto(file:File, background:String, modifier:Modifier=Modifier) {
    var full by remember(file){mutableStateOf(false)}
    var failed by remember(file) { mutableStateOf(false) }
    val bitmap by produceState<android.graphics.Bitmap?>(null,file,full) {value=withContext(Dispatchers.IO){
        BitmapFactory.decodeFile(file.path,BitmapFactory.Options().apply {inSampleSize=if(full) 1 else 4})
    }; failed = value == null }
    Column(modifier) {
        val pic=bitmap
        if(pic!=null) Image(pic.asImageBitmap(),stringResource(R.string.agent_view_image),Modifier.size(76.dp, 52.dp).clip(RoundedCornerShape(9.dp)).clickable { full = true }, contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        else if (failed) Text(stringResource(R.string.agent_image_expired), Modifier.size(76.dp, 52.dp), fontSize=11.sp)
        else Spacer(Modifier.size(76.dp, 52.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(9.dp)))
        if(background.isNotEmpty()) Text(stringResource(if(background=="system") R.string.agent_system_wallpaper else R.string.agent_sample_wallpaper),fontSize=11.sp)
        if(full && pic!=null) WorkspaceDialog(onDismissRequest={full=false},text={Image(pic.asImageBitmap(),stringResource(R.string.agent_view_image),Modifier.fillMaxWidth())},
            confirmButton={TextButton(onClick={full=false}){Text(stringResource(R.string.ui_close))}})
    }
}
