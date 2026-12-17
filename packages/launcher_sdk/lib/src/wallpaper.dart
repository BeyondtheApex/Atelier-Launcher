import 'dart:async';

import 'package:flutter/services.dart';

class LauncherWallpaperState {
  const LauncherWallpaperState._(
    this.mode,
    this.asset,
    this.available,
    this.centerX,
    this.centerY,
    this.zoom,
    this.shade,
  );
  final String mode;
  final String? asset;
  final bool available;
  final double centerX, centerY, zoom, shade;

  factory LauncherWallpaperState._from(Map<Object?, Object?> row) =>
      LauncherWallpaperState._(
        row['mode'] as String,
        row['asset'] as String?,
        row['available'] as bool,
        (row['centerX'] as num).toDouble(),
        (row['centerY'] as num).toDouble(),
        (row['zoom'] as num).toDouble(),
        (row['shade'] as num).toDouble(),
      );
}

/// All local operations target the engine's active profile or its private preview draft.
class LauncherWallpaper {
  static const _channel = MethodChannel('dev.flutterlauncher/host');
  static final _updates = const EventChannel(
    'dev.flutterlauncher/wallpaper.watch',
  ).receiveBroadcastStream();

  static Future<LauncherWallpaperState> _state(
    String name, [
    Map<String, Object?>? args,
  ]) async => LauncherWallpaperState._from(
    (await _channel.invokeMapMethod<Object?, Object?>(name, args))!,
  );

  static Future<LauncherWallpaperState> get() => _state('wallpaper.get');
  static Future<LauncherWallpaperState> setMode(String mode) =>
      _state('wallpaper.setMode', {'mode': mode});

  /// With no adjustments opens the document picker and crop controls. Cancelling
  /// either dialog raises a PlatformException with code 'cancelled'.
  static Future<LauncherWallpaperState> setLocal({
    double? centerX,
    double? centerY,
    double? zoom,
    double? shade,
  }) => _state('wallpaper.setLocal', {
    if (centerX != null) 'centerX': centerX,
    if (centerY != null) 'centerY': centerY,
    if (zoom != null) 'zoom': zoom,
    if (shade != null) 'shade': shade,
  });

  static Stream<LauncherWallpaperState> watch() {
    // Subscribe before the snapshot so a concurrent edit always produces a refresh.
    final changes = Stream<void>.multi((controller) {
      final subscription = _updates.listen(
        (_) => controller.add(null),
        onError: controller.addError,
        onDone: controller.close,
      );
      controller.onCancel = subscription.cancel;
      controller.add(null);
    });
    return changes
        .asyncMap((_) => _state('wallpaper.watch'))
        .distinct(
          (a, b) =>
              a.mode == b.mode &&
              a.asset == b.asset &&
              a.available == b.available &&
              a.centerX == b.centerX &&
              a.centerY == b.centerY &&
              a.zoom == b.zoom &&
              a.shade == b.shade,
        );
  }

  static Future<List<int>> colors() async {
    final row = await _channel.invokeMapMethod<Object?, Object?>(
      'wallpaper.colors',
    );
    return (row!['argb'] as List).cast<int>();
  }

  static Future<void> openSystemPicker() =>
      _channel.invokeMethod('wallpaper.openSystemPicker');

  /// Android confirms the target interactively. A negative lockId means the lock
  /// screen may share the home wallpaper. The host reports both effective locations.
  static Future<Map<Object?, Object?>> applyToSystem() async => (await _channel
      .invokeMapMethod<Object?, Object?>('wallpaper.applyToSystem'))!;
}
