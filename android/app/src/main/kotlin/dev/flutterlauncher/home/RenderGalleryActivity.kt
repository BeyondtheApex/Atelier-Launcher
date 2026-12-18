package dev.flutterlauncher.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.lifecycleScope
import dev.flutterlauncher.contract.IRunner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

private data class RenderItem(val name: String, val generation: String, val modified: Long, val bytes: Long) {
    val video get() = name.endsWith(".mp4")
}

class RenderGalleryActivity : ComponentActivity() {
    private val project get() = requireNotNull(intent.getStringExtra("project"))
    private val builtinRoot get() = File(getExternalFilesDir(null) ?: filesDir, ProfileStore.BUILTIN).toPath()
    private var refresh by mutableIntStateOf(0)
    private var saving by mutableStateOf(false)
    private val decoders = Semaphore(2)
    private var pending: RenderItem? = null
    private fun picker(mime: String) = registerForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val item = pending
        pending = null
        if (uri != null && item != null) save(item, uri)
    }
    private val imagePicker = picker("image/png")
    private val videoPicker = picker("video/mp4")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString("filename")?.let {
            pending = RenderItem(it, savedInstanceState.getString("generation").orEmpty(), 0, 0)
        }
        val window = WorkspaceWindow(this) { Gallery() }
        window.subtitle(intent.getStringExtra("name").orEmpty())
        window.action(R.drawable.studio_refresh, R.string.git_refresh, false) { refresh++ }
        ManagerWindow.installShell(this, window)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        pending?.let { outState.putString("filename", it.name); outState.putString("generation", it.generation) }
        super.onSaveInstanceState(outState)
    }

    private fun list(): List<RenderItem> {
        val result = if (project == ProfileStore.BUILTIN) RenderFiles.list(builtinRoot)
            else DraftTransfer(this, project).metadata("project.renders")
        val rows = result.getJSONArray("items")
        return List(rows.length()) { i ->
            val row = rows.getJSONObject(i)
            RenderItem(row.getString("name"), result.optString("generation"), row.getLong("modified"), row.getLong("bytes"))
        }.sortedByDescending { it.modified }
    }

    private suspend fun open(item: RenderItem): ParcelFileDescriptor {
        if (project == ProfileStore.BUILTIN) return ParcelFileDescriptor.open(
            RenderFiles.path(builtinRoot, item.name).toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        return withRunner(this) { runner, _ ->
            runner.openRender(IRunner.PROTOCOL_VERSION, project, item.generation, item.name)
        }
    }

    private fun save(item: RenderItem, target: Uri? = null) {
        if (saving) return
        if (Build.VERSION.SDK_INT < 29 && target == null) {
            pending = item
            (if (item.video) videoPicker else imagePicker).launch(item.name)
            return
        }
        saving = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseInputStream(open(item)).use { input ->
                        if (target == null) RenderMedia.publish(this@RenderGalleryActivity, input, item.name, item.video)
                        else checkNotNull(contentResolver.openOutputStream(target)).use { input.copyTo(it) }
                    }
                }
                Toast.makeText(applicationContext, if (target == null) R.string.render_saved else R.string.render_document, Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { Toast.makeText(applicationContext, R.string.render_error, Toast.LENGTH_LONG).show() }
            finally { saving = false }
        }
    }

    @Composable private fun Gallery() {
        var rows by remember { mutableStateOf<List<RenderItem>?>(null) }
        var error by remember { mutableStateOf(false) }
        var selected by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(refresh) {
            error = false
            rows = null
            try { rows = withContext(Dispatchers.IO) { list() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = true }
        }
        val entries = rows
        if (entries.isNullOrEmpty()) {
            Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                if (error) TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.render_failed)) }
                else if (entries == null) CircularProgressIndicator()
                else Text(stringResource(R.string.render_empty))
            }
            return
        }
        LazyVerticalGrid(GridCells.Adaptive(148.dp), contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(entries, key = { it.name }) { item ->
                Card(onClick = { selected = item.name }) {
                    Box(Modifier.fillMaxWidth().aspectRatio(0.85f), contentAlignment = Alignment.Center) {
                        Picture(item, false)
                        if (item.video) Icon(painterResource(R.drawable.studio_play), "MP4",
                            Modifier.align(Alignment.BottomStart).padding(8.dp)
                                .background(Color.Black.copy(alpha = .72f), RoundedCornerShape(16.dp))
                                .padding(horizontal = 10.dp, vertical = 5.dp).size(18.dp), tint = Color.White)
                    }
                    Column(Modifier.padding(10.dp)) {
                        Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.name.takeLast(3).uppercase() + " · " + Formatter.formatFileSize(this@RenderGalleryActivity, item.bytes),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        entries.find { it.name == selected }?.let { item ->
            Dialog(onDismissRequest = { selected = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding()) {
                        Text(item.name, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                            if (item.video) Movie(item) else Picture(item, true)
                        }
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { selected = null }) { Text(stringResource(R.string.render_close)) }
                            Button(onClick = { save(item) }, enabled = !saving, modifier = Modifier.weight(1f, fill = false)) {
                                Icon(painterResource(R.drawable.studio_download), null)
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(if (saving) R.string.render_saving else R.string.render_save))
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun decode(item: RenderItem, full: Boolean): Bitmap = open(item).use { fd ->
        if (item.video) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(fd.fileDescriptor)
                checkNotNull(if (Build.VERSION.SDK_INT >= 27)
                    retriever.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 520, 600)
                    else retriever.frameAtTime)
            } finally { retriever.release() }
        } else {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, opts)
            require(opts.outWidth > 0 && opts.outHeight > 0)
            opts.inJustDecodeBounds = false
            opts.inSampleSize = 1
            val edge = if (full) 4096 else 680
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > edge) opts.inSampleSize *= 2
            checkNotNull(BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, opts))
        }
    }

    @Composable private fun Picture(item: RenderItem, full: Boolean) {
        var failed by remember(item) { mutableStateOf(false) }
        val bitmap by produceState<Bitmap?>(null, item, full) {
            try { value = decoders.withPermit { withContext(Dispatchers.IO) { decode(item, full) } } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
        val image = bitmap
        if (failed) Text(stringResource(R.string.render_invalid), color = if (full) Color.White else LocalContentColor.current)
        else if (image == null) CircularProgressIndicator(Modifier.size(24.dp))
        else {
            var zoom by remember { mutableFloatStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            var bounds = Modifier.fillMaxSize()
            if (full) bounds = bounds.clipToBounds().transformable(rememberTransformableState { scale, pan, _ ->
                zoom = (zoom * scale).coerceIn(1f, 6f)
                offset = if (zoom == 1f) Offset.Zero else offset + pan
            })
            if (image.hasAlpha()) bounds = bounds.drawBehind {
                val tile = 12.dp.toPx()
                drawRect(Color(0xfff3f3f3))
                for (y in 0..(size.height / tile).toInt()) for (x in (y % 2)..(size.width / tile).toInt() step 2)
                    drawRect(Color(0xffdedede), Offset(x * tile, y * tile), Size(tile, tile))
            }
            Image(image.asImageBitmap(), null, bounds.graphicsLayer {
                scaleX = zoom; scaleY = zoom; translationX = offset.x; translationY = offset.y
            }, contentScale = if (full) ContentScale.Fit else ContentScale.Crop)
        }
    }

    @Composable private fun Movie(item: RenderItem) {
        var path by remember(item) { mutableStateOf<File?>(null) }
        var failed by remember(item) { mutableStateOf(false) }
        LaunchedEffect(item) {
            var temp: File? = null
            try {
                path = withContext(Dispatchers.IO) {
                    val file = File.createTempFile("view-", ".mp4", cacheDir)
                    temp = file
                    ParcelFileDescriptor.AutoCloseInputStream(open(item)).use { input ->
                        file.outputStream().use { input.copyTo(it, 65536) }
                    }
                    file
                }
                awaitCancellation()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
            finally { temp?.delete() }
        }
        val file = path
        if (failed) Text(stringResource(R.string.render_invalid), color = Color.White)
        else if (file == null) CircularProgressIndicator()
        else AndroidView(factory = { context ->
            VideoView(context).apply {
                setMediaController(MediaController(context))
                setOnErrorListener { _, _, _ -> failed = true; true }
                setVideoPath(file.absolutePath)
                start()
            }
        }, modifier = Modifier.fillMaxSize(), onRelease = { it.stopPlayback() })
    }
}
