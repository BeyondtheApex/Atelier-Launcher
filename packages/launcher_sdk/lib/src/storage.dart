import 'dart:async';

import 'package:flutter/services.dart';

import 'database.dart';

/// Null values are stored explicitly. Absence is indicated by a missing map key.
class StorageSnapshot {
  const StorageSnapshot(this.revision, this.values);

  final int revision;
  final Map<String, Object?> values;

  static StorageSnapshot _from(Map<Object?, Object?> raw) => StorageSnapshot(
    raw['revision'] as int,
    Map<String, Object?>.unmodifiable(
      (raw['values'] as Map<Object?, Object?>).cast<String, Object?>(),
    ),
  );
}

/// The Android host binds the profile to the current engine. Pass a stable
/// placement ID to give each instance of the same component its own values.
class LauncherStorage {
  const LauncherStorage.profile() : instance = null;

  /// Bound user Profile, shared across projects. Write only changed keys.
  /// pins and dock are ordered app or folder IDs. hidden and outsideIndex
  /// are exclusions. folders contain id, name, group and ordered members.
  /// Preserve entries the current theme cannot render.
  const LauncherStorage.library() : instance = 'launcher.library/v1';
  const LauncherStorage.component(String id) : instance = id;

  final String? instance;
  Future<LauncherDatabase> openDatabase(String name) =>
      LauncherDatabase.open(name, instance: instance);

  Future<Map> usage() async =>
      (await _channel.invokeMapMethod('storage.usage', _scope))!;

  Future<int> clearCache() async =>
      (await _channel.invokeMapMethod('storage.clearCache'))!['freedBytes']
          as int;
  static const _channel = MethodChannel('dev.flutterlauncher/host');

  // Each native channel accepts one listener. Share it across component scopes
  // and obtain a new channel stream after the host invalidates a preview source.
  static final _updates = <String, Stream<dynamic>>{};
  static Stream<dynamic> _notifications(String name) =>
      _updates.putIfAbsent(name, () {
        late final Stream<dynamic> stream;
        stream = EventChannel('dev.flutterlauncher/$name')
            .receiveBroadcastStream()
            .transform(
              StreamTransformer<dynamic, dynamic>.fromHandlers(
                handleDone: (sink) {
                  if (identical(_updates[name], stream)) _updates.remove(name);
                  sink.close();
                },
              ),
            );
        return stream;
      });

  Map<String, Object?> get _scope => {
    if (instance != null) 'instance': instance,
  };

  Future<StorageSnapshot> read({List<String>? keys}) async {
    final result = await _channel.invokeMapMethod<Object?, Object?>(
      'storage.read',
      {..._scope, if (keys != null) 'keys': keys},
    );
    return StorageSnapshot._from(result!);
  }

  Future<int> writeBatch(
    Map<String, Object?> values, {
    List<String>? deleteKeys,
    int? expectedRevision,
  }) async => (await _channel.invokeMethod<int>('storage.writeBatch', {
    ..._scope,
    'values': values,
    if (deleteKeys != null) 'deleteKeys': deleteKeys,
    if (expectedRevision != null) 'expectedRevision': expectedRevision,
  }))!;

  Future<int> delete(List<String> keys, {int? expectedRevision}) async =>
      (await _channel.invokeMethod<int>('storage.delete', {
        ..._scope,
        'keys': keys,
        if (expectedRevision != null) 'expectedRevision': expectedRevision,
      }))!;

  Stream<StorageSnapshot> watch({List<String>? keys}) =>
      _watch('storage.watch', keys);

  Stream<StorageSnapshot> watchConfiguration({List<String>? keys}) =>
      _watch('config.watch', keys);

  Stream<StorageSnapshot> _watch(String operation, List<String>? keys) {
    late StreamController<StorageSnapshot> controller;
    StreamSubscription<dynamic>? subscription;
    int? revision;
    bool resetRevision = false;
    bool fetching = false;
    bool dirty = false;
    bool cancelled = false;
    Future<void> refresh() async {
      dirty = true;
      if (fetching || cancelled || controller.isPaused) return;
      fetching = true;
      try {
        while (dirty && !cancelled && !controller.isPaused) {
          dirty = false;
          if (resetRevision) {
            revision = null;
            resetRevision = false;
          }
          final row = await _channel.invokeMapMethod<Object?, Object?>(
            operation,
            {
              ..._scope,
              if (keys != null) 'keys': keys,
              if (revision != null) 'afterRevision': revision,
            },
          );
          if (!cancelled && row!.containsKey('values')) {
            final snapshot = StorageSnapshot._from(row);
            revision = snapshot.revision;
            controller.add(snapshot);
          }
        }
      } catch (error, stack) {
        if (!cancelled) controller.addError(error, stack);
      } finally {
        fetching = false;
      }
    }

    controller = StreamController<StorageSnapshot>(
      onListen: () {
        subscription = _notifications(operation).listen(
          (changed) {
            // A newly bound profile may have the same revision as the old one.
            if (changed == null) resetRevision = true;
            if (changed == null || changed == (instance ?? ''))
              unawaited(refresh());
          },
          onDone: () {
            cancelled = true;
            unawaited(controller.close());
          },
          onError: (Object error, StackTrace stack) {
            if (!cancelled) controller.addError(error, stack);
          },
        );
        // A later subscriber can join an already active native event channel.
        unawaited(refresh());
      },
      onResume: () {
        if (dirty) unawaited(refresh());
      },
      onCancel: () async {
        cancelled = true;
        await subscription?.cancel();
      },
    );
    return controller.stream;
  }
}
