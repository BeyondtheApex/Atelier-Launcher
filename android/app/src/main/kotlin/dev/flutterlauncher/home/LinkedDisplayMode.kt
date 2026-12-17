package dev.flutterlauncher.home

import android.view.Window
import com.ajinasokan.flutterdisplaymode.DisplayModePlugin
import io.flutter.embedding.engine.plugins.FlutterPlugin.FlutterPluginBinding
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

internal class LinkedDisplayMode(private val gateway: ShellGateway, private val methods: Map<String, String>) : DisplayModePlugin(), LinkedPlugins.Adapter {
    private var channel: MethodChannel? = null
    private var window: Window? = null
    private var previousMode = 0
    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        super.onAttachedToActivity(binding)
        window = binding.activity.window
        previousMode = requireNotNull(window).attributes.preferredDisplayModeId
    }
    override fun onDetachedFromActivity() {
        window?.let { current ->
            val attributes = current.attributes
            if (attributes.preferredDisplayModeId != previousMode) { attributes.preferredDisplayModeId = previousMode; current.attributes = attributes }
        }
        window = null
        super.onDetachedFromActivity()
    }
    override fun onAttachedToEngine(binding: FlutterPluginBinding) {
        channel = MethodChannel(binding.binaryMessenger, "flutter_display_mode")
        channel?.setMethodCallHandler { call, result -> methods[call.method]?.let { gateway.handle(MethodCall(it, call.arguments), result) } ?: result.notImplemented() }
    }
    override fun onDetachedFromEngine(binding: FlutterPluginBinding) { channel?.setMethodCallHandler(null); channel = null }
    override fun invoke(method: String, call: MethodCall, result: MethodChannel.Result) {
        if (method == "setPreferredMode") {
            val mode = call.argument<Number>("mode") ?: throw HostError("invalid_argument", "无效的显示模式 ID")
            if (mode.toLong() < 0 || mode.toLong() > Int.MAX_VALUE) throw HostError("invalid_argument", "无效的显示模式 ID")
            super.onMethodCall(MethodCall(method, mapOf("mode" to mode.toInt())), result)
        } else super.onMethodCall(MethodCall(method, null), result)
    }
}
