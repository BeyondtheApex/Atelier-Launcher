package dev.flutterlauncher.home

import android.content.Context

/** Filters each field against the disclosure policy before it is sent to the model. */
internal class ModelToolOutput(private val context: Context, private val source: Boolean, private val logs: Boolean, private val images: Boolean) {
    fun select(rule: Any?, value: Any?): Any? {
        if (rule is String) {
            if (!allows(rule)) return null
            if (rule == "metadata" && !(if (value is List<*>) value.all(::scalar) else scalar(value))) {
                throw HostError("contract_error", context.getString(R.string.model_tool_metadata))
            }
            return value
        }
        if (rule !is Map<*, *>) throw HostError("contract_error", context.getString(R.string.model_tool_rule))
        if (value is List<*>) return value.map { select(rule, it) }
        if (value !is Map<*, *>) throw HostError("contract_error", context.getString(R.string.model_tool_type))
        return buildMap {
            for ((key, policy) in rule) {
                if (key in value && (policy !is String || allows(policy))) put(key as String, select(policy, value[key]))
            }
        }
    }

    private fun allows(category: String) = when (category) {
        "metadata" -> true
        "source" -> source
        "logs" -> logs
        "execution" -> source && logs
        "images" -> images
        else -> throw HostError("contract_error", context.getString(R.string.model_tool_category))
    }

    private fun scalar(value: Any?) = value == null || value is String || value is Number || value is Boolean
}
