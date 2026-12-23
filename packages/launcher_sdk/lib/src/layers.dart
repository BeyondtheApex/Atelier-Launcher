import 'dart:async';

import 'layer_buffer.dart';

import 'package:flutter/services.dart';

/// Shared between the two entry points. Include a version in [name] for incompatible changes.
class LayerCodec<T> {
  const LayerCodec(this.encode, this.decode);
  final Object? Function(T) encode;
  final T Function(Object?) decode;
}

class LayerTopic<T> {
  const LayerTopic(this.name, this.codec);
  final String name;
  final LayerCodec<T> codec;
  Future<bool> emit(T value) =>
      LayerIpc.instance._send('event', name, codec.encode(value));
  Future<bool> publish(T value) =>
      LayerIpc.instance._send('state', name, codec.encode(value));
  Stream<T> watch() => LayerIpc.instance._watch(name).map(codec.decode);
}

class LayerMethod<A, R> {
  const LayerMethod(this.name, this.input, this.output);
  final String name;
  final LayerCodec<A> input;
  final LayerCodec<R> output;
  Future<R> invoke(A args) async =>
      output.decode(await LayerIpc.instance._call(name, input.encode(args)));
  void Function() handle(FutureOr<R> Function(A) handler) {
    final methods = LayerIpc.instance._methods;
    Future<Object?> bound(Object? value) async =>
        output.encode(await handler(input.decode(value)));
    methods[name] = bound;
    return () {
      if (methods[name] == bound) methods.remove(name);
    };
  }
}

class LayerIpc {
  static final instance = LayerIpc._();
  static const _bridge = MethodChannel('dev.flutterlauncher/layers');
  static const _codec = StandardMessageCodec();
  final _connections = StreamController<bool>.broadcast();
  final _events = StreamController<(String, Object?)>.broadcast();
  final _latest = <String, Object?>{};
  final _outgoing = <String, Object?>{};
  final _calls = <int, Completer<Object?>>{};
  final _methods = <String, Future<Object?> Function(Object?)>{};
  int _id = 0;
  bool connected = false;
  Future<Map<String, dynamic>> surfaceInfo() => LayerBuffer.capabilities();
  Stream<bool> get connection => _connections.stream;
  Future<Map<String, dynamic>?> current() =>
      _bridge.invokeMapMethod<String, dynamic>('current');
  LayerIpc._() {
    _bridge.setMethodCallHandler(_receive);
    unawaited(current().then((v) => _online(v?['connected'] == true)));
  }

  void _online(bool up) {
    if (up == connected) return;
    connected = up;
    _connections.add(up);
    if (up) {
      unawaited(_send('hello', '', null));
    } else {
      _latest.clear();
      for (final c in _calls.values) {
        if (!c.isCompleted) c.completeError(StateError('peerOffline'));
      }
      _calls.clear();
    }
  }

  Stream<Object?> _watch(String name) => Stream.multi((sink) {
    if (_latest.containsKey(name)) sink.add(_latest[name]);
    final sub = _events.stream
        .where((e) => e.$1 == name)
        .listen((e) => sink.add(e.$2));
    sink.onCancel = sub.cancel;
  });

  Future<bool> _send(
    String type,
    String name,
    Object? value, [
    int id = 0,
  ]) async {
    final data = _codec.encodeMessage([type, name, value, id])!;
    if (data.lengthInBytes > 65536 || name.length > 128)
      throw ArgumentError('Layer IPC limit exceeded');
    if (type == 'state') {
      if (!_outgoing.containsKey(name) && _outgoing.length >= 64)
        throw StateError('Too many state topics');
      _outgoing[name] = value;
    }
    return await _bridge.invokeMethod<bool>(
          'send',
          data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes),
        ) ??
        false;
  }

  Future<Object?> _call(String name, Object? value) async {
    if (_calls.length >= 32) throw StateError('Too many pending requests');
    final id = ++_id;
    final waiter = _calls[id] = Completer<Object?>();
    try {
      if (!await _send('request', name, value, id))
        throw StateError('peerOffline');
      return await waiter.future.timeout(const Duration(seconds: 10));
    } finally {
      _calls.remove(id);
    }
  }

  Future<void> _receive(MethodCall call) async {
    if (call.method == 'connected') {
      _online(call.arguments as bool);
      return;
    }
    final bytes = call.arguments as Uint8List;
    // MethodChannel can return a slice at an odd offset. The nested codec
    // aligns typed lists relative to the start of its own message.
    final aligned = bytes.offsetInBytes % 8 == 0 ? bytes : Uint8List.fromList(bytes);
    final row = _codec.decodeMessage(ByteData.sublistView(aligned)) as List;
    final name = row[1] as String;
    final id = row[3] as int;
    switch (row[0]) {
      case 'hello':
        for (final entry in _outgoing.entries.toList()) {
          await _send('state', entry.key, entry.value);
        }
      case 'state':
      case 'event':
        if (row[0] == 'state' &&
            (_latest.length < 64 || _latest.containsKey(name)))
          _latest[name] = row[2];
        _events.add((name, row[2]));
      case 'request':
        try {
          final handler = _methods[name];
          if (handler == null) throw UnsupportedError(name);
          await _send('result', name, await handler(row[2]), id);
        } catch (error) {
          await _send('error', name, error.toString(), id);
        }
      case 'result':
        _calls.remove(id)?.complete(row[2]);
      case 'error':
        _calls.remove(id)?.completeError(StateError(row[2].toString()));
    }
  }
}

