package dev.flutterlauncher.home

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/** Automation is scoped to a selected project. A script keeps one immutable target. */
internal object AutomationTools {
    const val TARGETS = "ui.targets"
    const val CONTROL = "ui.control"
    const val SCRIPT = "ui.script"
    const val MEDIA = "ui.media"
    val names = listOf(TARGETS, CONTROL, SCRIPT, MEDIA)
    val builtinRuntime = names + RunnerDartClient.toolNames
    private val scriptTools = listOf(CONTROL, "dart.start", "dart.read", "dart.cancel")

    fun runtimeAllowed(project: String, grant: String, managed: Boolean, enabled: Boolean,
                       source: Boolean, logs: Boolean, tools: Collection<String>, name: String): Boolean {
        if (!managed || !enabled || !source || name !in tools) return false
        if (project == ProfileStore.BUILTIN) {
            if (grant !in listOf("read", "edit") || name !in builtinRuntime) return false
        } else if (grant != "edit" || name !in names) return false
        return name != SCRIPT || logs && tools.containsAll(scriptTools)
    }

    private val actions = listOf("inspect", "wait", "tap", "longPress", "setText", "setSelection", "scrollUp",
        "scrollDown", "scrollLeft", "scrollRight", "increase", "decrease", "showOnScreen", "dismiss", "focus",
        "expand", "collapse", "scrollTo", "back")
    private fun type(value: String) = mapOf("type" to value)
    private val fields = buildMap<String, Any> {
        put("action", mapOf("type" to "string", "enum" to actions))
        put("tree", mapOf("type" to "string", "enum" to listOf("semantics", "elements")))
        for (key in listOf("label", "contains", "identifier", "key", "type", "role", "value", "supports", "text")) put(key, type("string"))
        for (key in listOf("id", "within", "timeoutMs", "index", "start", "limit", "base", "extent")) put(key, type("integer"))
        for (key in listOf("enabled", "selected", "focused", "checked", "absent")) put(key, type("boolean"))
        put("offset", type("number"))
    }
    private fun schema(properties: Map<String, Any>, required: List<String>) =
        mapOf("type" to "object", "properties" to properties, "additionalProperties" to false, "required" to required)

    fun describe(name: String, allowFile: Boolean = false): Map<String, Any> {
        val properties = when (name) {
            TARGETS -> emptyMap()
            MEDIA -> mapOf("session" to type("string"), "op" to mapOf("type" to "string", "enum" to listOf("save","record","status","cancel")),
                "layer" to mapOf("type" to "string", "enum" to listOf("auto", "launcher", "wallpaper", "composite")),
                "name" to type("string"), "gallery" to type("boolean"), "job" to type("string"), "element" to type("object"), "scale" to type("number"),
                "frames" to type("integer"), "fps" to type("integer"), "bitrate" to type("integer"), "background" to type("integer"),
                "codec" to mapOf("type" to "string", "enum" to listOf("hevc","av1","h264")),
                "clock" to mapOf("type" to "string", "enum" to listOf("fixed","realtime")),
                "events" to mapOf("type" to "array","items" to type("object")))
            CONTROL -> fields + ("session" to type("string"))
            SCRIPT -> mapOf("session" to type("string"), "source" to type("string")) +
                if (allowFile) mapOf("scriptProject" to type("string"), "path" to type("string")) else emptyMap()
            else -> error("Unknown automation operation")
        }
        val required = when (name) {
            TARGETS -> emptyList()
            MEDIA -> listOf("session","op")
            CONTROL -> listOf("session", "action")
            else -> if (allowFile) listOf("session") else listOf("session", "source")
        }
        val description = when (name) {
            MEDIA -> "Save a transparent PNG or record MP4 from a ui.targets session. Full frame layer defaults to auto (visible launcher + paired wallpaper, or launcher alone). Override layer=launcher, wallpaper or composite. Optional element selector {key,type,id,index} isolates a widget. op=record requires frames, fps defaults to 30, codec defaults hevc. Optional events=[{frame:0,control:{action:tap,label:Save}}]. With events, clock=fixed steps Flutter and LayerClock by output frames. Otherwise clock=realtime. For a single-finger drag use {frame:5,drag:[[0,0.5,0.7],[12,0.5,0.5]]}, points are [relative frame,x fraction,y fraction] of the target view. Use fixed in preview. Poll op=status with job. Saves to project renders/. gallery=true adds a gallery copy."
            TARGETS -> "List connected Flutter instances for this project. Pick the exact session by mode and target. Rebuild old artifacts if missing."
            CONTROL -> "Inspect, wait for or act on Flutter nodes. Default semantics tree exposes label, identifier, value, role and actions. Filter by exact fields, contains, supports, within ancestor id. Page with start=next. Use index (zero based) only to disambiguate. setText uses text, setSelection uses base/extent. elements tree exposes type, key, showOnScreen and scrollTo offset. Wait up to timeoutMs (max 15000), absent=true for disappearance. Verify state after dispatch."
            else -> "Run isolated console Dart against exactly one ui.targets session. Supply Dart statements only, no main or imports. Synchronous helpers: app.inspect({label,contains,role,key,type,tree}), app.tap('Save'), app.enterText('Query','text'), app.wait('Done'), app.call({'action':'inspect', ...}), app.save(key:'card'), app.record(frames:60, fps:60, clock:'fixed', events:[app.drag(5, [[0,.5,.7],[12,.5,.5]])]) (drag points: relative frame, x and y view fractions), app.recording(job) (media requires ui.media), app.invoke(toolId,version,arguments). print results. Poll dart.read(run,cursor); dart.cancel stops. Never retry mutations blindly." +
                if (allowFile) " Instead of source, supply path to a .dart statements file and optional scriptProject (authorized project ID with files.read). Poll dart.read on the UI target project." else ""
        }
        return mapOf("description" to description, "parameters" to schema(properties, required), "modelOutput" to "source")
    }

