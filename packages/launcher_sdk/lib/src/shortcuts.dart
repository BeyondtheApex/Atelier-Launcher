import 'package:flutter/services.dart';

/// A snapshot for one Android user and launcher activity. Labels can change.
class LauncherShortcut {
  const LauncherShortcut._(
    this.component,
    this.profile,
    this.id,
    this.label,
    this.rank,
    this.enabled,
    this.manifest,
    this.dynamicShortcut,
    this.pinned,
    this.disabledMessage,
  );

  final String component, id, label;
  final int profile, rank;
  final bool enabled, manifest, dynamicShortcut, pinned;
  final String? disabledMessage;

  Future<void> launch() => LauncherShortcuts.launch(component, profile, id);
}

class PinnedShortcut {
  const PinnedShortcut._(
    this.handle,
    this.label,
    this.enabled,
    this.component,
    this.profile,
    this.disabledMessage,
    this.changedAt,
  );
  final String handle, label;
  final bool enabled;
  final String? component, disabledMessage;
  final int? profile;
  final int? changedAt;
  Future<Uint8List?> icon() => LauncherShortcuts.placementIcon(handle);
  Future<void> launch() => LauncherShortcuts.openPlacement(handle);
  Future<void> remove() => LauncherShortcuts.removePlacement(handle);
}

class LauncherShortcuts {
  static const _host = MethodChannel('dev.flutterlauncher/host');

  /// Joins the Android confirmation dialog for the active publisher request.
  static Future<String> handlePin() async =>
      (await _host.invokeMethod<String>('shortcuts.handlePin'))!;

  static Future<List<PinnedShortcut>> placements() async {
    final rows = await _host.invokeListMethod<Map<Object?, Object?>>(
      'shortcuts.placements',
    );
    return [
      for (final row in rows!)
        PinnedShortcut._(
          row['handle'] as String,
          row['label'] as String,
          row['enabled'] == true,
          row['component'] as String?,
          row['profile'] as int?,
          row['disabledMessage'] as String?,
          row['changedAt'] as int?,
        ),
    ];
  }

  static Future<void> openPlacement(String handle) =>
      _host.invokeMethod('shortcuts.openPlacement', {'handle': handle});

  static Future<Uint8List?> placementIcon(String handle) => _host
      .invokeMethod<Uint8List>('shortcuts.placementIcon', {'handle': handle});

  static Future<void> removePlacement(String handle) =>
      _host.invokeMethod('shortcuts.removePlacement', {'handle': handle});

  /// Invalidation only. Query the relevant activity to read its current labels.
  static final Stream<void> changes = const EventChannel(
    'dev.flutterlauncher/shortcuts.watch',
  ).receiveBroadcastStream().map((_) {});

  static Future<List<LauncherShortcut>> list(
    String component,
    int profile,
  ) async {
    final rows = await _host.invokeListMethod<Map<Object?, Object?>>(
      'shortcuts.list',
      {'component': component, 'profile': profile},
    );
    return [
      for (final row in rows!)
        LauncherShortcut._(
          component,
          profile,
          row['id'] as String,
          row['label'] as String,
          row['rank'] as int,
          row['enabled'] == true,
          row['manifest'] == true,
          row['dynamic'] == true,
          row['pinned'] == true,
          row['disabledMessage'] as String?,
        ),
    ];
  }

  static Future<void> launch(String component, int profile, String id) =>
      _host.invokeMethod('shortcuts.launch', {
        'component': component,
        'profile': profile,
        'id': id,
      });
}
