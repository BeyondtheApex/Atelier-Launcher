package dev.flutterlauncher.home

import android.app.Activity
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

class ManagerTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = getString(R.string.manager_name)
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::openProjects) else openProjects()
    }

    @Suppress("DEPRECATION")
    private fun openProjects() {
        val intent = Intent(this, ManagerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            startActivityAndCollapse(pending)
        } else startActivityAndCollapse(intent)
    }

    companion object {
        fun request(activity: Activity) {
            fun show(message: Int) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            if (Build.VERSION.SDK_INT >= 33) {
                val bar = activity.getSystemService(StatusBarManager::class.java)
                if (bar != null) try {
                    bar.requestAddTileService(ComponentName(activity, ManagerTileService::class.java),
                        activity.getString(R.string.manager_name), Icon.createWithResource(activity, R.drawable.studio_layers),
                        activity.mainExecutor) { result ->
                        when (result) {
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> show(R.string.manager_tile_ready)
                            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                            else -> show(R.string.manager_tile_manual)
                        }
                    }
                    return
                } catch (_: RuntimeException) { /* Some system panels only support manual editing. */ }
            }
            show(R.string.manager_tile_manual)
        }
    }
}
