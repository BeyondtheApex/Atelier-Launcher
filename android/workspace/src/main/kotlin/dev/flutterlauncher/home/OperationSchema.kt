package dev.flutterlauncher.home

/** Value schemas shared by Dart channels, preview operations and delegated Agent tools. */
object OperationSchema {
    @JvmStatic fun arguments(operation: Map<*, *>, value: Any?) =
        validate(operation["parameters"] as Map<*, *>, value ?: emptyMap<String, Any>(), "arguments", "invalid_argument")

    @JvmStatic fun result(operation: Map<*, *>, value: Any?): Any? {
        validate(operation["returns"] as Map<*, *>, value, "result", "contract_error")
        return value
    }

    private fun validate(schema: Map<*, *>, value: Any?, path: String, code: String) {
        if (value == null && schema["nullable"] == true) return
        val type = schema["type"]
        val valid = when (type) {
            "any" -> true
            "null" -> value == null
            "boolean" -> value is Boolean
            "integer" -> value is Int || value is Long
            "number" -> value is Number && value.toDouble().isFinite()
            "string" -> value is String
            "bytes" -> value is ByteArray
            "object" -> value is Map<*, *>
            "array" -> value is List<*>
            else -> false
        }
        val choices = schema["enum"] as? List<*>
        if (!valid || choices != null && value !in choices)
            throw HostError(code, "$path 不符合接口契约：$type")
        if (type == "object" && value is Map<*, *>) {
            val fields = schema["properties"] as? Map<*, *>
            val additional = schema["additionalProperties"]
            for (key in (schema["required"] as? List<*>).orEmpty()) {
                if (key !in value) throw HostError(code, "$path 缺少字段：$key")
            }
            for ((key, item) in value) {
                if (key !is String) throw HostError(code, "$path 的字段名称必须是字符串")
                val child = fields?.get(key) as? Map<*, *> ?: additional as? Map<*, *>
                if (child != null) validate(child, item, "$path.$key", code)
                else if (additional == false) throw HostError(code, "$path 未定义字段：$key")
            }
        }
        val element = schema["items"] as? Map<*, *>
        if (element != null && value is List<*>) {
            for ((index, item) in value.withIndex()) validate(element, item, "$path[$index]", code)
        }
    }
}
