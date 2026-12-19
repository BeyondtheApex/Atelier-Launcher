import 'dart:async';

import '../launcher_runtime.dart' show WallpaperGate;

/// Coordinates host callbacks and visibility within a single Dart isolate.
final class DesktopSession {
  DesktopSession({required this.onVisibility}) : _gate = null;

  /// Subscribe first so a late snapshot cannot overwrite a newer surface.
  DesktopSession.wallpaper({
    required WallpaperGate gate,
    required this.onVisibility,
    required Stream<Object?> surfaces,
    required Future<Map?> Function() current,
    required void Function(Map state) onSurface,
    required void Function(Object error) onError,
  }) : _gate = gate {
    void accept(Object? state, {bool initial = false}) {
      if (_disposed ||
          state is! Map ||
          !gate.surface(state, initial: initial)) {
        return;
      }
      _setVisible(state['visible'] as bool);
      if (!_disposed) onSurface(state);
    }

    void report(Object error) {
      if (!_disposed) onError(error);
    }

    _events = surfaces.listen(accept, onError: report);
    Future.sync(current)
        .then((state) => accept(state, initial: true), onError: report);
  }

  static DesktopSession? _owner;
  final void Function(bool) onVisibility;
  final WallpaperGate? _gate;
  StreamSubscription<Object?>? _events;
  void Function()? _stop;
  bool _disposed = false;
  bool _visible = true;
  bool get visible => _visible;

  /// Reserve the host's single listener until dispose.
  void bindDesktop({
    required void Function({
      required void Function() onHome,
      required Future<void> Function() onConfiguration,
    })
    listen,
    required void Function() stop,
    required void Function() onHome,
    Future<void> Function()? onConfiguration,
  }) {
    if (_disposed || _gate != null || _owner != null) {
      throw StateError('Desktop listener unavailable');
    }
    listen(onHome: onHome, onConfiguration: onConfiguration ?? () async {});
    _owner = this;
    _stop = stop;
  }

  void _setVisible(bool value) {
    if (_disposed || _visible == value) return;
    _visible = value;
    onVisibility(value);
  }

  void resume() => _setVisible(true);

  /// A desktop can draw before focus. Wallpaper waits for its own surface.
  void inactive() {
    if (_gate == null) resume();
  }

  void hide() {
    if (_disposed) return;
    _gate?.pause();
    _setVisible(false);
  }

  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _events?.cancel();
    if (_owner == this) {
      _owner = null;
      _stop!();
    }
  }
}
