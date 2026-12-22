package dev.atelier.launcher

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.res.colorResource

@Composable
internal fun WorkspaceTheme(content: @Composable () -> Unit) {
    val c = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var profile by remember { mutableStateOf(ProfileTheme()) }
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(c) {
        val events = ProfileStore(c).use { StorageEvents(c,it.active(),{}, {}, { refresh++ }) }
        onDispose { events.close() }
    }
    LaunchedEffect(lifecycle, refresh) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            profile = withContext(Dispatchers.IO) { ProfileTheme.current(c) }
        }
    }
    val dark = when (profile.mode) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = if (profile.seed != null) {
        val accent = Color(requireNotNull(profile.seed))
        val primary = if (dark) androidx.compose.ui.graphics.lerp(accent,Color.White,.58f) else accent
        val container = androidx.compose.ui.graphics.lerp(base.surface,accent,if (dark) .45f else .18f)
        base.copy(primary = primary, onPrimary = if (primary.luminance() > .18f) Color.Black else Color.White,
            primaryContainer = container, onPrimaryContainer = base.onSurface)
    } else if (profile.mode != "system") base else base.copy(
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
