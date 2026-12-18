package dev.flutterlauncher.contract

import android.content.Context
import android.content.pm.PackageManager
import android.os.Process

object RunnerPeer {
    const val HOME = "dev.flutterlauncher.home"
    const val RUNNER = "dev.flutterlauncher.runner"
    const val MANAGER_ENTRY = "$RUNNER.managerEntry"
    const val SERVICE = "$RUNNER.RunnerService"

    fun previewWindowUri(second: Boolean, session: String, aot: Boolean = false): android.net.Uri {
        val base = if (aot) "$HOME.aotwindow" else "$HOME.window"
        val authority = if (second) "${base}2" else base
        return android.net.Uri.Builder().scheme("content").authority(authority).appendPath(session).build()
    }

    fun uid(context: Context, expectedPackage: String): Int {
        val pm = context.packageManager
        val uid = pm.getApplicationInfo(expectedPackage, 0).uid
        if (uid == Process.myUid() ||
            pm.getPackagesForUid(uid)?.toSet() != setOf(expectedPackage) ||
            pm.checkSignatures(context.packageName, expectedPackage) != PackageManager.SIGNATURE_MATCH
        ) throw SecurityException("Unexpected package identity")
        return uid
    }
}
