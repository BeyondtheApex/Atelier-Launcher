import 'dart:async';

/// Only the desktop samples while paired. Standalone wallpaper takes over
/// after disconnect. All replacements wait for the previous subscription.
final class SensorLease<T> {
  SensorLease({
    required this.wallpaper,
    required this.watch,
    required this.onSample,
    required this.onError,
    this.onReset,
    this.sources = const [
      'android.sensor.gravity',
      'android.sensor.accelerometer',
    ],
  });

  final bool wallpaper;
  final List<String> sources;
  final Stream<T> Function(String type, {required double hz}) watch;
  final void Function(T) onSample;
  final void Function(Object) onError;
  final void Function()? onReset;
  StreamSubscription<T>? _subscription;
  Future<void> _pending = Future.value();
  int _generation = 0, _source = 0;
  double _rate = 0;
  bool _closed = false;

  Future<void> update({
    required bool visible,
    required bool paired,
    required double hz,
  }) {
    if (_closed) return _pending;
    final rate = visible && !(wallpaper && paired) && hz.isFinite && hz > 0
        ? hz
        : 0.0;
    if (rate == _rate) return _pending;
    _rate = rate;
    if (rate == 0) {
      _source = 0;
      onReset?.call();
    }
    return _replace();
  }

  Future<void> _replace() {
    final generation = ++_generation;
    return _pending = _pending.then((_) async {
      final previous = _subscription;
      _subscription = null;
      try {
        await previous?.cancel();
      } catch (error) {
        onError(error);
      }
      if (_closed ||
          generation != _generation ||
          _rate == 0 ||
          _source >= sources.length)
        return;
      void fail(Object error) {
        if (_closed || generation != _generation) return;
        onError(error);
        _source++;
        onReset?.call();
        unawaited(_replace());
      }

      try {
        _subscription = watch(sources[_source], hz: _rate).listen(
          (value) {
            if (generation == _generation && !_closed) onSample(value);
          },
          onError: fail,
          onDone: () => fail(StateError('Sensor stream ended')),
        );
      } catch (error) {
        fail(error);
      }
    });
  }

  Future<void> close() {
    if (_closed) return _pending;
    _closed = true;
    return _replace();
  }
}
