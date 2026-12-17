import 'dart:async';
import 'dart:typed_data';
import 'dart:ui';

import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';

import '../launcher_sdk.dart' show LauncherHost;

/// Measurements for the caller's engine. All durations are in microseconds.
class LauncherMetrics {
  static const _timings = MethodChannel('dev.flutterlauncher/frame-timings');
  static bool _reporting = false;

  /// Call after initializing the shell's Flutter binding to include build and
  /// raster timings. Android window measurements are independent of this hook.
  static void startFrameTimings() {
    if (_reporting || !LauncherHost.available) return;
    SchedulerBinding.instance.addTimingsCallback(_report);
    _reporting = true;
  }

  static void stopFrameTimings() {
    if (!_reporting) return;
    SchedulerBinding.instance.removeTimingsCallback(_report);
    _reporting = false;
  }

  static void _report(List<FrameTiming> frames) {
    // Flutter delivers release timings in batches. Retain a bounded message even
    // when the isolate was suspended for a long time.
    final first = frames.length > 240 ? frames.length - 240 : 0;
    final values = Int64List((frames.length - first) * 4);
    var i = 0;
    for (var f = first; f < frames.length; f++) {
      final timing = frames[f];
      values[i++] = timing.buildDuration.inMicroseconds;
      values[i++] = timing.rasterDuration.inMicroseconds;
      values[i++] = timing.totalSpan.inMicroseconds;
      values[i++] = timing.timestampInMicroseconds(
        FramePhase.rasterFinishWallTime,
      );
    }
    unawaited(_send(values));
  }

  static Future<void> _send(Int64List batch) async {
    try {
      await _timings.invokeMethod<void>('sample', batch);
    } on MissingPluginException {
      // A shell copied to an older host can still run without this reporter.
      stopFrameTimings();
    }
  }

  static Future<Map> frames({String? session}) async =>
      (await LauncherHost.invoke<Map>('metrics.frames', {
        if (session != null) 'session': session,
      }))!;

  static Future<Map> startup({String? session}) async =>
      (await LauncherHost.invoke<Map>('metrics.startup', {
        if (session != null) 'session': session,
      }))!;

  static Future<Map> apiCalls({String? session}) async =>
      (await LauncherHost.invoke<Map>('metrics.apiCalls', {
        if (session != null) 'session': session,
      }))!;

  static Future<Map> subscriptions({String? session}) async =>
      (await LauncherHost.invoke<Map>('metrics.subscriptions', {
        if (session != null) 'session': session,
      }))!;
}
