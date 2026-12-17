import '../launcher_sdk.dart' show LauncherHost;

/// Android View feedback kinds. Query capabilities for the current API level.
enum LauncherFeedbackKind {
  longPress,
  virtualKey,
  keyboardTap,
  clockTick,
  contextClick,
  keyboardPress,
  keyboardRelease,
  virtualKeyRelease,
  textHandleMove,
  gestureStart,
  gestureEnd,
  confirm,
  reject,
  toggleOn,
  toggleOff,
  gestureThresholdActivate,
  gestureThresholdDeactivate,
  dragStart,
  segmentTick,
  segmentFrequentTick,
  noHaptics,
}

enum LauncherPredefinedVibration { click, doubleClick, heavyClick, tick }

/// Milliseconds and amplitude (0 = pause, -1 = system default, 1..255 = explicit).
typedef HapticSegment = ({int durationMs, int amplitude});

class LauncherHaptics {
  static Future<Map> capabilities() async =>
      (await LauncherHost.invoke<Map>('haptics.capabilities'))!;

  /// Returns the selected kind, whether Android accepted it, and whether a fallback was used.
  static Future<Map> feedback(
    LauncherFeedbackKind kind, {
    bool strict = false,
  }) async => (await LauncherHost.invoke<Map>('haptics.feedback', {
    'kind': kind.name,
    'fallback': strict ? 'strict' : 'compatible',
  }))!;

  /// Returns a handle and playback mode. A repeated requestId never starts a second effect.
  static Future<Map> play(
    List<HapticSegment> segments, {
    int repeatFrom = -1,
    bool allowDefaultAmplitude = false,
    String? requestId,
  }) => _play('haptics.play', {
    'segments': [
      for (final s in segments)
        {'durationMs': s.durationMs, 'amplitude': s.amplitude},
    ],
    'repeatFrom': repeatFrom,
    'fallback': allowDefaultAmplitude ? 'defaultAmplitude' : 'strict',
  }, requestId);

  static Future<Map> playPredefined(
    LauncherPredefinedVibration kind, {
    bool requireNative = false,
    String? requestId,
  }) => _play('haptics.playPredefined', {
    'kind': kind.name,
    'requireNative': requireNative,
  }, requestId);

  static Future<Map> _play(
    String operation,
    Map<String, Object?> args,
    String? requestId,
  ) async => (requestId == null
      ? await LauncherHost.invoke<Map>(operation, args)
      : await LauncherHost.invokeOnce<Map>(operation, requestId, args))!;

  static Future<bool> cancel(String handle) async =>
      (await LauncherHost.invoke<bool>('haptics.cancel', {'handle': handle}))!;
}
