package dev.flutterlauncher.home

import org.json.JSONArray
import org.json.JSONObject

fun jsonValue(value: Any?): Any? = when {
    value === JSONObject.NULL -> null
    value is JSONObject -> value.keys().asSequence().associateWith { jsonValue(value.get(it)) }
    value is JSONArray -> (0 until value.length()).map { jsonValue(value.get(it)) }
    else -> value
}

/** Arguments shared by workspace operations, private Android IPC and the Flutter gateway. */
class ProjectOperation(@JvmField val method: String, @JvmField val arguments: Map<*, *>) {
    @Suppress("UNCHECKED_CAST")
    fun <T> argument(name: String): T? = arguments[name] as T?
}
