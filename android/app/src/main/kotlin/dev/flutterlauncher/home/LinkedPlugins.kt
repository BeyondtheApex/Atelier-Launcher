package dev.flutterlauncher.home

import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/** A gated instance of each bundled plugin for the formal engine. */
internal class LinkedPlugins(engine: FlutterEngine, gateway: ShellGateway) {
    interface Adapter : FlutterPlugin {
        fun invoke(upstreamMethod: String, call: MethodCall, result: MethodChannel.Result)
    }

    fun interface Factory {
        fun create(gateway: ShellGateway, methods: Map<String, String>): Adapter
    }

    data class Spec(val name: String, val version: String, val digest: String, val entry: String,
                    val implementation: String, val permissions: List<String>, val methods: Map<String, String>,
                    val factory: Factory)

    private data class Route(val adapter: Adapter, val method: String)
    private val routes = mutableMapOf<String, Route>()
    private val adapters = GeneratedLinkedPlugins.ALL.map { spec ->
        val adapter = spec.factory.create(gateway, spec.methods)
        engine.plugins.add(adapter)
        spec.methods.forEach { (method, operation) -> routes[operation] = Route(adapter, method) }
        adapter
    }

    fun handle(call: MethodCall, result: MethodChannel.Result) {
        val route = routes[call.method]
        if (route == null) result.notImplemented() else route.adapter.invoke(route.method, call, result)
    }

    fun close(engine: FlutterEngine) {
        adapters.forEach { engine.plugins.remove(it.javaClass) }
        routes.clear()
    }

    companion object {
        fun find(name: String): Spec? = GeneratedLinkedPlugins.ALL.firstOrNull { it.name == name }
    }
}
