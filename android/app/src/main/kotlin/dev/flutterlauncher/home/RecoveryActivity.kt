package dev.flutterlauncher.home

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

class RecoveryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WorkspaceTheme {
                Surface(Modifier.fillMaxSize()) {
                    Text(stringResource(R.string.ui_no_first_frame_restoring_a_working_desktop),
                        Modifier.safeDrawingPadding().padding(16.dp))
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!intent.getBooleanExtra("builtin", false)) {
            val recovery = ProfileStore(this).use { store ->
                val db = store.readableDatabase
                val starting = DesktopDeployment.get(db, "starting") ?: return finish()
                val active = DesktopDeployment.get(db, "active")
                if (starting == active) DesktopDeployment.get(db, "previous") else active
            }
            if (recovery != null && DesktopDeployment.activateReviewed(this, recovery)) return
        }
        if (!DesktopDeployment.activateReviewed(this, DesktopDeployment.Version.builtin())) {
            Toast.makeText(this, R.string.rebuild_project, Toast.LENGTH_LONG).show()
        }
    }
}
