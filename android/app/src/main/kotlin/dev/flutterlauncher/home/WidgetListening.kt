package dev.flutterlauncher.home

/** One AppWidgetHost serves all pages. Keep bindings, but stop delivery when
 * the last surface leaves the viewport or the activity goes into background. */
internal class WidgetListening(private val change: (Boolean) -> Unit) {
    private val active = mutableSetOf<Int>()
    private var foreground = false
    private var listening = false

    fun setActive(widgetId: Int, visible: Boolean) {
        if (visible) active.add(widgetId) else active.remove(widgetId)
        sync()
    }

    fun setForeground(value: Boolean) {
        foreground = value
        sync()
    }

    private fun sync() {
        val needed = foreground && active.isNotEmpty()
        if (needed == listening) return
        change(needed)
        listening = needed
    }
}
