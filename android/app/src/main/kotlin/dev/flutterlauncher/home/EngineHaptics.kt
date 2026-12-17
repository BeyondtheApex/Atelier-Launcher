package dev.flutterlauncher.home

import android.annotation.SuppressLint
import android.app.Activity
import android.os.*
import android.provider.Settings
import android.util.Log
import io.flutter.plugin.common.MethodCall
import java.util.function.BooleanSupplier

internal class EngineHaptics(private val activity: Activity, private val resumed: BooleanSupplier) {
    private val owner = Binder()
    private var handle: String? = null

    private fun preference(): String {
        if (Build.VERSION.SDK_INT >= 33) return "systemManaged"
        return when (Settings.System.getInt(activity.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, -1)) {
            0 -> "disabled"
            1 -> "enabled"
            else -> "unknown"
        }
    }

    fun capabilities(): Map<String, Any> {
        val vibrator = activity.getSystemService(Vibrator::class.java)
        val available = vibrator?.hasVibrator() == true
        val supported = presets.mapValues { (_, id) ->
            when {
                !available || Build.VERSION.SDK_INT < 29 -> "unsupported"
                Build.VERSION.SDK_INT < 30 -> "unknown"
                else -> when (requireNotNull(vibrator).areEffectsSupported(id)[0]) {
                    Vibrator.VIBRATION_EFFECT_SUPPORT_YES -> "supported"
                    Vibrator.VIBRATION_EFFECT_SUPPORT_NO -> "unsupported"
                    else -> "unknown"
                }
            }
        }
        return mapOf("hasVibrator" to available, "amplitudeControl" to (available && vibrator?.hasAmplitudeControl() == true),
            "touchPreference" to preference(), "feedbackKinds" to StandardFeedback.available(), "predefined" to supported)
    }

    fun feedback(call: MethodCall, window: Activity = activity): Map<String, Any> {
        requireForeground(window)
        val requested = requireNotNull(call.argument<String>("kind"))
        val kind = StandardFeedback.resolve(requested, call.argument<String>("fallback") != "strict")
        val accepted = kind != StandardFeedback.noHaptics && window.window.decorView.performHapticFeedback(kind.id)
        return mapOf("kind" to kind.name, "accepted" to accepted, "degraded" to (kind.name != requested))
    }

    fun play(call: MethodCall, window: Activity = activity): Map<String, String> {
        val vibrator = requireVibrator(window)
        val wave = HapticWaveform.parse(requireNotNull(call.argument("segments")), call.argument("repeatFrom"),
            vibrator.hasAmplitudeControl(), call.argument<String>("fallback") == "defaultAmplitude")
        return submit(VibrationEffect.createWaveform(wave.timings, wave.amplitudes, wave.repeat),
            if (wave.degraded) "defaultAmplitude" else "waveform")
    }

    fun predefined(call: MethodCall, window: Activity = activity): Map<String, String> {
        val vibrator = requireVibrator(window)
        if (Build.VERSION.SDK_INT < 29) throw HostError("unsupported", "预定义震动需要 Android API 29")
        val id = presets[call.argument<String>("kind")] ?: throw HostError("invalid_argument", "未知触感")
        val supported = Build.VERSION.SDK_INT >= 30 && vibrator.areEffectsSupported(id)[0] == Vibrator.VIBRATION_EFFECT_SUPPORT_YES
        if (!supported && call.argument<Boolean>("requireNative") == true) throw HostError("unsupported", "目标振子未确认原生支持该效果")
        return submit(VibrationEffect.createPredefined(id), if (supported) "predefined" else "systemFallbackAllowed")
    }

    private fun requireForeground(window: Activity) {
        if ((window === activity && !resumed.asBoolean) || !window.hasWindowFocus() || window.isFinishing || window.isDestroyed)
            throw HostError("foreground_required", "请在当前桌面或预览窗口播放触感")
    }

    private fun requireVibrator(window: Activity): Vibrator {
        requireForeground(window)
        val vibrator = activity.getSystemService(Vibrator::class.java)
        if (vibrator == null || !vibrator.hasVibrator()) throw HostError("unavailable", "设备没有可用振子")
        if (preference() == "disabled") throw HostError("feedback_disabled", "系统已关闭点按振动")
        return vibrator
    }

    private fun submit(effect: VibrationEffect, mode: String): Map<String, String> {
        val args = Bundle().apply { putParcelable("effect", effect) }
        val id = requireNotNull(request("play", null, args).getString("handle"))
        handle = id
        return mapOf("handle" to id, "mode" to mode)
    }

    fun cancel(requested: String): Boolean {
        if (handle != requested) return false
        val released = request("release", requested, Bundle()).getBoolean("released")
        handle = null
        return released
    }

    fun release() {
        val id = handle ?: return
        try { cancel(id) } catch (failure: RuntimeException) { Log.w("EngineHaptics", "释放震动失败", failure) }
    }

    private fun request(method: String, id: String?, args: Bundle): Bundle {
        args.putBinder("owner", owner)
        return activity.contentResolver.call(HapticProvider.URI, method, id, args) ?: throw HostError("unavailable", "震动服务未响应")
    }

    companion object {
        @SuppressLint("InlinedApi")
        private val presets = mapOf("click" to VibrationEffect.EFFECT_CLICK, "doubleClick" to VibrationEffect.EFFECT_DOUBLE_CLICK,
            "heavyClick" to VibrationEffect.EFFECT_HEAVY_CLICK, "tick" to VibrationEffect.EFFECT_TICK)
    }
}
