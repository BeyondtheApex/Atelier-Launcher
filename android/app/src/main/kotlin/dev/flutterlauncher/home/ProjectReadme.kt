package dev.flutterlauncher.home

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit

internal fun readmeImagePath(link: String): String? {
    val uri = try { URI(link.replace(" ", "%20")) } catch (_: Exception) { return null }
    if (uri.isAbsolute || uri.rawAuthority != null || link.startsWith("//")) return null
    val path = uri.path?.removePrefix("/") ?: return null
    val segments = path.split('/').filter { it != "." }
    if (segments.isEmpty() || segments.any { it.isEmpty() || it == ".." || '\\' in it || ':' in it || it.any { c -> c.code < 32 } }) return null
    return segments.joinToString("/").takeIf { it.length <= 1024 }
}

internal fun readmeFile(names: List<String>): String? =
    listOf("README.md", "README.markdown", "README", "README.txt").firstNotNullOfOrNull { target ->
        names.find { it == target } ?: names.find { it.equals(target, ignoreCase = true) }
    }

private fun readReadme(context: Context, item: ProjectItem): String? {
    if (item.published != null) return null
    fun source(method: String, args: Map<String, Any>) =
        RunnerSourceClient.read(context, item.id, ProjectOperation(method, args)) as Map<*, *>
    fun read(path: String) = (source("files.read", mapOf("path" to path))["text"] as? String)
        ?.removePrefix("\uFEFF")?.takeIf { it.isNotBlank() }
    read("README.md")?.let { return it }
    val names = mutableListOf<String>()
    var after = ""
    do {
        val page = source("files.list", mapOf("limit" to 200, "after" to after))
        for (file in (page["items"] as List<*>).filterIsInstance<Map<*, *>>()) {
            if (file["type"] == "file") names += file["path"] as String
        }
        after = page["next"] as? String ?: break
    } while (after.isNotEmpty())
    return readmeFile(names)?.let(::read)
}

private val readmeHttp by lazy {
    OkHttpClient.Builder().followSslRedirects(false).callTimeout(12, TimeUnit.SECONDS).build()
}

private class ReadmeImages(
    private val context: Context, private val project: String, private val allowRemote: Boolean
) : ImageTransformer {
    private val loads = Semaphore(2)
    private fun bytes(link: String): ByteArray {
        if (allowRemote && link.startsWith("https://", true)) {
            val request = Request.Builder().url(link).build()
            return readmeHttp.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                val body = requireNotNull(response.body)
                check(!body.source().request(WorkspaceFiles.MAX_BYTES + 1L))
                body.bytes()
            }
        }
        val path = requireNotNull(readmeImagePath(link))
        if (project == ProfileStore.BUILTIN) {
            require(path.startsWith("assets/"))
            return context.assets.open("flutter_assets/$path").use { stream ->
                require(stream.available() <= WorkspaceFiles.MAX_BYTES)
                stream.readBytes()
            }
        }
        val result = DraftTransfer(context, project).metadata("project.attachment", mapOf("path" to path))
        return Base64.decode(result.getString("content"), Base64.NO_WRAP)
    }

    @Composable override fun transform(link: String): ImageData? {
        val image by produceState<BitmapPainter?>(null, this, link) {
            value = null
            try {
                value = loads.withPermit {
                    withContext(Dispatchers.IO) {
                        val bytes = bytes(link)
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        require(options.outWidth > 0 && options.outHeight > 0)
                        options.inJustDecodeBounds = false
                        options.inSampleSize = 1
                        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 1440) options.inSampleSize *= 2
                        BitmapPainter(checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)).asImageBitmap())
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Keep an image placeholder without interrupting the document. */ }
        }
        return image?.let { ImageData(it, Modifier.widthIn(max = 720.dp)) }
            ?: ImageData(painterResource(R.drawable.studio_gallery), Modifier.size(28.dp), stringResource(R.string.gallery_broken))
    }
}

@Composable
internal fun ProjectReadme(item: ProjectItem, dismiss: () -> Unit) {
    val context = LocalContext.current
    var retry by remember { mutableIntStateOf(0) }
    var text by remember(item.id) { mutableStateOf<String?>(null) }
    var message by remember(item.id) { mutableIntStateOf(0) }
    var remote by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id, retry) {
        message = 0
        try {
            text = withContext(Dispatchers.IO) { readReadme(context, item) }
            if (text == null) message = R.string.gallery_missing
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = R.string.gallery_read_error }
    }
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().widthIn(max = 780.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("README · " + item.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.ui_close)) }
                }
                HorizontalDivider()
                val source = text
                if (source == null) {
                    Column(Modifier.weight(1f).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (message == 0) CircularProgressIndicator()
                        else {
                            Text(stringResource(message))
                            TextButton(onClick = { retry++ }) { Text(stringResource(R.string.ui_retry)) }
                        }
                    }
                } else {
                    val images = remember(item.id, remote) { ReadmeImages(context, item.id, remote) }
                    val handler = LocalUriHandler.current
                    val links = remember(handler) {
                        object : UriHandler {
                            override fun openUri(uri: String) {
                                if (uri.startsWith("https://", true) || uri.startsWith("http://", true))
                                    runCatching { handler.openUri(uri) }
                            }
                        }
                    }
                    Column(Modifier.widthIn(max = 740.dp).verticalScroll(rememberScrollState()).padding(18.dp)) {
                        if (!remote && source.contains("https://", true) && source.contains("![")) {
                            OutlinedButton({ remote = true }) { Text(stringResource(R.string.gallery_remote)) }
                        }
                        CompositionLocalProvider(LocalUriHandler provides links) {
                            key(remote) { SelectionContainer {
                                val type = MaterialTheme.typography
                                Markdown(source, imageTransformer = images, typography = markdownTypography(
                                    paragraph = type.bodyLarge, h1 = type.headlineSmall, h2 = type.titleLarge,
                                    h3 = type.titleMedium, code = type.bodySmall.copy(fontFamily = FontFamily.Monospace)
                                ))
                            } }
                        }
                    }
                }
            }
        }
    }
}
