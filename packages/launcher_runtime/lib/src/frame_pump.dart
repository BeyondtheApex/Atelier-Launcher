/// Inject SchedulerBinding's scheduleFrameCallback / cancelFrameCallbackWithId.
/// The callback runs before build. No Flutter dependency or periodic timer.
typedef LayerFrames = ({
  int Function(void Function(Duration)) schedule,
  void Function(int) cancel,
});

/// A bounded burst of frame callbacks. A producer can mark input dirty many
/// times between two frames. A consumer can instead sample a latest-value port.
/// Keep the next vsync requested across short gaps in the input stream.
final class FramePump {
  FramePump({
    required this.frames,
    required this.sample,
    this.onActive,
    this.quietFrames = 3,
  }) {
    if (quietFrames < 1) throw ArgumentError.value(quietFrames);
  }

  final LayerFrames frames;
  final bool Function(bool dirty) sample;
  final void Function(bool active)? onActive;
  final int quietFrames;
  int? _id;
  int _quiet = 0;
  bool _active = false, _dirty = false;
  bool get active => _active;

  void wake() {
    _dirty = true;
    if (_active) return;
    _active = true;
    _id = frames.schedule(_tick);
    onActive?.call(true);
  }

  void _tick(Duration _) {
    _id = null;
    final dirty = _dirty;
    _dirty = false;
    try {
      final changed = sample(dirty);
      // sample may synchronously stop or restart the pump.
      if (!_active || _id != null) return;
      _quiet = changed || _dirty ? 0 : _quiet + 1;
      if (_quiet >= quietFrames) {
        stop();
      } else {
        _id = frames.schedule(_tick);
      }
    } catch (_) {
      stop();
      rethrow;
    }
  }

  void stop() {
    if (!_active) return;
    _active = _dirty = false;
    _quiet = 0;
    final id = _id;
    _id = null;
    if (id != null) frames.cancel(id);
    onActive?.call(false);
  }
}
