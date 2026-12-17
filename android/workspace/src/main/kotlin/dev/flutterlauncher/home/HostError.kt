package dev.flutterlauncher.home

import android.content.ActivityNotFoundException
import android.database.sqlite.SQLiteFullException
import android.system.ErrnoException
import android.system.OsConstants

class HostError @JvmOverloads constructor(
    @JvmField val code: String, message: String?, @JvmField val details: Any? = null
) : RuntimeException(message) {
    companion object {
        @JvmStatic fun from(error: Exception): HostError = when {
            error is HostError -> error
            error is SecurityException -> HostError("permission_missing", "系统拒绝访问")
            error is ActivityNotFoundException -> HostError("unavailable", "设备没有可用的系统界面")
            storageFull(error) -> HostError("storage_full", "存储空间不足")
            else -> HostError("host_failure", "宿主操作失败")
        }

        @JvmStatic fun storageFull(failure: Throwable?): Boolean =
            generateSequence(failure) { it.cause }.any { cause ->
                cause is HostError && cause.code == "storage_full" ||
                    cause is SQLiteFullException ||
                    cause is ErrnoException && cause.errno == OsConstants.ENOSPC ||
                    cause.message?.contains("No space left on device") == true
            }
    }
}
