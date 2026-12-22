package dev.atelier.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Drawable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser

@Composable internal fun StudioGlyph(bitmap: Bitmap?, fallback: Int, description: String? = null) {
    if (bitmap != null) Image(bitmap.asImageBitmap(), description, Modifier.size(26.dp))
    else Icon(androidx.compose.ui.res.painterResource(fallback), description, Modifier.size(20.dp))
}

private data class IconChoice(val id: String, val label: String, val load: () -> Drawable?)
private data class IconCollection(val key: String, val name: String, val items: () -> List<IconChoice>)

private fun collections(context: Context, origin: ShellOrigin?): List<IconCollection> = buildList {
    val pm = context.packageManager
    add(IconCollection("system", context.getString(R.string.icons_system)) {
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val system = android.R.drawable::class.java.fields.filter { it.name.startsWith("ic_") }.map { field ->
            IconChoice(field.name, field.name) { context.getDrawable(field.getInt(null)) }
        }
        (apps.map { info -> IconChoice(info.activityInfo.packageName + "/" + info.activityInfo.name, info.loadLabel(pm).toString()) {
            val packageName = info.resolvePackageName ?: info.activityInfo.packageName
            pm.getDrawable(packageName, info.iconResource, null) ?: info.loadIcon(pm)
        } } + system).distinctBy { it.id }.sortedBy { it.label }
    })
    val packs = IconPacks(context)
    packs.list().forEach { p ->
        val pkg = p.getValue("package")
        add(IconCollection("apk:$pkg", p.getValue("label")) {
            val res = pm.getResourcesForApplication(pkg)
            val names = sortedSetOf<String>()
            val xml = res.getIdentifier("drawable", "xml", pkg)
            if (xml != 0) res.getXml(xml).use { parser ->
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == XmlPullParser.START_TAG && parser.name == "item")
                        parser.getAttributeValue(null, "drawable")?.let(names::add)
                }
            }
            try { names.addAll(packs.icons(pkg)) } catch (missing: java.io.FileNotFoundException) { if (names.isEmpty()) throw missing }
            names.map { name -> IconChoice(name, name) {
                val id = res.getIdentifier(name, "drawable", pkg)
                if (id == 0) null else res.getDrawable(id, null)
            } }
        })
    }
    ProfileStore(context).use { store ->
        val profiles = CommonProfiles.list(store.readableDatabase).associate { it.id to it.name }
        val args = arrayOf(origin?.profile.orEmpty())
        store.readableDatabase.rawQuery("SELECT DISTINCT v.profile,v.instance FROM scope_values v WHERE v.instance GLOB 'launcher-icon-set/*' " +
            "AND (v.profile IN (SELECT id FROM profiles WHERE project='@common') OR v.profile=?) ORDER BY v.profile,v.instance", args).use { rows ->
            while (rows.moveToNext()) {
                val profile = rows.getString(0)
                val set = rows.getString(1).removePrefix(IconSets.PREFIX)
                add(IconCollection("custom:$profile/$set", if (profile == CommonProfiles.ICONS) set else set + " · " + (profiles[profile] ?: profile)) {
                    ProfileStore(context).use { db -> IconSets(db,profile).revisions(set).keys.sorted().map { pkg ->
                        IconChoice(pkg,pkg) { ProfileStore(context).use { IconSets(it,profile).resolve(set,pkg)?.drawable } }
                    } }
                })
            }
        }
    }
}

