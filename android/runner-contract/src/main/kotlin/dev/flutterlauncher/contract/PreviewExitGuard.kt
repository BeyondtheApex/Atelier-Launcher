package dev.flutterlauncher.contract

import android.app.Activity
import android.os.SystemClock
import android.widget.Toast

/** Counts only unhandled back presses in the same foreground preview. */
class PreviewExitGuard(private val activity: Activity, private val message: Int = R.string.preview_back_again) {
    private var deadline = 0L
    private var hint: Toast? = null

    fun back(exit: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (deadline > now) {
            reset()
            exit()
        } else {
            deadline = now + 2000
            hint?.cancel()
            hint = Toast.makeText(activity, message, Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    fun reset() {
        deadline = 0L
        hint?.cancel()
        hint = null
    }
}