    fun validateControl(args: Map<*, *>) {
        OperationSchema.arguments(mapOf("parameters" to schema(fields, listOf("action"))), args)
        if (args["action"] !in listOf("inspect", "back") && args.keys.none {
                it in listOf("id", "label", "identifier", "contains", "within", "role", "supports", "key", "type", "value", "checked", "focused", "enabled", "selected")
            }) throw HostError("invalid_argument", "Select a node before acting")
        if (args["action"] == "scrollTo" && args["offset"] !is Number) throw HostError("invalid_argument", "Missing scroll offset")
    }

    fun invoke(context: Context, project: String, name: String, args: JSONObject, caller: String,
               desktop: Boolean, allowed: (String) -> Boolean): Any {
        fun requireGrant(tool: String) {
            if (!allowed(tool)) throw HostError("undeclared", "Automation access revoked")
        }
        requireGrant(name)
        OperationSchema.arguments(describe(name), HostOperations.value(args))
        val targets = DartAgentTools.targets(project).filter { desktop || it.getString("mode") != "desktop" }
        if (name == TARGETS) return targets.map { mapOf("session" to it.getString("provider"),
            "mode" to it.getString("mode"), "target" to it.getString("target")) }
        val session = args.getString("session")
        if (targets.none { it.getString("provider") == session }) throw HostError("preview_unavailable", "Call ui.targets for a live instance")
        fun dispatch(input: JSONObject, fromTimeline: Boolean = false): JSONObject {
            requireGrant(name)
            requireGrant(CONTROL)
            if (input.has("tool")) {
                val id = input.getString("tool")
                requireGrant(id)
                if (DartAgentTools.descriptor(id)?.optString("session") != session ||
                    DartAgentTools.targets(project).none { it.getString("provider") == session })
                    throw HostError("tool_offline", "Tool is not bound to this instance")
                return DartAgentTools.invoke(context, project, id, input.getString("version"), input.getJSONObject("arguments"),
                    UUID.randomUUID().toString()) { !allowed(id) || !allowed(name) || !allowed(CONTROL) }
            }
            if (!fromTimeline || input.optString("action") != "_touch")
                validateControl(HostOperations.value(input) as Map<*, *>)
            val result = DartAgentTools.control(context, project, session, input) { !allowed(CONTROL) || !allowed(name) }
            requireGrant(CONTROL)
            return result
        }
        fun media(options: JSONObject): Map<String, Any> {
            requireGrant(MEDIA)
            if (options.has("events")) requireGrant(CONTROL)
            val reader = CaptureLayers.Reader()
            val layer = options.optString("layer", "auto")
            val recording = CaptureLayers.Recording(session, {
                requireGrant(name)
                requireGrant(MEDIA)
                CaptureLayers.resolve(context, project, session, layer, options.has("element"), desktop)
            }) { id, request -> DartAgentTools.frame(DartAgentTools.renderer(project, id), request) }
            return RenderMedia.invoke(context, project, caller, session, options.getString("op"), options, false, { input ->
                val result = dispatch(input, fromTimeline = true).getJSONObject("result")
                check(!result.has("error")) { result.optString("error") }
            }, live = { request ->
                requireGrant(name)
                requireGrant(MEDIA)
                val plan = recording.plan ?: recording.resolve()
                reader.frame(plan, request.getDouble("scale"), layer == "auto") { id ->
                    recording.open(id, request)
                } to reader.layer
            }, recording = recording) { error("Live capture uses the selected layers") }
        }
        if (name == MEDIA) return media(args)
        if (name == CONTROL) {
            args.remove("session")
            if (args.has("tool")) throw HostError("undeclared", "Use dart.invoke")
            return dispatch(args).getJSONObject("result")
        }
        requireGrant(CONTROL)
        for (tool in listOf("dart.start", "dart.read", "dart.cancel")) requireGrant(tool)
        val body = args.getString("source")
        val prelude = context.assets.open("automation_script.dart").bufferedReader().use { it.readText() }
        val source = prelude + "\nFuture<void> main() async {\n  const app = Automation();\n" + body + "\n}\n"
        return RunnerDartClient.automate(context, project, caller, source) { input ->
            if (!input.has("media")) dispatch(input) else {
                requireGrant(SCRIPT)
                requireGrant(CONTROL)
                val options = input.getJSONObject("media").put("session", session)
                OperationSchema.arguments(describe(MEDIA), HostOperations.value(options))
                JSONObject().put("result", JSONObject(media(options)))
            }
        }
    }
}
