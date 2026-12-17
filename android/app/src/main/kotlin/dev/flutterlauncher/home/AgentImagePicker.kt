package dev.flutterlauncher.home

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContracts
import java.util.IdentityHashMap
import java.util.function.Consumer

internal object AgentImagePicker {
    private const val DOCUMENT = 0x5e17
    private val pending = IdentityHashMap<Activity, Consumer<Uri?>>()
    private val registered = IdentityHashMap<Activity, androidx.activity.result.ActivityResultLauncher<Intent>>()

    @JvmStatic fun open(host: Activity, result: Consumer<Uri?>) = document(host,
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), result)

    @JvmStatic fun document(host: Activity, intent: Intent, result: Consumer<Uri?>) {
        if (pending.containsKey(host)) return
        pending[host] = result
        try {
            if (host is ActivityResultRegistryOwner) {
                val launcher = host.activityResultRegistry.register("agent-document", ActivityResultContracts.StartActivityForResult()) {
                    deliver(host, it.resultCode, it.data)
                }
                registered[host] = launcher
                launcher.launch(intent)
            } else host.startActivityForResult(intent, DOCUMENT)
        } catch (e: android.content.ActivityNotFoundException) { deliver(host, Activity.RESULT_CANCELED, null) }
    }

    @JvmStatic fun result(host: Activity, request: Int, code: Int, data: Intent?): Boolean {
        if (request != DOCUMENT) return false
        deliver(host, code, data)
        return true
    }
    private fun deliver(host: Activity, code: Int, data: Intent?) {
        val callback = pending.remove(host)
        registered.remove(host)?.unregister()
        callback?.accept(if (code == Activity.RESULT_OK) data?.data else null)
    }
    fun release(host: Activity) {
        pending.remove(host)
        registered.remove(host)?.unregister()
    }
}
