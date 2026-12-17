package dev.flutterlauncher.home

import android.util.Log
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import java.util.function.Predicate

/** The engine platform thread owns all listeners. */
internal class EngineStreams(private val messenger: BinaryMessenger, private val declared: Predicate<String>) {
    private val bindings = linkedMapOf<String, Binding>()

    fun register(operation: String, delegate: EventChannel.StreamHandler) {
        check(operation !in bindings) { "重复注册事件 $operation" }
        val binding = Binding(operation, delegate)
        bindings[operation] = binding
        binding.channel.setStreamHandler(binding)
    }

    private inner class Binding(val operation: String, val delegate: EventChannel.StreamHandler) : EventChannel.StreamHandler {
        val channel = EventChannel(messenger, "dev.flutterlauncher/$operation")
        var activeSink: EventChannel.EventSink? = null
        private var attached = false

        override fun onListen(args: Any?, events: EventChannel.EventSink) {
            if (!declared.test(operation)) {
                events.error("undeclared", "项目未声明 $operation", null)
                events.endOfStream()
                return
            }
            attached = true
            val sink = object : EventChannel.EventSink {
                override fun success(value: Any?) = events.success(value)
                override fun error(code: String, message: String?, details: Any?) = events.error(code, message, details)
                override fun endOfStream() {
                    if (activeSink === this) activeSink = null
                    events.endOfStream()
                }
            }
            activeSink = sink
            try { delegate.onListen(args, sink) }
            catch (failure: RuntimeException) { onCancel(null); throw failure }
        }

        override fun onCancel(args: Any?) {
            if (!attached) return
            attached = false
            activeSink = null
            delegate.onCancel(args)
        }
    }

    fun activeOperations() = bindings.values.filter { it.activeSink != null }.map { it.operation }

    fun cancelListeners() {
        for (binding in bindings.values) {
            try { binding.onCancel(null) }
            catch (failure: RuntimeException) { Log.w("LauncherStreams", "无法释放事件 " + binding.operation, failure) }
        }
    }

    fun close() {
        cancelListeners()
        bindings.values.forEach { it.channel.setStreamHandler(null) }
        bindings.clear()
    }
}
