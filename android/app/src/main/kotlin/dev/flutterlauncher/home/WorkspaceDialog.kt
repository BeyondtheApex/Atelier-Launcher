package dev.flutterlauncher.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val LocalManagementDialogs = staticCompositionLocalOf { false }

internal fun Window.managementBackdrop() {
    addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    setDimAmount(.48f)
    if (Build.VERSION.SDK_INT >= 31) {
        addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        attributes = attributes.apply { blurBehindRadius = (18 * context.resources.displayMetrics.density).toInt() }
    }
}

/** The same title, body and action regions serve management pages and floating hosts. */
@Composable
internal fun WorkspaceDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    leadingButton: (@Composable () -> Unit)? = null,
    text: @Composable () -> Unit
) {
    val screen = LocalConfiguration.current
    Dialog(onDismissRequest, DialogProperties(usePlatformDefaultWidth = false)) {
        if (LocalManagementDialogs.current) {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            DisposableEffect(window) { window?.managementBackdrop(); onDispose {} }
        }
        Surface(
            modifier = Modifier.width((screen.screenWidthDp.dp - 30.dp).coerceIn(1.dp, 475.dp))
                .heightIn(max = screen.screenHeightDp.dp * 0.85f),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column {
                if (title != null) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.titleMedium, title)
                    }
                    HorizontalDivider()
                }
                Box(Modifier.weight(1f, fill = false).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                }
                HorizontalDivider()
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalArrangement = Arrangement.Center) {
                    if (leadingButton != null) {
                        leadingButton()
                        Spacer(Modifier.weight(1f))
                    }
                    dismissButton?.invoke()
                    confirmButton()
                }
            }
        }
    }
}
