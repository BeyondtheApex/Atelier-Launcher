import 'package:flutter/services.dart';

import '../launcher_sdk.dart' show LauncherHost;

class LauncherRuntime {
  static Future<Map> activate({
    required String requestId,
    required String build,
    String? profile,
  }) async => (await LauncherHost.invoke<Map>('runtime.activate', {
    'requestId': requestId,
    'build': build,
    if (profile != null) 'profile': profile,
  }))!;

  static Future<Map> rollback({required String requestId}) async =>
      (await LauncherHost.invoke<Map>('runtime.rollback', {
        'requestId': requestId,
      }))!;

  /// Deployment slots belonging to the calling project, including pending and confirmed builds.
  static Future<Map> current() async =>
      (await LauncherHost.invoke<Map>('runtime.current'))!;

  /// The first event is the engine's current visibility, resumed state and first-frame status.
  static final lifecycle =
      const EventChannel('dev.flutterlauncher/runtime.lifecycle')
          .receiveBroadcastStream()
          .map((event) => Map<String, Object?>.from(event as Map));
}
