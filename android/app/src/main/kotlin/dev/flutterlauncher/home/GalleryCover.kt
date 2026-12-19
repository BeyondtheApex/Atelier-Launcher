package dev.flutterlauncher.home

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val coverLoads = Semaphore(2)

@Composable
internal fun GalleryCover(item: ProjectItem, active: Boolean, refresh: Int, frame: Modifier, menuOpen: Boolean,
                          overlay: @Composable BoxScope.() -> Unit) {
    val context = LocalContext.current
    val renders = remember(item.id) { ProjectRenders(context, item.id) }
    var covers by remember(item.id) { mutableStateOf<List<RenderItem>?>(null) }
    var index by rememberSaveable(item.id) { mutableIntStateOf(0) }
    var failed by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(renders, refresh) {
        try {
            covers = if (item.published != null) emptyList() else coverLoads.withPermit {
                withContext(Dispatchers.IO) { renders.covers() }
            }
            if (index !in covers.orEmpty().indices) index = 0
            failed = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    val list = covers.orEmpty()
    val media = list.getOrNull(index)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (active && !menuOpen && list.size > 1) LaunchedEffect(lifecycle, media, list.size) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(if (media?.video == true) 10000L else 5000L)
            index = (index + 1) % list.size
        }
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        if (list.size > 1) {
            val dots = rememberLazyListState()
            LaunchedEffect(index) {
                if (dots.layoutInfo.visibleItemsInfo.none { it.index == index }) dots.scrollToItem(index)
            }
            LazyRow(state = dots, horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
                items(list.size) { i ->
                    val description = stringResource(R.string.gallery_media_number, i + 1, list.size)
                    Box(Modifier.size(36.dp).clickable(role = Role.Button) { index = i }
                        .semantics { contentDescription = description; selected = i == index },
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.height(7.dp).width(if (i == index) 18.dp else 7.dp)
                            .background(if (i == index) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f), CircleShape))
                    }
                }
            }
        }
        Box(Modifier.weight(1f, fill = false).fillMaxWidth(), contentAlignment = Alignment.Center) {
            key(media) {
                CoverFrame(item, renders, media, frame, active, when {
                    failed -> R.string.gallery_unavailable
                    covers != null && media == null -> R.string.gallery_empty
                    else -> 0
                }, overlay)
            }
        }
    }
}

@Composable
private fun CoverFrame(item: ProjectItem, renders: ProjectRenders, media: RenderItem?, frame: Modifier,
                       active: Boolean, fallback: Int, overlay: @Composable BoxScope.() -> Unit) {
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var invalid by remember { mutableStateOf(false) }
    LaunchedEffect(media) {
        if (media == null) return@LaunchedEffect
        try {
            image = coverLoads.withPermit {
                withContext(Dispatchers.IO) { renders.decode(media, if (media.video) 720 else 1600) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { invalid = true }
    }
    val message = if (invalid) R.string.gallery_unavailable else fallback
    val poster = image
    val builtin = if (item.id == ProfileStore.BUILTIN && image == null) painterResource(R.drawable.folio_preview) else null
    var videoAspect by remember(media) { mutableFloatStateOf(0f) }
    val aspect = when {
        videoAspect > 0f -> videoAspect
        poster != null -> poster.width.toFloat() / poster.height
        builtin != null -> builtin.intrinsicSize.width / builtin.intrinsicSize.height
        else -> 0f
    }
    val size = if (aspect > 0f) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize()
    Box(size.then(frame), contentAlignment = Alignment.Center) {
        when {
            poster != null -> Image(poster.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            builtin != null -> Image(builtin, null,
                Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            message == 0 -> CircularProgressIndicator(Modifier.size(28.dp))
            else -> Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(painterResource(R.drawable.studio_gallery), null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(10.dp))
                Text(stringResource(if (item.published != null) R.string.gallery_saved else message),
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium)
            }
        }
        media?.takeIf { it.video && active }?.let { video -> key(video) { LoopingCover(renders, video) { videoAspect = it } } }
        overlay()
    }
}

// TextureView participates in the pager's clipping and transforms. Keep the poster until the first frame.
@Composable
private fun LoopingCover(renders: ProjectRenders, video: RenderItem, onAspect: (Float) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var visible by remember { mutableStateOf(false) }
    AndroidView(modifier = Modifier.fillMaxSize(), factory = { context ->
        TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) { texture = surface }
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { texture = null; return true }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
    }, update = { it.alpha = if (visible) 1f else .001f })
    val target = texture ?: return
    LaunchedEffect(target, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val surface = Surface(target)
            val player = MediaPlayer()
            try {
                player.setSurface(surface)
                player.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) onAspect(w.toFloat() / h) }
                player.setOnInfoListener { _, code, _ ->
                    if (code == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) visible = true
                    false
                }
                player.setOnErrorListener { _, _, _ -> visible = false; true }
                player.setOnPreparedListener {
                    it.setVolume(0f, 0f)
                    it.isLooping = true
                    it.start()
                }
                withContext(Dispatchers.IO) {
                    renders.open(video).use { player.setDataSource(it.fileDescriptor) }
                }
                player.prepareAsync()
                awaitCancellation()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep the poster if this device cannot play the encoding. */ }
            finally {
                visible = false
                player.release()
                surface.release()
            }
        }
    }
}
