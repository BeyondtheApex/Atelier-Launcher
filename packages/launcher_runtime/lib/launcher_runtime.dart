/// Ordering rules for launcher host operations. Supply the bridge at startup.
library;

export 'src/desktop_session.dart';
export 'src/display_preferences.dart';
export 'src/frame_pump.dart';
export 'src/layer_session.dart';
export 'src/sensor_lease.dart';
export 'src/profile_catalog.dart';

/// Coalesces Home requests until the project finishes or takes over.
///
/// [animate] starts the project's transition. Call the supplied completion
/// when it reaches home. [commit] must stop any animation and apply the final
/// state synchronously, including when the engine has stopped drawing.
final class HomeCoordinator {
  HomeCoordinator({required this.commit, this.animate, bool visible = true})
    : _visible = visible;

  final void Function() commit;
  final void Function(void Function() finish)? animate;
  bool _visible;
  Object? _operation;

  void request() {
    if (_operation != null) return;
    final start = animate;
    if (!_visible || start == null) {
      commit();
      return;
    }
    final operation = _operation = Object();
    try {
      start(() {
        if (_operation == operation) _finish();
      });
    } catch (_) {
      if (_operation == operation) cancel();
      rethrow;
    }
  }

  void _finish() {
    _operation = null;
    commit();
  }

  /// Hiding without a pending return preserves the current page.
  void setVisible(bool visible) {
    _visible = visible;
    if (!visible && _operation != null) _finish();
  }

  /// Invalidate outstanding completions on gesture takeover or disposal.
  void cancel() => _operation = null;
}

/// Artwork survives a surface replacement. The right to expose it does not.
final class WallpaperGate {
  bool _painted = false;
  bool _surfaceReady = false;
  bool _initialPending = true;
  bool _lastSent = false;

  /// Call after painting the content. Pass false when discarding it.
  void artworkPainted([bool painted = true]) => _painted = painted;

  /// Subscribe to live events before querying the initial surface.
  /// Ignore the entire event (including rotation) when this returns false.
  bool surface(Map state, {bool initial = false}) {
    if ((initial && !_initialPending) || state['visible'] is! bool)
      return false;
    _initialPending = false;
    _surfaceReady =
        state['visible'] == true &&
        (!state.containsKey('frameReady') || state['frameReady'] == true);
    return true;
  }

  void pause() {
    _initialPending = false;
    _surfaceReady = false;
  }

  /// Null suppresses a duplicate. Reconnection always produces a snapshot.
  bool? update({required bool visible, bool reconnect = false}) {
    final ready = visible && _surfaceReady && _painted;
    if (!reconnect && ready == _lastSent) return null;
    return _lastSent = ready;
  }
}
