package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONObject
import java.util.Collections

/** Versioned operation contracts shared by the Flutter channels and tool dispatch. */
internal class HostOperations private constructor(context: Context) {
    private val definitions: Map<String, Map<String, Any?>>
    @JvmField val agentTools: List<String>

    init {
        val json = context.assets.open("host-api.json").bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        definitions = json.keys().asSequence().associateWith { name ->
            val row = json.getJSONObject(name)
            val fields = row.keys().asSequence().associateWith { jsonValue(row.get(it)) }.toMutableMap()
            fields["name"] = name
            fields["version"] = VERSION
            Collections.unmodifiableMap(fields)
        }
        agentTools = Collections.unmodifiableList(definitions.keys.filter { definitions.getValue(it)["delegatable"] == true })
    }

    fun list(toolsOnly: Boolean) = definitions.values.filter {
        !toolsOnly || (it["result"] != "stream" && it["name"] != "tools.invoke")
    }
    fun describe(operation: String) = definitions[operation] ?: throw HostError("unsupported", "当前宿主没有此接口：$operation")
    fun delegated(capabilities: ShellCapabilities) = agentTools.filter(capabilities::allows).map(::describe)

    companion object {
        const val VERSION = 1
        private var instance: HostOperations? = null
        @JvmStatic @Synchronized fun get(context: Context) = instance ?: HostOperations(context).also { instance = it }
        @JvmStatic fun value(item: Any?) = jsonValue(item)
        @JvmStatic fun displayDescriptions(context: Context): Map<String, String> =
            context.resources.getStringArray(R.array.capability_descriptions).associate { row ->
                val tab = row.indexOf('\t')
                row.substring(0, tab) to row.substring(tab + 1)
            }
    }
}
