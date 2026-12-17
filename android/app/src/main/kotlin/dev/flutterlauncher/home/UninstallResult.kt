package dev.flutterlauncher.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

internal fun uninstallFailure(context: Context, result: Int, data: Intent?): HostError? {
    if (result == Activity.RESULT_OK) return null
    // PackageInstaller can report user cancellation as a failed result with DELETE_FAILED_ABORTED.
    // Android 17's system installer returns RESULT_FIRST_USER without a status when its Cancel button is pressed.
    val dismissed = android.os.Build.VERSION.SDK_INT >= 37 && result == Activity.RESULT_FIRST_USER &&
        (data?.extras?.isEmpty != false)
    if (dismissed || result == Activity.RESULT_CANCELED || data?.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_FAILURE_ABORTED ||
        data?.getIntExtra("android.intent.extra.INSTALL_RESULT", 0) == -5)
        return HostError("cancelled", context.getString(R.string.ui_uninstall_incomplete))
    return HostError("not_completed", context.getString(R.string.ui_uninstall_unfinished))
}
