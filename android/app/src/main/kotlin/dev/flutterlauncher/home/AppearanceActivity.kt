package dev.flutterlauncher.home

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

class AppearanceActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val shell = WorkspaceWindow(this) {
            AppearanceScreen(
                fonts = { startActivity(Intent(this, FontManagerActivity::class.java)) },
                icons = { openActive { IconManagerActivity.intent(this, it.project(), it.profile()) } },
                wallpaper = ::openWallpaper,
                display = { startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS)) }
            )
        }
        shell.subtitle(R.string.workspace_appearance_intro)
        ManagerWindow.installShell(this, shell)
    }

    private fun openActive(destination: (DesktopDeployment.Version) -> Intent) {
        val active = ProfileStore(this).use { DesktopDeployment.active(it.readableDatabase) }
        startActivity(destination(active))
    }

    private fun openWallpaper() {
        val origin = intent.getBundleExtra(WallpaperFrame.ORIGIN)
        val scope = ProfileStore(this).use { ShellOrigin.read(this, it) }
        startActivity(WallpaperActivity.intent(this, scope.project, scope.profile, "settings")
            .putExtra(WallpaperFrame.ORIGIN, origin))
    }
}

@Composable
private fun AppearanceScreen(fonts: () -> Unit, icons: () -> Unit, wallpaper: () -> Unit, display: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WorkspaceSection(R.string.workspace_assets) {
            WorkspaceRow(R.drawable.studio_type, stringResource(R.string.font_manager), stringResource(R.string.workspace_font_note), fonts)
            HorizontalDivider()
            WorkspaceRow(R.drawable.studio_grid, stringResource(R.string.icons_manager), stringResource(R.string.workspace_wall_note), icons)
            HorizontalDivider()
            WorkspaceRow(R.drawable.studio_brush, stringResource(R.string.ui_wallpaper), stringResource(R.string.workspace_wall_note), wallpaper)
        }
        WorkspaceSection(R.string.studio_color_mode) {
            val mode = if (isSystemInDarkTheme()) R.string.studio_system_dark else R.string.studio_system_light
            WorkspaceRow(R.drawable.studio_sliders, stringResource(mode), "", display)
            HorizontalDivider()
            ColorPermission()
        }
        Spacer(Modifier.height(56.dp))
    }
}

@Composable
internal fun WorkspaceSection(title: Int, trailing: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    val wide = LocalConfiguration.current.screenWidthDp > 760
    Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = if (wide) 22.dp else 12.dp, vertical = if (wide) 18.dp else 9.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(title), Modifier.weight(1f).padding(vertical = 5.dp), style = if (wide) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                trailing()
            }
            content()
        }
    }
}

@Composable
internal fun WorkspaceRow(icon: Int, name: String, detail: String, open: () -> Unit, value: String = "", enabled: Boolean = true, artwork: android.graphics.Bitmap? = null) {
    val wide = LocalConfiguration.current.screenWidthDp > 760
    Surface(onClick = open, enabled = enabled, modifier = Modifier.alpha(if (enabled) 1f else .62f)) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (wide) 62.dp else 46.dp).padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primaryContainer) {
                Box(Modifier.size(if (wide) 34.dp else 28.dp), contentAlignment = Alignment.Center) { StudioGlyph(artwork, icon) }
            }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (value.isNotEmpty()) Text(value, Modifier.padding(end = 5.dp), style = MaterialTheme.typography.labelMedium)
            if (enabled) Glyph(R.drawable.studio_chev)
        }
    }
}
