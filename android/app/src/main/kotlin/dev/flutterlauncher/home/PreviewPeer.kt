package dev.flutterlauncher.home

import android.content.ContentProviderClient
import android.content.Context

/** A visible JIT window can switch back to the other live window. Release its process reference on stop. */
internal class PreviewPeer(private val context: Context, private val second: Boolean) {
    private var client: ContentProviderClient? = null

    fun started() {
        if (client != null) return
        val slot = if (second) "jit" else "jit2"
        if (PreviewTask.pid(context, slot) != 0) {
            val authority = context.packageName + if (second) ".preview" else ".preview2"
            client = context.contentResolver.acquireUnstableContentProviderClient(authority)
        }
    }

    fun stopped() {
        client?.close()
        client = null
    }
}
