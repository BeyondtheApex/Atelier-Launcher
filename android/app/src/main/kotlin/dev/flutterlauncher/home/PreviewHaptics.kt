package dev.flutterlauncher.home

import android.app.Activity
import io.flutter.plugin.common.MethodCall
import java.util.UUID

internal class PreviewHaptics(owner: Activity, session: String) :
    PreviewFixture(session, "haptics", R.string.preview_haptic_source, mapOf(
        FixtureMode.SAMPLE to R.string.preview_haptic_sample, FixtureMode.DEVICE to R.string.preview_haptic_device
    )), AutoCloseable {
    private val engine = EngineHaptics(owner) { false }
    private var sample: String? = null

    @Synchronized fun device(call: MethodCall, window: Activity): Any = when (call.method) {
        "haptics.capabilities" -> engine.capabilities()
        "haptics.feedback" -> engine.feedback(call, window)
        "haptics.play" -> engine.play(call, window)
        "haptics.playPredefined" -> engine.predefined(call, window)
        "haptics.cancel" -> engine.cancel(requireNotNull(call.argument("handle")))
        else -> throw HostError("unsupported", call.method)
    }

    @Synchronized override fun fixture(call: MethodCall): Any = when (call.method) {
        "haptics.capabilities" -> mapOf("hasVibrator" to true, "amplitudeControl" to true,
            "touchPreference" to "enabled", "feedbackKinds" to StandardFeedback.available(),
            "predefined" to listOf("click", "doubleClick", "heavyClick", "tick").associateWith { "supported" })
        "haptics.feedback" -> {
            val requested = requireNotNull(call.argument<String>("kind"))
            val kind = StandardFeedback.resolve(requested, call.argument<String>("fallback") != "strict")
            mapOf("kind" to kind.name, "accepted" to (kind != StandardFeedback.noHaptics), "degraded" to (kind.name != requested))
        }
        "haptics.play", "haptics.playPredefined" -> {
            val mode = if (call.method == "haptics.play") {
                HapticWaveform.parse(requireNotNull(call.argument("segments")), call.argument("repeatFrom"), true, true)
                "waveform"
            } else {
                require(call.argument<String>("kind") in setOf("click", "doubleClick", "heavyClick", "tick"))
                "predefined"
            }
            val handle = UUID.randomUUID().toString()
            sample = handle
            mapOf("handle" to handle, "mode" to mode)
        }
        "haptics.cancel" -> (sample != null && sample == call.argument<String>("handle")).also { if (it) sample = null }
        else -> throw HostError("unsupported", call.method)
    }

    @Synchronized override fun invalidate() {
        sample = null
        engine.release()
    }

    @Synchronized fun pause() { engine.release() }

    override fun close() = invalidate()
}