@Composable internal fun StudioIconPicker(owner: String, origin: ShellOrigin?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sources by remember { mutableStateOf(emptyList<IconCollection>()) }
    var collection by remember { mutableStateOf<IconCollection?>(null) }
    var items by remember { mutableStateOf(emptyList<IconChoice>()) }
    var draft by remember { mutableStateOf<StudioArt?>(null) }
    var browse by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    suspend fun runWork(work: suspend () -> Unit) {
        busy = true
        error = ""
        try { work() } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { error = e.localizedMessage ?: context.getString(R.string.ui_operation_failed) }
        finally { busy = false }
    }
    LaunchedEffect(owner) { runWork {
        draft = withContext(Dispatchers.IO) { ProfileStore(context).use { StudioSettings.art(it,owner) } }
        sources = withContext(Dispatchers.IO) { collections(context, origin) }
    } }
    fun save(value: StudioArt?) { scope.launch { runWork {
        withContext(Dispatchers.IO) { StudioSettings.setArt(context, owner, value) }
        close()
    } } }
    val art = draft
    var inputs by remember(art?.layers) { mutableStateOf(art?.colors.orEmpty().map { it?.let { v -> "#%08X".format(v) }.orEmpty() }) }
    fun hex(s: String) = "#" + s.trim().removePrefix("#")
    fun valid(s: String) = s.isBlank() || Regex("#(?:[a-fA-F0-9]{6}|[a-fA-F0-9]{8})").matches(hex(s))
    val colored = remember(art, inputs) { art?.copy(colors = inputs.map { if (it.isBlank() || !valid(it)) null else AndroidColor.parseColor(hex(it)) }) }
    val dismiss = {
        if (!busy) {
            if (collection != null) { collection = null; search = "" } else if (browse) browse = false else close()
        }
    }
    WorkspaceDialog(onDismissRequest = dismiss, title = { Text(stringResource(if (owner == StudioSettings.AGENT) R.string.agent_icon else R.string.project_icon)) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            if (!browse) Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                val image = remember(colored) { colored?.bitmap() }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (art != null && image != null) {
                        Image(image.asImageBitmap(), stringResource(R.string.icon_crop_preview),
                            Modifier.size(88.dp).border(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                .pointerInput(art.layers, art.crop.zoom) {
                                    val panRange = size.width * (art.crop.zoom - 1f) / 2f
                                    if (panRange > 0f) detectDragGestures { change, delta ->
                                        change.consume()
                                        val latest = draft ?: return@detectDragGestures
                                        draft = latest.copy(crop = latest.crop.copy(
                                            panX = (latest.crop.panX + delta.x / panRange).coerceIn(-1f, 1f),
                                            panY = (latest.crop.panY + delta.y / panRange).coerceIn(-1f, 1f)))
                                    }
                                })
                    } else StudioGlyph(null, if (owner == StudioSettings.AGENT) R.drawable.studio_spark else R.drawable.studio_layers)
                    Column {
                        Text(art?.name ?: stringResource(R.string.icon_default))
                        TextButton(enabled = !busy, onClick = { browse = true }) { Text(stringResource(R.string.icon_choose)) }
                    }
                }
                if (art != null) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        IconMask.entries.forEach { mask ->
                            FilterChip(selected = art.crop.mask == mask, onClick = {
                                draft = art.copy(crop = art.crop.copy(mask = mask))
                            }, label = { Text(stringResource(mask.label)) })
                        }
                    }
                    val zoomLabel = stringResource(R.string.icon_crop_zoom, kotlin.math.round(art.crop.zoom * 100).toInt())
                    Text(zoomLabel)
                    Slider(value = art.crop.zoom, onValueChange = { draft = art.copy(crop = art.crop.copy(zoom = it)) },
                        modifier = Modifier.semantics { contentDescription = zoomLabel }, valueRange = 1f..3f)
                    Text(stringResource(R.string.icon_crop_pan), style = MaterialTheme.typography.bodySmall)
                }
                inputs.forEachIndexed { index, value ->
                    OutlinedTextField(value, { next -> inputs = inputs.toMutableList().also { it[index] = java.text.Normalizer.normalize(next, java.text.Normalizer.Form.NFKC).trim() } },
                        label = { Text(stringResource(R.string.icon_layer, index + 1)) }, singleLine = true, isError = !valid(value),
                        placeholder = { Text("#RRGGBB / #AARRGGBB") })
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (swatch in listOf("#FFFFFF","#212121","#D65750","#E5A143","#338B76","#3479BC","#875DA3")) {
                            val label = stringResource(R.string.icon_layer, index + 1) + " " + swatch
                            Box(Modifier.size(32.dp).semantics { contentDescription = label }.clickable {
                                inputs = inputs.toMutableList().also { it[index] = swatch }
                            }, contentAlignment = Alignment.Center) {
                                Spacer(Modifier.size(20.dp).background(Color(AndroidColor.parseColor(swatch)), CircleShape)
                                    .border(1.dp,MaterialTheme.colorScheme.outline,CircleShape))
                            }
                        }
                    }
                }
                if (art != null) Text(stringResource(R.string.icon_color_hint), style = MaterialTheme.typography.bodySmall)
                if (art != null) TextButton(onClick = { draft = null }) { Text(stringResource(R.string.icon_default)) }
            } else if (collection == null) LazyColumn(Modifier.heightIn(max = 350.dp)) {
                item { TextButton(enabled = !busy, onClick = {
                    val drawable = requireNotNull(context.getDrawable(if (owner == StudioSettings.AGENT) R.drawable.studio_spark else R.drawable.studio_layers))
                    drawable.mutate().setTint(context.getColor(R.color.management_accent))
                    draft = StudioArt.from(context.getString(R.string.icon_default), drawable)
                    browse = false
                }) { Text(stringResource(R.string.icon_default)) } }
                items(sources, key = { it.key }) { source ->
                    WorkspaceRow(R.drawable.studio_grid,source.name,"",{
                        scope.launch { runWork {
                            items = withContext(Dispatchers.IO) { source.items() }
                            collection = source; search = ""
                        } }
                    }, enabled = !busy)
                }
            } else {
                OutlinedTextField(search, { search = it }, singleLine = true, label = { Text(stringResource(R.string.icon_search)) })
                val matches = remember(items,search) { items.filter { it.label.contains(search,true) || it.id.contains(search,true) } }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    if (matches.isEmpty()) item { Text(stringResource(R.string.workspace_no_matches)) }
                    items(matches, key = { it.id }) { choice ->
                        val thumbnail by produceState<Bitmap?>(null, choice) {
                            value = withContext(Dispatchers.IO) { runCatching { choice.load()?.toBitmap(64,64) }.getOrNull() }
                        }
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                            scope.launch { runWork {
                                draft = withContext(Dispatchers.IO) { StudioArt.from(choice.label, requireNotNull(choice.load())) }
                                collection = null; browse = false
                            } }
                        }.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StudioGlyph(thumbnail,R.drawable.studio_grid); Text(choice.label)
                        }
                    }
                }
            }
        } }, confirmButton = { if (!browse) TextButton(enabled = !busy && inputs.all(::valid), onClick = { save(colored) }) {
            Text(stringResource(R.string.ui_save))
        } }, dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text(stringResource(if (browse) R.string.ui_back else android.R.string.cancel)) } })
}
