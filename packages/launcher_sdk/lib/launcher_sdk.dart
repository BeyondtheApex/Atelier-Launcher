import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

export 'src/storage.dart';
export 'src/database.dart';
export 'src/assets.dart';
export 'src/shortcuts.dart';
export 'src/icons.dart';
export 'src/fonts.dart';
export 'src/sensors.dart';
export 'src/backups.dart';
export 'src/builds.dart';
export 'src/packages.dart';
export 'src/native_catalog.dart';
export 'src/wallpaper.dart';
export 'src/layers.dart';
export 'src/layer_buffer.dart';
export 'src/workspace.dart';
export 'src/preview.dart';
export 'src/runtime.dart';
export 'src/metrics.dart';
export 'src/haptics.dart';
export 'src/profiles.dart';
export 'src/projects.dart';
export 'src/models.dart';
export 'src/agent.dart';
export 'src/dart_run.dart';
export 'src/launcher_automation.dart' show LauncherRenderClock;
export 'src/system_widgets.dart';

/// The built-in shell's adapter for Android host operations.
class LauncherHost {
  static final batteryChanges = const EventChannel('dev.flutterlauncher/battery.watch')
      .receiveBroadcastStream().cast<Map>();
  static final mediaChanges = const EventChannel('dev.flutterlauncher/media.watch')
      .receiveBroadcastStream().cast<Map>();
  static Future<void> openMediaSettings() => invoke<void>('media.openSettings');
  static Future<void> openLiveWallpaper() => invoke<void>('wallpaper.openLive');
  /// Fetch a small JPEG for the coverVersion supplied by mediaChanges.
  static Future<Uint8List?> mediaArtwork(int coverVersion) =>
      invoke<Uint8List>('media.artwork', {'coverVersion': coverVersion});

  /// Supports toggle, next, previous and seek (position in milliseconds).
  static Future<void> controlMedia(String action, {int? position, int? trackVersion}) =>
      invoke<void>('media.control', {
        'action': action,
        if (position != null) 'position': position,
        if (trackVersion != null) 'trackVersion': trackVersion,
      });

  static Future<Map> homeStatus() async => (await invoke<Map>('home.status'))!;

  static Future<Map> requestHomeRole() async =>
      (await invoke<Map>('home.requestRole'))!;

  static const _channel = MethodChannel('dev.flutterlauncher/host');
  static const _changes = EventChannel('dev.flutterlauncher/apps.watch');

  static bool get available =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  static final Stream<void> appChanges = _changes.receiveBroadcastStream().map(
    (_) {},
  );

  static Future<List<Map<Object?, Object?>>> listApps() async {
    final rows = await _channel.invokeListMethod<Object?>('apps.list');
    return rows!.cast<Map<Object?, Object?>>();
  }

  static Future<void> launch(String component, int profile) =>
      _channel.invokeMethod('apps.launch', {
        'component': component,
        'profile': profile,
      });

  static Future<Uint8List?> icon(String component, int profile) => _channel
      .invokeMethod('apps.icon', {'component': component, 'profile': profile});

  static Future<List<Map<Object?, Object?>>> iconPacks() =>
      _rows('icons.listPacks', {});

  static Future<Uint8List?> resolveIcon(
    String component,
    int profile,
    Map<String, Object?> icon,
  ) => invoke<Uint8List>('icons.resolve', {
    'component': component,
    'profile': profile,
    'icon': icon,
  });

  static Future<List<Map<Object?, Object?>>> appProfiles() =>
      _rows('apps.profiles', {});

  static Future<void> openAppDetails(String component, int profile) =>
      _channel.invokeMethod('apps.details', {
        'component': component,
        'profile': profile,
      });

  /// Completes when Android confirms the package removal for this profile.
  /// A system prompt that does not complete returns `cancelled` or, when the
  /// installer gives no cancellation reason, `not_completed`.
  static Future<void> requestUninstall(String component, int profile) =>
      _channel.invokeMethod('apps.requestUninstall', {
        'component': component,
        'profile': profile,
      });

  /// Changes only the calling engine's desktop configuration. Empty values reset the override.
  static Future<void> setAppNames(
    String component,
    int profile, {
    required String displayName,
    required List<String> aliases,
    Map<String, Object?>? icon,
  }) => _channel.invokeMethod('apps.setNames', {
    'component': component,
    'profile': profile,
    'displayName': displayName,
    'aliases': aliases,
    if (icon != null) 'icon': icon,
  });

