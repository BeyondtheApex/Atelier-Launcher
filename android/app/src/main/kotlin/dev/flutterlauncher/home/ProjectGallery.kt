package dev.flutterlauncher.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal data class GalleryAction(val icon: Int, val label: Int, val run: () -> Unit)

@Composable
internal fun ProjectGallery(
    data: ProjectLibrary,
    refresh: Int,
    reading: Boolean,
    extras: List<Pair<String, () -> Unit>>,
    menu: (ProjectItem) -> List<GalleryAction>
) {
    val items = data.items
    if (items.isEmpty()) return
    val initial = items.indexOfFirst { it.id == data.current.project() }.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initial) { items.size }
    val scope = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    val index = pager.currentPage.coerceIn(items.indices)
    val current = items[index]
    val names = remember(items) { items.groupingBy { it.name }.eachCount() }
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(pager.isScrollInProgress, current.id) {
        if (pager.isScrollInProgress || expanded != current.id) expanded = null
    }
    BackHandler(expanded != null) { expanded = null }
    fun show(page: Int) {
        expanded = null
        scope.launch { pager.animateScrollToPage(page) }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 420.dp
        val infoHeight = (maxHeight * .37f).coerceAtLeast(88.dp)
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(vertical = if (compact) 4.dp else 12.dp)) {
                val width = minOf(maxWidth * .78f, maxHeight * .60f, 460.dp).coerceAtLeast(minOf(228.dp, maxWidth * .88f))
                HorizontalPager(pager, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = (maxWidth - width) / 2),
                    pageSpacing = 12.dp, key = { items[it].id }) { page ->
                    val entry = items[page]
                    val open = expanded == entry.id
                    val shape = RoundedCornerShape(24.dp)
                    val label = stringResource(if (open) R.string.ui_close else R.string.gallery_actions)
                    val frame = Modifier.graphicsLayer {
                        val distance = abs(pager.getOffsetDistanceInPages(page)).coerceIn(0f, 1f)
                        scaleX = 1f - .05f * distance
                        scaleY = 1f - .11f * distance
                        alpha = 1f - .48f * distance
                        this.shape = shape
                        clip = true
                        shadowElevation = 5.dp.toPx()
                    }.background(Brush.linearGradient(listOf(colors.primaryContainer, colors.surface, colors.primaryContainer)))
                        .border(1.dp, colors.outlineVariant, shape)
                        .clickable(role = Role.Button, onClickLabel = label) {
                            if (page != index) show(page) else expanded = if (open) null else entry.id
                        }.semantics { contentDescription = listOfNotNull(entry.title, entry.subtitle).joinToString(", ") }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        GalleryCover(entry, !reading && !pager.isScrollInProgress && page == index, refresh, frame, open) {
                            androidx.compose.animation.AnimatedVisibility(open, Modifier.align(Alignment.Center),
                                enter = fadeIn() + slideInVertically { minOf(it / 4, 24) },
                                exit = fadeOut() + slideOutVertically { minOf(it / 4, 24) }) {
                                Surface(Modifier.padding(12.dp), shape = RoundedCornerShape(18.dp),
                                    color = colors.surface.copy(alpha = .97f), shadowElevation = 3.dp) {
                                    Column(Modifier.verticalScroll(rememberScrollState()).padding(6.dp)) {
                                        menu(entry).forEachIndexed { position, action ->
                                            val primary = position == 0
                                            Surface(onClick = action.run, shape = RoundedCornerShape(13.dp),
                                                color = if (primary) colors.primary else androidx.compose.ui.graphics.Color.Transparent,
                                                contentColor = if (primary) colors.onPrimary else colors.onSurface) {
                                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp),
                                                    verticalAlignment = Alignment.CenterVertically) {
                                                    Icon(painterResource(action.icon), null, Modifier.size(20.dp))
                                                    Text(stringResource(action.label), Modifier.weight(1f).padding(horizontal = 10.dp),
                                                        style = MaterialTheme.typography.labelLarge)
                                                    if (action.label == R.string.gallery_details) Glyph(R.drawable.studio_chev)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            key(current.id) {
                Column(Modifier.widthIn(max = 500.dp).heightIn(max = infoHeight).verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(current.title, style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            current.subtitle?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if ((names[current.name] ?: 0) > 1) Text(current.id.take(8), Modifier.padding(horizontal = 6.dp),
                            style = MaterialTheme.typography.labelMedium)
                        Text("${index + 1} / ${items.size}", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                    }
                    Spacer(Modifier.padding(vertical = if (compact) 4.dp else 9.dp)
                        .width(36.dp).height(4.dp).background(colors.primary, CircleShape))
                    ProjectBadges(current, data.current.project() == current.id, refresh)
                    if (!compact) Text(when {
                        current.published != null -> stringResource(R.string.formal_saved_build, current.published.build().take(8))
                        current.source == null -> stringResource(R.string.studio_builtin_summary, current.profiles)
                        else -> stringResource(R.string.studio_project_summary, current.files, current.profiles)
                    }, Modifier.padding(top = 5.dp), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 62.dp).height(if (compact) 60.dp else 72.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { show(index - 1) }, enabled = index > 0) {
                    Icon(painterResource(R.drawable.studio_chev), stringResource(R.string.gallery_previous), Modifier.rotate(180f))
                }
                if (extras.isEmpty()) {
                    TextButton({ expanded = if (expanded == null) current.id else null },
                        Modifier.weight(1f, fill = false), contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(stringResource(if (expanded == null) R.string.gallery_tap else R.string.ui_close),
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    var more by remember { mutableStateOf(false) }
                    Box(Modifier.weight(1f, fill = false)) {
                        TextButton({ more = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                            Text(stringResource(R.string.gallery_history), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Glyph(R.drawable.studio_more)
                        }
                        DropdownMenu(more, { more = false }) {
                            extras.forEach { (name, run) ->
                                DropdownMenuItem(text = { Text(name) }, onClick = { more = false; run() })
                            }
                        }
                    }
                }
                IconButton(onClick = { show(index + 1) }, enabled = index < items.lastIndex) {
                    Icon(painterResource(R.drawable.studio_chev), stringResource(R.string.gallery_next))
                }
            }
        }
    }
}

@Composable
private fun ProjectBadges(item: ProjectItem, active: Boolean, refresh: Int) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val git by produceState("", item.id, item.repository, refresh) {
        value = ""
        if (item.repository) value = withContext(Dispatchers.IO) {
            try { ProjectGit(context, item.id).summary() } catch (_: Exception) { "" }
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
        @Composable fun badge(title: String, icon: Int? = null, highlighted: Boolean = false) {
            Surface(shape = CircleShape, color = if (highlighted) colors.primary else colors.primaryContainer,
                contentColor = if (highlighted) colors.onPrimary else colors.primary) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (icon != null) Icon(painterResource(icon), null, Modifier.padding(end = 4.dp).size(14.dp))
                    Text(title, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }
        if (active) badge(stringResource(R.string.workspace_active), R.drawable.studio_phone, true)
        badge(if (item.jit) "JIT" else "AOT")
        if (item.repository) badge(git.ifBlank { stringResource(R.string.git_repo) }, R.drawable.studio_git)
        else if (item.source != null) badge(stringResource(R.string.git_local), R.drawable.studio_layers)
    }
}
