package dev.flutterlauncher.runner

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.flutterlauncher.contract.RunnerPeer

class RunnerSetupActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(RunnerPeer.HOME).putExtra(RunnerPeer.MANAGER_ENTRY, true)
        runCatching {
            RunnerPeer.uid(this, RunnerPeer.HOME)
            startActivity(home)
        }
        finish()
    }
}
