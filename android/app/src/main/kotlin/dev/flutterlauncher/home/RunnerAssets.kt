package dev.flutterlauncher.home

import android.content.Context
import android.content.pm.PackageManager
import dev.flutterlauncher.contract.RunnerPeer
import java.io.IOException
import java.io.InputStream

/** Read only these build-time development archives from the installed, signed runner APK. */
internal enum class RunnerAssets(private val asset: String) {
    BUILTIN("default-project.zip"),
    STARTER("starter-project.zip"),
    CATALOG("offline-catalog.zip");

    @Throws(IOException::class)
    fun open(context: Context): InputStream = installed(context).assets.open(asset)

    companion object {
        fun verify(context: Context) { installed(context) }

        private fun installed(context: Context): Context {
            val runner = try {
                RunnerPeer.uid(context, RunnerPeer.RUNNER)
                context.createPackageContext(RunnerPeer.RUNNER, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                throw HostError("runner_absent", context.getString(R.string.runner_absent))
            } catch (_: SecurityException) {
                throw HostError("identity_mismatch", context.getString(R.string.runner_identity_mismatch))
            }
            val marker = "development-inputs.sha256"
            val expected = context.assets.open(marker).use { it.readBytes() }
            val matches = try {
                runner.assets.open(marker).use { input ->
                    val observed = ByteArray(expected.size)
                    java.io.DataInputStream(input).readFully(observed)
                    observed.contentEquals(expected) && input.read() == -1
                }
            } catch (_: IOException) { false }
            if (!matches) throw HostError("protocol_mismatch", context.getString(R.string.runner_protocol_mismatch))
            return runner
        }
    }
}
