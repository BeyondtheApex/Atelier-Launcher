package dev.flutterlauncher.home

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.compose.extendedspans.ExtendedSpans
import com.mikepenz.markdown.compose.extendedspans.RoundedCornerSpanPainter
import com.mikepenz.markdown.model.markdownExtendedSpans
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.compose.elements.MarkdownCodeFence
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownTypography
import org.json.JSONArray
import org.json.JSONObject

internal fun structuredJson(source: String): Any? = runCatching {
    if (source.trimStart().firstOrNull() !in listOf('{', '[')) return@runCatching null
    val parser = org.json.JSONTokener(source)
    parser.nextValue().takeIf { parser.nextClean().code == 0 }
}.getOrNull()

private fun prettyJson(value: Any?): String? = when (value) {
    is JSONObject -> value.toString(2)
    is JSONArray -> value.toString(2)
    else -> null
}

@Composable private fun AgentCode(source: String, language: String?) {
    val context = LocalContext.current
    val title = language?.takeIf { it.isNotBlank() } ?: stringResource(R.string.studio_code)
    val text = remember(source, language) {
        if (language.equals("json", ignoreCase = true)) prettyJson(structuredJson(source)) ?: source else source
    }
    Surface(Modifier.fillMaxWidth().padding(vertical = 4.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.small) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                AgentButton(R.drawable.studio_copy, R.string.ui_copy) {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(title, source))
                }
            }
            HorizontalDivider()
            Text(text, Modifier.horizontalScroll(rememberScrollState()).padding(10.dp),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        }
    }
}

@Composable internal fun AgentMarkdown(source: String, modifier: Modifier = Modifier) {
    val type = MaterialTheme.typography
    val uriHandler = LocalUriHandler.current
    val webLinks = remember(uriHandler) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (uri.startsWith("https://", true) || uri.startsWith("http://", true)) uriHandler.openUri(uri)
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides webLinks) {
        Markdown(source, modifier = modifier, typography = markdownTypography(
            paragraph = type.bodyMedium, code = type.bodySmall.copy(fontFamily = FontFamily.Monospace),
            inlineCode = type.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            h1 = type.titleLarge, h2 = type.titleMedium, h3 = type.titleSmall
        ), extendedSpans = markdownExtendedSpans {
            remember {
                ExtendedSpans(RoundedCornerSpanPainter(
                    cornerRadius = 4.sp,
                    padding = RoundedCornerSpanPainter.TextPaddingValues(horizontal = 2.sp),
                    topMargin = 2.sp, bottomMargin = 2.sp
                ))
            }
        }, components = markdownComponents(codeFence = { node ->
            MarkdownCodeFence(node.content, node.node) { code, language, _ -> AgentCode(code, language) }
        }))
    }
}
