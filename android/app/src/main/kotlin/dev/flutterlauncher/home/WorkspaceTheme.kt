package dev.flutterlauncher.home

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.colorResource

@Composable
internal fun WorkspaceTheme(content: @Composable () -> Unit) {
    val base = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = colorResource(R.color.management_accent),
        onPrimary = colorResource(R.color.management_on_accent),
        primaryContainer = colorResource(R.color.management_active),
        background = colorResource(R.color.management_background),
        surface = colorResource(R.color.management_card),
        onBackground = colorResource(R.color.management_ink),
        onSurface = colorResource(R.color.management_ink),
        onSurfaceVariant = colorResource(R.color.management_secondary),
        outlineVariant = colorResource(R.color.management_line),
        error = colorResource(R.color.management_error)
    )
    MaterialTheme(colorScheme = scheme) {
        androidx.compose.runtime.CompositionLocalProvider(LocalContentColor provides scheme.onBackground, content = content)
    }
}
