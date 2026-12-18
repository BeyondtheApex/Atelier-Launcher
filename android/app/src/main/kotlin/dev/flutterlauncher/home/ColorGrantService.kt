package dev.flutterlauncher.home

import android.Manifest
import android.os.Binder
import android.os.UserHandle
import androidx.annotation.Keep
import dev.flutterlauncher.contract.RunnerPeer
import java.util.concurrent.TimeUnit

/** Short-lived Shizuku user service. No caller-supplied shell commands or target packages. */
@Keep
class ColorGrantService : IColorGrant.Stub() {
    override fun grant(userId: Int): Boolean {
        require(userId == UserHandle.getUserHandleForUid(Binder.getCallingUid()).hashCode())
        val process = ProcessBuilder("/system/bin/pm", "grant", "--user", userId.toString(),
            RunnerPeer.HOME, Manifest.permission.WRITE_SECURE_SETTINGS).redirectErrorStream(true).start()
        return try {
            process.waitFor(8, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            process.destroy()
        }
    }

    override fun destroy() = kotlin.system.exitProcess(0)
}
