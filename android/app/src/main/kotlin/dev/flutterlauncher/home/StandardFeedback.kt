package dev.flutterlauncher.home

import android.os.Build
import android.view.HapticFeedbackConstants

@Suppress("InlinedApi")
internal enum class StandardFeedback(@JvmField val id: Int, val since: Int, val fallback: StandardFeedback? = null) {
    longPress(HapticFeedbackConstants.LONG_PRESS, 3), virtualKey(HapticFeedbackConstants.VIRTUAL_KEY, 5), keyboardTap(HapticFeedbackConstants.KEYBOARD_TAP, 8),
    clockTick(HapticFeedbackConstants.CLOCK_TICK, 21), contextClick(HapticFeedbackConstants.CONTEXT_CLICK, 23), keyboardPress(HapticFeedbackConstants.KEYBOARD_PRESS, 27, keyboardTap),
    keyboardRelease(HapticFeedbackConstants.KEYBOARD_RELEASE, 27), virtualKeyRelease(HapticFeedbackConstants.VIRTUAL_KEY_RELEASE, 27), textHandleMove(HapticFeedbackConstants.TEXT_HANDLE_MOVE, 27),
    gestureStart(HapticFeedbackConstants.GESTURE_START, 30), gestureEnd(HapticFeedbackConstants.GESTURE_END, 30), confirm(HapticFeedbackConstants.CONFIRM, 30), reject(HapticFeedbackConstants.REJECT, 30),
    toggleOn(HapticFeedbackConstants.TOGGLE_ON, 34), toggleOff(HapticFeedbackConstants.TOGGLE_OFF, 34), gestureThresholdActivate(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE, 34),
    gestureThresholdDeactivate(HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE, 34), dragStart(HapticFeedbackConstants.DRAG_START, 34), segmentTick(HapticFeedbackConstants.SEGMENT_TICK, 34, clockTick),
    segmentFrequentTick(HapticFeedbackConstants.SEGMENT_FREQUENT_TICK, 34), noHaptics(HapticFeedbackConstants.NO_HAPTICS, 34);
    companion object {
        @JvmStatic fun available(): List<String> = entries.filter { it.since <= Build.VERSION.SDK_INT || it == noHaptics }.map { it.name }
        @JvmStatic fun resolve(name: String, compatible: Boolean): StandardFeedback {
            val kind = try { valueOf(name) } catch (_: IllegalArgumentException) { throw HostError("invalid_argument", "未知的系统触感类型") }
            if (kind.since <= Build.VERSION.SDK_INT || kind == noHaptics) return kind
            if (compatible && kind.fallback != null) return kind.fallback
            throw HostError("unsupported", "$name 需要 Android API ${kind.since}")
        }
    }
}
