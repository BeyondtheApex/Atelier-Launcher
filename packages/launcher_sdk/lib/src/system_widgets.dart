import 'dart:ui' show FlutterView;

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

/// Provider identities include the Android user serial, independently of the selected launcher profile.
class SystemWidgetProvider {
  SystemWidgetProvider._(Map<Object?, Object?> row)
    : component = row['provider'] as String,
      user = row['user'] as int,
      defaultWidth = row['minWidth'] as int? ?? 1,
      defaultHeight = row['minHeight'] as int? ?? 1,
      targetColumns = row['targetCellWidth'] as int? ?? 0,
      targetRows = row['targetCellHeight'] as int? ?? 0,
      verticallyResizable = row["resizeVertical"] as bool? ?? false,
      horizontallyResizable = row['resizeHorizontal'] as bool? ?? true,
      maxWidth = row['maxResizeWidth'] as int? ?? 0,
      minimumDisplayWidth =
          row['minimumDisplayWidth'] as int? ?? row['minWidth'] as int? ?? 1,
      label = row['label'] as String;

  final String component;
  final int user;
  final int defaultWidth;
  final int defaultHeight;
  final int targetColumns;
  final int targetRows;
  final bool horizontallyResizable, verticallyResizable;
  final int maxWidth;

  /// Smallest supported width in logical pixels, including horizontal resize.
  final int minimumDisplayWidth;
  final String label;

  /// Fixed RemoteViews often position controls relative to opposite edges.
  /// Stretching a square widget across a row separates them from the artwork.
  double displayWidth(double available) {
    final min = minimumDisplayWidth.toDouble();
    if (!horizontallyResizable || !available.isFinite) {
      return defaultWidth < min ? min : defaultWidth.toDouble();
    }
    final max = maxWidth >= min ? maxWidth.toDouble() : double.infinity;
    return available.clamp(min, max);
  }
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
class SystemWidgetView extends StatefulWidget {
  const SystemWidgetView({
    super.key,
    required this.placement,
    this.hostSize,
    this.onContentBounds,
  });
  final ValueChanged<Rect?>? onContentBounds;
  final SystemWidgetPlacement placement;

  /// Explicit native layout in dp. The parent may scale it as a single unit.
  /// Android reports the measured content bounds to the provider.
  final Size? hostSize;

  @override
  State<SystemWidgetView> createState() => _WidgetViewState();
}

class _WidgetViewState extends State<SystemWidgetView> {
  MethodChannel? _bounds;
  int _revision = 0;
  bool _enabled = false, _active = true, _scheduled = false;
  late FlutterView _view;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _view = View.of(context);
    _enabled = TickerMode.valuesOf(context).enabled;
    if (_enabled) {
      _observeViewport();
    } else {
      _setActive(false);
    }
  }

  // Offstage retains a platform view. Flutter still posts its transformed
  // offset as the panel moves. Match the screen after layout without asking
  // for frames or waking a native surface below the fold.
  void _observeViewport() {
    if (_scheduled) return;
    _scheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _scheduled = false;
      if (!mounted || !_enabled) return;
      final box = context.findRenderObject();
      if (box is RenderBox && box.attached && box.hasSize) {
        final screen =
            Offset.zero & (_view.physicalSize / _view.devicePixelRatio);
        final bounds = MatrixUtils.transformRect(
          box.getTransformTo(null),
          Offset.zero & box.size,
        );
        // Start drawing just before the leading edge enters the screen.
        _setActive(screen.inflate(24).overlaps(bounds));
      }
      _observeViewport();
    });
  }

  void _setActive(bool value) {
    if (_active == value) return;
    _active = value;
    if (_bounds != null) _syncActivity();
  }

  Future<void> _syncActivity() async {
    try {
      await _bounds?.invokeMethod<void>('active', _active);
    } on MissingPluginException {
      // Older hosts still retain the view while Flutter skips painting it.
    } on PlatformException {
      // The native view may already have detached during a page change.
    }
  }

  void _created(int id) {
    if (!mounted) return;
    _bounds?.setMethodCallHandler(null);
    _bounds = MethodChannel('dev.flutterlauncher/widget.bounds/$id');
    _bounds!.setMethodCallHandler((call) async {
      if (!mounted || call.method != 'bounds') return;
      final data = call.arguments as List;
      if (data[0] != _revision) return;
      final values = (data[1] as List?)?.cast<double>();
      widget.onContentBounds?.call(
        values == null
            ? null
            : Rect.fromLTRB(values[0], values[1], values[2], values[3]),
      );
    });
    if (!_active) _syncActivity();
    if (widget.onContentBounds != null) _watch();
  }

  Future<void> _watch() async {
    final token = ++_revision;
    try {
      await _bounds?.invokeMethod<void>(
        'watch',
        widget.onContentBounds == null ? null : token,
      );
    } on MissingPluginException {
      if (mounted && token == _revision) widget.onContentBounds?.call(null);
    } on PlatformException {
      if (mounted && token == _revision) widget.onContentBounds?.call(null);
    }
  }

  @override
  void didUpdateWidget(SystemWidgetView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if ((widget.onContentBounds == null) !=
            (oldWidget.onContentBounds == null) ||
        (widget.onContentBounds != null &&
            widget.hostSize != oldWidget.hostSize))
      _watch();
  }

  @override
  void dispose() {
    _bounds?.setMethodCallHandler(null);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final placement = widget.placement;
    final hostSize = widget.hostSize;
    final native = AndroidView(
      onPlatformViewCreated: _created,
      key: ValueKey(placement.handle),
      viewType: 'dev.flutterlauncher/widget',
      creationParams: placement.handle,
      creationParamsCodec: const StandardMessageCodec(),
    );
    if (hostSize != null)
      return SizedBox.fromSize(size: hostSize, child: native);
    return SizedBox(
      height: placement.height.toDouble(),
      child: LayoutBuilder(
        builder: (context, limits) {
          final width = placement.displayWidth(limits.maxWidth);
          final view = SizedBox(width: width, child: native);
          if (width <= limits.maxWidth) return Center(child: view);
          return SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: view,
          );
        },
      ),
    );
  }
}