/// Android dynamic color styles. Availability depends on the system image.
enum WallpaperThemeStyle {
  tonalSpot('TONAL_SPOT'),
  spritz('SPRITZ'),
  vibrant('VIBRANT'),
  expressive('EXPRESSIVE'),
  rainbow('RAINBOW'),
  fruitSalad('FRUIT_SALAD');

  const WallpaperThemeStyle(this.androidName);
  final String androidName;
}

/// One engine's state. Missing flags mean unknown (older hosts or previews).
/// A shared engine may serve both destinations without changing visibility.
class LiveWallpaperState {
  const LiveWallpaperState(this.data);
  final Map<Object?, Object?> data;
  bool get visible => data['visible'] == true;
  bool get preview => data['preview'] == true;
  bool? get keyguardLocked => data['keyguardLocked'] as bool?;
  bool? get isHomeWallpaper => data['isHomeWallpaper'] as bool?;
  bool? get isLockWallpaper => data['isLockWallpaper'] as bool?;
}

/// Android broadcast or HomeActivity callback, with a point-in-time sample.
/// USER_PRESENT is a broadcast, not a guaranteed unlock transition.
enum ScreenAction {
  screenOn('android.intent.action.SCREEN_ON'),
  screenOff('android.intent.action.SCREEN_OFF'),
  userPresent('android.intent.action.USER_PRESENT'),
  desktopResume('desktopResume'),
  desktopPause('desktopPause'),
  desktopFocus('desktopFocus'),
  desktopBlur('desktopBlur');

  const ScreenAction(this.nameOnHost);
  final String nameOnHost;
}

class ScreenEvent {
  const ScreenEvent(this.action, this.elapsedNs, this.keyguardLocked);
  final ScreenAction action;
  final int elapsedNs;
  final bool? keyguardLocked;
}

/// Read-only copy of an Engine.onCommand call. No reply is expected from Dart.
/// Action names are open-ended. Vendor/system commands may never arrive.
class WallpaperCommand {
  WallpaperCommand.fromMap(Map data)
    : action = data['action'] as String,
      x = data['x'] as int,
      y = data['y'] as int,
      z = data['z'] as int,
      elapsedNs = data['elapsedNs'] as int,
      preview = data['preview'] == true,
      resultRequested = data['resultRequested'] == true,
      extras = Map<String, Object?>.from(data['extras'] as Map);
  final String action;
  final int x, y, z, elapsedNs;
  final bool preview, resultRequested;
  final Map<String, Object?> extras;
}

class LiveWallpaper {
  static Future<LiveWallpaperState?> currentState() async {
    final data = await current();
    return data == null ? null : LiveWallpaperState(data);
  }

  static Stream<LiveWallpaperState> get states => events
      .where((event) => event.method == 'state')
      .map((event) => LiveWallpaperState(event.arguments as Map));

  static Stream<WallpaperCommand> get commands => events
      .where((event) => event.method == 'command')
      .map((event) => WallpaperCommand.fromMap(event.arguments as Map));

  static Stream<ScreenEvent> get screenEvents => events
      .where((event) => event.method == 'screen')
      .expand((event) sync* {
        final data = event.arguments as Map;
        for (final action in ScreenAction.values) {
          if (action.nameOnHost == data['action']) {
            yield ScreenEvent(
              action,
              data['elapsedNs'] as int,
              data['keyguardLocked'] as bool?,
            );
            return;
          }
        }
      });

  static const _bridge = MethodChannel('dev.flutterlauncher/live-wallpaper');
  static final _events = StreamController<MethodCall>.broadcast();
  static Stream<MethodCall> get events {
    _bridge.setMethodCallHandler((call) async {
      _events.add(call);
    });
    return _events.stream;
  }

  static Future<Map<String, dynamic>?> current() =>
      _bridge.invokeMapMethod<String, dynamic>('current');

  /// Report stable theme colors to Android. Older hosts accept only primary.
  static Future<void> palette(
    int primary, [
    int? secondary,
    int? tertiary,
  ]) async {
    if (tertiary != null && secondary == null) {
      throw ArgumentError('tertiary requires secondary');
    }
    final colors = [primary, ?secondary, ?tertiary];
    if (colors.any((c) => c < -0x80000000 || c > 0xffffffff)) {
      throw ArgumentError('expected 32-bit ARGB colors');
    }
    try {
      await _bridge.invokeMethod<void>('palette', colors);
    } on MissingPluginException {
      await color(primary);
    }
  }

  /// Report a single seed. Hosts with system theme access can also set the
  /// optional style. Omit it to preserve the user's existing style.
  static Future<void> color(int argb, {WallpaperThemeStyle? style}) async {
    if (style != null) {
      try {
        await _bridge.invokeMethod<void>('themeColor', {
          'color': argb,
          'style': style.androidName,
        });
        return;
      } on MissingPluginException {
        // Older hosts only support a seed.
      }
    }
    await _bridge.invokeMethod<void>('color', argb);
  }
}
