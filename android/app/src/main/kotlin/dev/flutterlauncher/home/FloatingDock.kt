package dev.flutterlauncher.home

import android.app.Activity
import android.graphics.Rect
import android.util.AtomicFile
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** A wrap-content overlay leaves hit testing and rendering outside the dock to the Flutter surface. */
internal class FloatingDock(activity: Activity, private val preview: Boolean = false, content: @Composable (Modifier) -> Unit) {
    private val host = activity.findViewById<FrameLayout>(android.R.id.content)
    val view = ComposeView(activity)
    private val area = Rect()
    private val location = IntArray(2)
    private val margin = (10 * activity.resources.displayMetrics.density).roundToInt()
    private val previous = AtomicFile(File(activity.noBackupFilesDir, "agent-button-position"))
    private val saved = if (preview) AtomicFile(File(activity.noBackupFilesDir, "preview-dock-position")) else previous
    private var horizontal = 1f
    private var vertical = .54f
    private var moving = false
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (!moving) place() }

    init {
        val owner = activity as LifecycleOwner
        view.setViewTreeLifecycleOwner(owner)
        view.setViewTreeSavedStateRegistryOwner((activity as? SavedStateRegistryOwner) ?: DockStateOwner(owner))
        view.setContent {
            WorkspaceTheme {
                content(Modifier.pointerInput(this@FloatingDock) {
                    detectDragGestures(onDragStart = { moving = true }, onDragEnd = ::settle, onDragCancel = { moving = false; place() }) { change, delta ->
                        change.consume()
                        bounds()
                        view.x = (view.x + delta.x).coerceIn(area.left.toFloat(), area.right.toFloat())
                        view.y = (view.y + delta.y).coerceIn(area.top.toFloat(), area.bottom.toFloat())
                    }
                })
            }
        }
        host.addView(view, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.LEFT))
        host.addOnLayoutChangeListener(layout)
        view.addOnLayoutChangeListener(layout)
        restore()
    }

    fun restore() {
        try {
            val position = try { saved.openRead() } catch (missing: java.io.FileNotFoundException) {
                if (!preview) throw missing
                previous.openRead()
            }
            DataInputStream(position).use { input ->
                val x = input.readFloat()
                val y = input.readFloat()
                if (x.isFinite() && y.isFinite()) {
                    horizontal = x.coerceIn(0f, 1f)
                    vertical = y.coerceIn(0f, 1f)
                }
            }
        } catch (_: IOException) { /* First launch uses the trailing edge. */ }
        place()
    }

    private fun bounds() {
        host.getWindowVisibleDisplayFrame(area)
        host.getLocationOnScreen(location)
        area.offset(-location[0], -location[1])
        if (!area.intersect(0, 0, host.width, host.height)) area.set(0, 0, host.width, host.height)
        area.inset(margin, margin)
        area.right = maxOf(area.left, area.right - view.width)
        area.bottom = maxOf(area.top, area.bottom - view.height)
    }

    private fun place() {
        if (view.width == 0) return
        bounds()
        view.x = area.left + area.width() * horizontal
        view.y = area.top + area.height() * vertical
    }

    private fun settle() {
        moving = false
        bounds()
        horizontal = ((view.x - area.left) / maxOf(1, area.width())).coerceIn(0f, 1f)
        vertical = ((view.y - area.top) / maxOf(1, area.height())).coerceIn(0f, 1f)
        place()
        val output = try { saved.startWrite() } catch (_: IOException) { return }
        try {
            val data = DataOutputStream(output)
            data.writeFloat(horizontal)
            data.writeFloat(vertical)
            saved.finishWrite(output)
        } catch (_: IOException) { saved.failWrite(output) }
    }

    fun remove() {
        host.removeOnLayoutChangeListener(layout)
        view.removeOnLayoutChangeListener(layout)
        host.removeView(view)
    }
}

/** FlutterActivity supplies a lifecycle but has no AndroidX saved-state registry. */
private class DockStateOwner(host: LifecycleOwner) : SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry
    init {
        controller.performAttach()
        controller.performRestore(null)
        host.lifecycle.addObserver(LifecycleEventObserver { _, event -> lifecycle.handleLifecycleEvent(event) })
    }
}
