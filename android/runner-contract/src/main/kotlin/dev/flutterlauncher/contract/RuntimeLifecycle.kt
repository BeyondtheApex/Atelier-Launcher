package dev.flutterlauncher.contract

import io.flutter.plugin.common.EventChannel
import java.util.UUID

class RuntimeLifecycle(private val session: String = UUID.randomUUID().toString()) : EventChannel.StreamHandler {
    val listening get() = sink != null
    private var visible = false
    private var resumed = false
    private var displayed = false
    private var sink: EventChannel.EventSink? = null
    fun session() = session
    fun update(visible: Boolean, resumed: Boolean, displayed: Boolean) {
        if (this.visible == visible && this.resumed == resumed && this.displayed == displayed) return
        this.visible = visible; this.resumed = resumed; this.displayed = displayed; emit()
    }
    private fun emit() { sink?.success(mapOf("session" to session, "visible" to visible, "resumed" to resumed, "firstFrame" to displayed)) }
    override fun onListen(args: Any?, events: EventChannel.EventSink) { sink = events; emit() }
    override fun onCancel(args: Any?) { sink = null }
    fun close() { sink?.endOfStream(); sink = null }
}