  static void listenToDesktop({
    required VoidCallback onHome,
    required AsyncCallback onConfiguration,
  }) {
    _channel.setMethodCallHandler((call) async {
      switch (call.method) {
        case 'home.pressed':
          onHome();
        case 'config.changed':
          await onConfiguration();
        default:
          throw MissingPluginException(call.method);
      }
    });
  }

  static void stopListening() => _channel.setMethodCallHandler(null);

  static final Stream<({int timestampNs, double x, double y, double z})>
  acceleration = const EventChannel('dev.flutterlauncher/sensors.accelerometer')
      .receiveBroadcastStream()
      .map((raw) {
        final values = raw as List<Object?>;
        return (
          timestampNs: values[0] as int,
          x: values[1] as double,
          y: values[2] as double,
          z: values[3] as double,
        );
      });

  static Future<List<Map<Object?, Object?>>> listSensors() async {
    final rows = await _channel.invokeListMethod<Object?>('sensors.list');
    return rows!.cast<Map<Object?, Object?>>();
  }

  /// Invokes the registered host operation using this engine's project identity.
  static Future<T?> invoke<T>(String operation, [Map<String, Object?>? args]) =>
      _channel.invokeMethod<T>('tools.invoke', {
        'operation': operation,
        if (args != null) 'arguments': args,
      });

  /// Retry an external system action with the same ID, scoped to this project
  /// and desktop configuration. The operation contract declares systemEffect.
  /// A lost system reply yields effect_unconfirmed. A completed non-null reply
  /// is acknowledged by already_completed without persisting personal data.
  static Future<T?> invokeOnce<T>(
    String operation,
    String requestId, [
    Map<String, Object?>? args,
  ]) => _channel.invokeMethod<T>('tools.invoke', {
    'operation': operation,
    'requestId': requestId,
    if (args != null) 'arguments': args,
  });

  /// With [delegatableOnly], returns the tools this project can select when starting an agent.
  static Future<List<Map<Object?, Object?>>> tools({
    bool delegatableOnly = false,
  }) => _rows('tools.list', {if (delegatableOnly) 'delegatableOnly': true});

  static Future<Map<Object?, Object?>> describe(String operation) async =>
      (await _channel.invokeMapMethod<Object?, Object?>('host.describe', {
        'operation': operation,
      }))!;

  static Future<Map<Object?, Object?>> accessStatus(String operation) async =>
      (await _channel.invokeMapMethod<Object?, Object?>('access.status', {
        'operation': operation,
      }))!;

  static Future<Map<Object?, Object?>> requestAccess(String operation) async =>
      (await _channel.invokeMapMethod<Object?, Object?>('access.request', {
        'operation': operation,
      }))!;

  static Future<List<Map<Object?, Object?>>> _rows(
    String operation, [
    Map<String, Object?>? args,
  ]) async => (await _channel.invokeListMethod<Object?>(
    operation,
    args,
  ))!.cast<Map<Object?, Object?>>();

  static Future<List<Map<Object?, Object?>>> calendars() =>
      _rows('calendar.listCalendars');

  static final Stream<void> calendarChanges = const EventChannel(
    'dev.flutterlauncher/calendar.watch',
  ).receiveBroadcastStream().map((_) {});

  static Future<List<Map<Object?, Object?>>> events({
    required List<int> calendarIds,
    required DateTime start,
    required DateTime end,
    DateTime? allDayStart,
    DateTime? allDayEnd,
    List<String> fields = const ['title'],
    int limit = 50,
  }) => _rows('calendar.readEvents', {
    'calendarIds': calendarIds,
    'startMs': start.millisecondsSinceEpoch,
    'endMs': end.millisecondsSinceEpoch,
    if (allDayStart != null)
      'allDayStartMs': allDayStart.millisecondsSinceEpoch,
    if (allDayEnd != null) 'allDayEndMs': allDayEnd.millisecondsSinceEpoch,
    'fields': fields,
    'limit': limit,
  });

  static Future<List<Map<Object?, Object?>>> searchContacts(
    String query, {
    List<String> fields = const ['name'],
    int limit = 50,
  }) => _rows('contacts.search', {
    'query': query,
    'fields': fields,
    'limit': limit,
  });

  static Future<String> pickContact() async =>
      (await _channel.invokeMethod<String>('contacts.pick'))!;

  static Future<void> openSelectedContact(String reference) =>
      _channel.invokeMethod('contacts.openSelected', {'reference': reference});

  static Future<Map<Object?, Object?>> describeSelectedContact(
    String reference,
  ) async => (await _channel.invokeMapMethod<Object?, Object?>(
    'contacts.describeSelected',
    {'reference': reference},
  ))!;

  static Future<void> openManager() => _channel.invokeMethod('manager.open');
}
