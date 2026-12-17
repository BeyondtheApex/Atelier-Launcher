package dev.flutterlauncher.home

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import java.util.function.Consumer

/** Android grants belong to the host UID. Declarations belong to the calling project. */
internal class SystemAccess(private val activity: Activity, private val store: AccessStore) {
    private data class Request(
        val operation: String, val complete: Consumer<Map<String, Any?>>, val interrupt: Runnable
    )
    private var pending: Request? = null

    fun status(operation: String, capabilities: ShellCapabilities): MutableMap<String, Any?> {
        val entry = HostOperations.get(activity).describe(operation)
        val permission = entry["permission"] as? String
        val system = when {
            permission == null -> "not_required"
            granted(permission) -> "granted"
            store.wasBlocked(permission) && !activity.shouldShowRequestPermissionRationale(permission) -> "settings_required"
            else -> "requestable"
        }
        return linkedMapOf("operation" to operation,
            "declared" to (entry["declaration"] != true || capabilities.allows(operation)),
            "permission" to permission, "system" to system)
    }

    fun granted(permission: String) = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun requestablePermission(state: Map<String, Any?>): String? {
        if (state["declared"] != true)
            throw HostError("undeclared", activity.getString(R.string.studio_undeclared_operation, state["operation"]))
        return if (state["system"] == "requestable") state["permission"] as String else null
    }

    fun recordGrant(permission: String, granted: Boolean) {
        store.setBlocked(permission, !granted && !activity.shouldShowRequestPermissionRationale(permission))
    }

    fun request(operation: String, capabilities: ShellCapabilities, done: Consumer<Map<String, Any?>>, onClose: Runnable) {
        val state = status(operation, capabilities)
        val permission = requestablePermission(state) ?: return done.accept(state)
        if (pending != null) throw HostError("busy", "系统授权对话框已打开")
        pending = Request(operation, done, onClose)
        try {
            activity.requestPermissions(arrayOf(permission), REQUEST)
        } catch (error: RuntimeException) {
            pending = null
            throw error
        }
    }

    fun result(request: Int, names: Array<out String>, grants: IntArray, capabilities: ShellCapabilities): Boolean {
        if (request != REQUEST) return false
        val active = pending ?: return false
        pending = null
        val grant = grants.firstOrNull()
        if (grant != null && names.isNotEmpty()) recordGrant(names.first(), grant == PackageManager.PERMISSION_GRANTED)
        val state = status(active.operation, capabilities)
        state["outcome"] = when (grant) {
            null -> "cancelled"
            PackageManager.PERMISSION_GRANTED -> "granted"
            else -> "denied"
        }
        active.complete.accept(state)
        return true
    }

    fun close() {
        val active = pending
        pending = null
        active?.interrupt?.run()
    }

    fun settings(operation: String, capabilities: ShellCapabilities) {
        val state = status(operation, capabilities)
        if (state["declared"] != true) throw HostError("undeclared", "项目未声明 $operation")
        if (state["system"] != "settings_required") throw HostError("not_required", "这项操作当前无需前往系统设置")
        activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", activity.packageName, null)))
    }

    private companion object { const val REQUEST = 7441 }
}
