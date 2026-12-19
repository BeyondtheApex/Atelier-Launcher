import 'dart:async';
import 'dart:typed_data';

/// Both engines should inject LayerClock.nowNs. If unavailable, only local
/// intervals can be measured. Select the time base before starting any motion.
final class SessionClock {
  SessionClock(int Function() nowNs) {
    try {
      if (nowNs() > 0) _shared = nowNs;
    } catch (_) {
      // A preview or an older engine may have no native clock.
    }
  }

  final _local = Stopwatch()..start();
  int Function()? _shared;
  bool get shared => _shared != null;
  int get nowUs =>
      _shared == null ? _local.elapsedMicroseconds : _shared!() ~/ 1000;

  /// Age on the common boot clock. Zero marks an unsynchronised sender.
  int? ageUs(int sourceUs) =>
      !shared || sourceUs <= 0 ? null : nowUs - sourceUs;
}

/// Adapt one fixed-length host buffer. A write must consume the data before
/// returning. A read returns null if the latest record was already consumed.
final class LayerPort {
  const LayerPort({
    required this.online,
    required this.connections,
    required this.close,
    this.changes,
    this.read,
    this.write,
  });
  final bool Function() online;
  final Stream<bool> connections;
  final Future<void> Function() close;
  final Stream<void>? changes;
  final Float64List? Function()? read;
  final bool Function(Float64List)? write;
}

/// Single-writer snapshots shared across a fast buffer and a message topic.
/// Use a new versioned channel name whenever the payload layout changes.
final class LayerSession {
  LayerSession({
    required this.clock,
    required this.fields,
    required this.connections,
    required this.openBuffer,
    required this.onError,
    required this.onDisconnect,
    this.publish,
    this.snapshot,
    this.messages,
    this.receive,
    this.onReconnect,
    this.valid,
    this.maxAge = const Duration(seconds: 10),
    int? epoch,
  }) : _epoch =
           epoch ??
           (clock.shared
               ? clock.nowUs
               : DateTime.now().microsecondsSinceEpoch) {
    if (fields < 1 ||
        fields > 509 ||
        !_integer(_epoch.toDouble()) ||
        maxAge <= Duration.zero) {
      throw ArgumentError('Invalid layer configuration');
    }
    if (writer != (snapshot != null) ||
        writer == (receive != null) ||
        writer == (messages != null)) {
      throw ArgumentError('Provide publish + snapshot or messages + receive');
    }
  }

  final SessionClock clock;
  final int fields, _epoch;
  final Duration maxAge;
  final Stream<bool> connections;
  final Future<LayerPort> Function(bool shared, int bytes) openBuffer;
  final void Function(Object) onError;
  final void Function() onDisconnect;
  final void Function()? onReconnect;
  final Future<bool> Function(Float64List)? publish;
  final Float64List Function()? snapshot;
  final Stream<Float64List>? messages;
  final void Function(Float64List data, bool synchronized)? receive;
  final bool Function(Float64List data)? valid;
  final _subscriptions = <StreamSubscription>[];
  LayerPort? _port;
  bool _closed = false, _started = false, _connected = false;
  int _sequence = 0, _lastEpoch = 0, _lastSequence = 0;
  bool get writer => publish != null;
  bool get buffered => !_closed && (_port?.online() ?? false);
  int get recordBytes => (fields + 3) * Float64List.bytesPerElement;
  static bool _integer(double v) =>
      v > 0 && v <= 9007199254740991 && v == v.truncateToDouble();

  void _error(Object error) {
    if (!_closed) onError(error);
  }

  Future<void> start({
    required bool connected,
    required bool preferShared,
  }) async {
    if (_started || _closed)
      throw StateError('Session already started or closed');
    _started = true;
    _connected = connected;
    _subscriptions.add(
      connections.listen((up) {
        if (_closed || _connected == up) return;
        _connected = up;
        if (up) {
          _restore();
        } else {
          onDisconnect();
        }
      }, onError: _error),
    );
    if (!writer) _subscriptions.add(messages!.listen(_accept, onError: _error));
    if (connected) _restore();
    for (final shared in [if (preferShared) true, false]) {
      if (_closed) return;
      LayerPort port;
      try {
        port = await openBuffer(shared, recordBytes);
      } catch (error) {
        _error(error);
        continue;
      }
      if (_closed) {
        await port.close();
        return;
      }
      if (writer
          ? port.write == null
          : port.read == null || port.changes == null) {
        _error(StateError('Buffer role does not match session'));
        await port.close();
        continue;
      }
      _port = port;
      _subscriptions.add(
        port.connections.listen((up) {
          if (_closed) return;
          if (up || _connected) {
            _restore();
          } else {
            onDisconnect();
          }
        }, onError: _error),
      );
      if (!writer) {
        _subscriptions.add(
          port.changes!.listen((_) => _read(), onError: _error),
        );
      }
      if (buffered) _restore();
      break;
    }
  }

  void _restore() {
    if (writer) {
      send();
    } else {
      _read();
    }
    onReconnect?.call();
  }

  void _read() {
    if (!buffered) return;
    Float64List? packet;
    try {
      packet = _port!.read!();
    } catch (error) {
      _error(error);
      return;
    }
    if (packet != null) _accept(packet);
  }

  void _accept(Float64List packet) {
    if (_closed || !_connected || packet.length != fields + 3) return;
    final epoch = packet[0], sequence = packet[1], time = packet[2];
    if (!_integer(epoch) ||
        !_integer(sequence) ||
        (time != 0 && !_integer(time)))
      return;
    if (epoch < _lastEpoch ||
        (epoch == _lastEpoch && sequence <= _lastSequence))
      return;
    final age = clock.ageUs(time.toInt());
    if (age != null && (age < 0 || age > maxAge.inMicroseconds)) return;
    final data = Float64List.sublistView(packet, 3);
    if (!data.every((v) => v.isFinite) || valid?.call(data) == false) return;
    _lastEpoch = epoch.toInt();
    _lastSequence = sequence.toInt();
    receive!(data, age != null);
  }

  /// Capture fresh state, even on reconnection. Never retain a mutable
  /// application buffer or reuse its storage for asynchronous topic sends.
  void send() {
    if (_closed || !writer) return;
    final data = snapshot!();
    if (data.length != fields)
      throw ArgumentError('Unexpected snapshot length');
    final packet = Float64List(fields + 3)
      ..[0] = _epoch.toDouble()
      ..[1] = (++_sequence).toDouble()
      ..[2] = clock.shared ? clock.nowUs.toDouble() : 0
      ..setAll(3, data);
    if (buffered) {
      try {
        if (_port!.write!(packet)) return;
      } catch (error) {
        _error(error);
      }
    }
    unawaited(_publish(packet));
  }

  Future<void> _publish(Float64List packet) async {
    try {
      await publish!(packet);
    } catch (error) {
      _error(error);
    }
  }

  Future<void> close() async {
    if (_closed) return;
    _closed = true;
    try {
      await Future.wait(_subscriptions.map((s) => s.cancel()));
    } finally {
      await _port?.close();
    }
  }
}
