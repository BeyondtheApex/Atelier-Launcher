import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/services.dart';

import '../launcher_sdk.dart' show LauncherHost;

class SensorSample {
  SensorSample._(Map<Object?, Object?> row)
    : cursor = row['cursor'] as int,
      timestampNs = row['timestampNs'] as int,
      accuracy = row['accuracy'] as int,
      values = List<double>.unmodifiable(
        (row['values'] as List).cast<double>(),
      );

  final int cursor, timestampNs, accuracy;
  final List<double> values;
}

class SensorPage {
  SensorPage._(Map<Object?, Object?> row)
    : state = row['state'] as String,
      cursor = row['cursor'] as int,
      dropped = row['dropped'] as int,
      samples = List.unmodifiable(
        (row['samples'] as List).cast<Map<Object?, Object?>>().map(
          SensorSample._,
        ),
      );

  final String state;
  final int cursor, dropped;
  final List<SensorSample> samples;
}

/// Explicit ownership for polling tools. Release the session when sampling ends.
class LauncherSensorSession {
  LauncherSensorSession._(Map<Object?, Object?> row)
    : handle = row['handle'] as String,
      type = row['type'] as String,
      adaptive = row['adaptive'] == true,
      mode = row['mode'] as String,
      initialState = row['state'] as String,
      _periodUs = row['periodUs'] as int;

  final String handle, type, mode, initialState;
  final bool adaptive;

  /// Negotiated period. On-change hardware reports changes rather than periodic samples.
  int _periodUs;
  int get periodUs => _periodUs;

  Future<Map> status() async =>
      (await LauncherHost.invoke<Map>('sensors.status', {'handle': handle}))!;

  Future<void> update({double? hz, bool? paused}) async {
    final row = (await LauncherHost.invoke<Map>('sensors.configure', {
      'handle': handle,
      if (hz != null) 'hz': hz,
      if (paused != null) 'paused': paused,
    }))!;
    _periodUs = row['periodUs'] as int;
  }

  Future<void> pause() => update(paused: true);
  Future<void> resume() => update(paused: false);

  /// Copies a bounded batch to the caller's storage, preserving nanosecond
  /// timestamps and the cursor used for the next page.
  Future<({int count, int cursor, int dropped, String state})> readInto(
    Int64List timestamps,
    Float64List values, {
    required int stride,
    int after = 0,
    Int32List? accuracy,
  }) async {
    final count = timestamps.length;
    if (stride <= 0 ||
        count < 1 ||
        count > 64 ||
        values.length < count * stride ||
        (accuracy != null && accuracy.length < count)) {
      throw ArgumentError('invalid sensor batch dimensions');
    }
    final page = await read(after: after, limit: count);
    for (var i = 0; i < page.samples.length; i++) {
      final sample = page.samples[i];
      if (sample.values.length > stride)
        throw ArgumentError('stride too small');
      timestamps[i] = sample.timestampNs;
      if (accuracy != null) accuracy[i] = sample.accuracy;
      values.fillRange(i * stride, (i + 1) * stride, 0);
      values.setAll(i * stride, sample.values);
    }
    return (
      count: page.samples.length,
      cursor: page.cursor,
      dropped: page.dropped,
      state: page.state,
    );
  }

  Future<SensorPage> read({int after = 0, int limit = 64}) async =>
      SensorPage._(
        (await LauncherHost.invoke<Map<Object?, Object?>>('sensors.events', {
          'handle': handle,
          'after': after,
          'limit': limit,
        }))!,
      );

  Future<void> close() =>
      LauncherHost.invoke<void>('sensors.unsubscribe', {'handle': handle});
}

class LauncherSensors {
  static Future<List<Map<Object?, Object?>>> list() =>
      LauncherHost.listSensors();

  /// Opt in to native idle suppression for gravity or accelerometer tilt.
  /// Adaptive streams omit stationary samples from both events and history.
  static Future<LauncherSensorSession> subscribe(
    String type, {
    required double hz,
    bool adaptive = false,
  }) async => LauncherSensorSession._(
    (await LauncherHost.invoke<Map<Object?, Object?>>('sensors.subscribe', {
      'type': type,
      'hz': hz,
      if (adaptive) 'adaptive': true,
    }))!,
  );

  /// Each listener owns a single-subscription stream. Pausing releases the
  /// handle. Resuming starts a fresh sampling session with a new cursor.
  static Stream<SensorSample> watch(
    String type, {
    required double hz,
    bool adaptive = false,
  }) {
    late StreamController<SensorSample> controller;
    LauncherSensorSession? session;
    StreamSubscription<dynamic>? events;
    var generation = 0;
    Future<void> transition = Future.value();

    Future<void> change(bool active) {
      final current = ++generation;
      transition = transition
          .then((_) async {
            await events?.cancel();
            events = null;
            await session?.close();
            session = null;
            if (!active || current != generation) return;
            final opened = await subscribe(type, hz: hz, adaptive: adaptive);
            session = opened;
            if (current != generation)
              return; // Queued cancellation releases the handle.
            events =
                EventChannel(
                  'dev.flutterlauncher/sensors/${opened.handle}',
                ).receiveBroadcastStream().listen(
                  (event) {
                    if (current != generation) return;
                    final row = event as Map<Object?, Object?>;
                    if (row.containsKey('values')) {
                      controller.add(SensorSample._(row));
                    } else if (row['state'] == 'unavailable') {
                      controller.addError(
                        PlatformException(
                          code: 'sensor_unavailable',
                          message: type,
                        ),
                      );
                    }
                  },
                  onError: (Object error, StackTrace stack) {
                    if (current == generation)
                      controller.addError(error, stack);
                  },
                  onDone: () {
                    if (current == generation) unawaited(controller.close());
                  },
                );
          })
          .catchError((Object error, StackTrace stack) {
            if (active && current == generation) {
              controller.addError(error, stack);
              unawaited(controller.close());
            }
          });
      return transition;
    }

    controller = StreamController<SensorSample>(
      onListen: () => change(true),
      onPause: () => change(false),
      onResume: () => change(true),
      onCancel: () => change(false),
    );
    return controller.stream;
  }
}
