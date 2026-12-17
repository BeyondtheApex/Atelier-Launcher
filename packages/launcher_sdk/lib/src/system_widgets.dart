import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

/// Provider identities include the Android user serial, independently of the selected launcher profile.
class SystemWidgetProvider {
  SystemWidgetProvider._(Map<Object?, Object?> row)
    : component = row['provider'] as String,
      user = row['user'] as int,
      minimumDisplayWidth =
          row['minimumDisplayWidth'] as int? ?? row['minWidth'] as int? ?? 1,
      label = row['label'] as String;

  final String component;
  final int user;

  /// Smallest supported width in logical pixels, including horizontal resize.
  final int minimumDisplayWidth;
  final String label;
}

/// A placement handle is local to the engine's current launcher profile.
class SystemWidgetPlacement extends SystemWidgetProvider {
  SystemWidgetPlacement._(Map<Object?, Object?> row)
    : handle = row['handle'] as String,
      ready = row['state'] == 'ready',
      height = row['height'] as int,
      configurable = row['configurable'] == true,
      resizable = row['resizeVertical'] == true,
      minHeight = row['minResizeHeight'] as int? ?? 1,
      maxHeight = row['maxResizeHeight'] as int? ?? 0,
      super._(row);

  final String handle;
  final bool ready;
  final int height;
  final bool configurable;
  final bool resizable;
  final int minHeight;
  final int maxHeight;
}

class LauncherWidgets {
  static const _host = MethodChannel('dev.flutterlauncher/host');

  static final Stream<void> changes = const EventChannel(
    'dev.flutterlauncher/widgets.watch',
  ).receiveBroadcastStream().map((_) {});

  static Future<List<SystemWidgetProvider>> providers() async => [
    for (final row in (await _host.invokeListMethod<Object?>(
      'widgets.providers',
    ))!)
      SystemWidgetProvider._(row as Map<Object?, Object?>),
  ];

  static Future<List<SystemWidgetPlacement>> list() async => [
    for (final row in (await _host.invokeListMethod<Object?>('widgets.list'))!)
      SystemWidgetPlacement._(row as Map<Object?, Object?>),
  ];

  static Future<SystemWidgetPlacement> _placement(
    String operation,
    Map<String, Object?> args,
  ) async => SystemWidgetPlacement._(
    (await _host.invokeMapMethod<Object?, Object?>(operation, args))!,
  );

  static Future<SystemWidgetPlacement> bind(
    SystemWidgetProvider provider, {
    String? handle,
  }) => _placement('widgets.bind', {
    'provider': provider.component,
    'user': provider.user,
    if (handle != null) 'handle': handle,
  });

  static Future<SystemWidgetPlacement> configure(String handle) =>
      _placement('widgets.configure', {'handle': handle});
  static Future<SystemWidgetPlacement> attachView(String handle) =>
      _placement('widgets.attachView', {'handle': handle});
  static Future<SystemWidgetPlacement> resize(String handle, int height) =>
      _placement('widgets.resize', {'handle': handle, 'height': height});
  static Future<void> move(String handle, int position) => _host.invokeMethod(
    'widgets.move',
    {'handle': handle, 'position': position},
  );

  static Future<void> release(String handle) =>
      _host.invokeMethod('widgets.release', {'handle': handle});
}

/// Renders interactive Android RemoteViews. Removing this view only detaches it;
/// the user-owned binding survives until [LauncherWidgets.release] is called.
class SystemWidgetView extends StatelessWidget {
  const SystemWidgetView({super.key, required this.placement});
  final SystemWidgetPlacement placement;

  @override
  Widget build(BuildContext context) => SizedBox(
    height: placement.height.toDouble(),
    child: LayoutBuilder(
      builder: (context, limits) {
        final minimum = placement.minimumDisplayWidth.toDouble();
        final width = limits.hasBoundedWidth && limits.maxWidth > minimum
            ? limits.maxWidth
            : minimum;
        return SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          child: SizedBox(
            width: width,
            child: AndroidView(
              viewType: 'dev.flutterlauncher/widget',
              creationParams: placement.handle,
              creationParamsCodec: const StandardMessageCodec(),
            ),
          ),
        );
      },
    ),
  );
}
