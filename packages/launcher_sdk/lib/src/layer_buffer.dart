import 'dart:async';
import 'dart:collection';
import 'dart:typed_data';

import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';

import 'launcher_automation.dart' show LauncherAutomation;
import 'layer_memory_stub.dart'
    if (dart.library.ffi) 'layer_memory.dart'
    as native;

enum LayerRole { launcher, wallpaper }

enum LayerTransport { binary, shared }

enum LayerConnection { offline, online, incompatible, closed }

/// Android CLOCK_BOOTTIME, stepped from a shared origin during fixed recording.
abstract final class LayerClock {
  static int nowNs() => LauncherAutomation.layerTimeNs ?? native.nowNs();
  static bool get stepped => LauncherAutomation.layerTimeNs != null;
  static int? _offsetNs;

  /// Project the engine's raw vsync into the same boot clock as the peer.
  /// Outside a frame, during fixed capture or with a stale calibration use
  /// the caller's clock. Do not use this timestamp for packet ordering.
  static int frameUs(int nowUs) {
    final offset = _offsetNs;
    if (offset == null || stepped) return nowUs;
    final binding = SchedulerBinding.instance;
    if (binding.schedulerPhase != SchedulerPhase.transientCallbacks)
      return nowUs;
    final frame =
        binding.currentSystemFrameTimeStamp.inMicroseconds + offset ~/ 1000;
    return frame <= nowUs && nowUs - frame <= 50000 ? frame : nowUs;
  }

  /// Sample again after suspend/resume. The midpoint compensates for the
  /// interval between the two CLOCK_BOOTTIME reads on the Android thread.
  static Future<({int offsetNs, int uncertaintyNs})> calibrate() async {
    _offsetNs = null;
    final data = await LayerBuffer.capabilities();
    final span = data['uncertaintyNs'] as int;
    final offset =
        (data['elapsedNs'] as int) - (data['uptimeNs'] as int) - span ~/ 2;
    if (span >= 0 && span <= 1000000) _offsetNs = offset;
    return (offsetNs: offset, uncertaintyNs: (span + 1) ~/ 2);
  }
}

class LayerRecord {
  const LayerRecord(
    this.epoch,
    this.sequence,
    this.sourceNs,
    this.commitNs,
    this.dropped,
    this.updated,
  );
  final int epoch, sequence, sourceNs, commitNs, dropped;
  final bool updated;
  int get ageNs => LayerClock.nowNs() - sourceNs;
}

class LayerBuffer {
  LayerBuffer._(
    this.name,
    this.recordBytes,
    this.capacity,
    this._id,
    this._epoch,
    this.isWriter,
    this.shared,
  ) : _scratch = Uint8List(32 + recordBytes) {
    _changes = StreamController<void>.broadcast(
      onListen: () => _watch(true),
      onCancel: () => _watch(false),
    );
  }
  static const _bridge = MethodChannel('dev.flutterlauncher/buffers');
  static final _active = <int, LayerBuffer>{};
  static Future<Map<String, dynamic>> capabilities() async =>
      (await _bridge.invokeMapMethod<String, dynamic>('info', const {}))!;

  /// Each name has exactly one writer. Peers must agree on versioned name,
  /// dimensions and transport. Cross-project links require two explicit opt-ins.
  static Future<LayerBuffer> open({
    required String name,
    required LayerRole writer,
    required int recordBytes,
    int capacity = 16,
    LayerTransport transport = LayerTransport.binary,
    double notifyHz = 0,
    String? peerProject,
  }) async {
    if (name.isEmpty ||
        name.length > 128 ||
        recordBytes < 1 ||
        recordBytes > 4096 ||
        capacity < 1 ||
        capacity > 256 ||
        recordBytes * capacity > 262144 ||
        !notifyHz.isFinite ||
        notifyHz < 0) {
      throw ArgumentError('Invalid layer buffer specification');
    }
    _bridge.setMethodCallHandler(_receive);
    final row = (await _bridge.invokeMapMethod<String, dynamic>('open', {
      'name': name,
      'writer': writer.name,
      'bytes': recordBytes,
      'capacity': capacity,
      'shared': transport == LayerTransport.shared,
      'notifyHz': notifyHz,
      'peerProject': peerProject,
    }))!;
    final b = LayerBuffer._(
      name,
      recordBytes,
      capacity,
      row['id'] as int,
      row['epoch'] as int,
      row['writer'] as bool,
      row['shared'] as bool,
    );
    _active[b._id] = b;
    return b;
  }

  final String name;
  final int recordBytes, capacity, _id, _epoch;
  final bool isWriter, shared;
  final Uint8List _scratch;
  final _records = Queue<Uint8List>();
  late final StreamController<void> _changes;
  final _states = StreamController<LayerConnection>.broadcast();
  LayerConnection _state = LayerConnection.offline;
  LayerConnection get state => _state;
  Stream<LayerConnection> get connection => _states.stream;
  Stream<void> get changes => _changes.stream;
  bool _notify = false, _busy = false, _queued = false, _polling = false;
  int _remote = 0, _written = 0, _last = 0, _merged = 0;
  Uint8List? _pending;
  Map<String, Object> get _args => {'id': _id, 'name': name};

  /// Suspend per-write wakeups while a single consumer samples the latest
  /// shared snapshot each frame. Re-arming WATCH asks the writer to replay
  /// its latest sequence, even if it was written while WATCH was disabled.
  void setFramePolling(bool active) {
    if (!shared || isWriter || _polling == active) return;
    _polling = active;
    if (_changes.hasListener) _watch(!active);
  }

  void _watch(bool enabled) {
    if (!shared || isWriter || _state == LayerConnection.closed) return;
    unawaited(
      _control('watch', {'enabled': enabled && !_polling, 'sequence': _last}),
    );
  }

  Future<void> _control(String command, Map<String, Object?> args) async {
    try {
      await _bridge.invokeMethod<void>(command, {..._args, ...args});
    } on PlatformException catch (e) {
      if (_state != LayerConnection.closed) _changes.addError(e);
    }
  }

  static Future<void> _receive(MethodCall call) async {
    final row = call.arguments as List;
    final b = _active[row[0]];
    if (b == null) return;
    final remote = row[1] as int;
    switch (call.method) {
      case 'watch':
        if (remote != b._remote) return;
        b._notify = row[2] == true;
        if (b._notify && b._written > 0) b._offer(null);
      case 'record':
        if (remote != b._remote) return;
        if (!b.shared) b._append(row[2] as Uint8List);
        b._changes.add(null);
        await b._control('ack', {'remote': remote});
      default:
        if (remote != b._remote && !b.isWriter) {
          b._records.clear();
          b._last = 0;
        }
        b._remote = remote;
        b._state = LayerConnection.values.byName(call.method);
        if (b._state != LayerConnection.online) b._notify = false;
        b._states.add(b._state);
    }
  }

  void _append(Uint8List packet) {
    if (packet.length != recordBytes + 32) return;
    if (_records.isNotEmpty &&
        ByteData.sublistView(_records.last).getInt64(8, Endian.little) >=
            ByteData.sublistView(packet).getInt64(8, Endian.little))
      return;
    if (_records.length >= capacity) _records.removeFirst();
    _records.addLast(packet);
  }

  // Bound the platform queue even when a producer runs faster than its peer.
  void _offer(Uint8List? packet) {
    if (_queued) _merged++;
    _pending = packet;
    _queued = true;
    if (!_busy) unawaited(_flush());
  }

  Future<void> _flush() async {
    _busy = true;
    try {
      while (_queued && _state != LayerConnection.closed) {
        _queued = false;
        await _control('write', {'payload': _pending});
      }
    } finally {
      _busy = false;
    }
  }

  /// Returns the local sequence, or zero on transient contention.
  int write(TypedData data, {int? sourceNs}) {
    if (!isWriter || _state == LayerConnection.closed)
      throw StateError('Not an open writer');
    if (data.lengthInBytes != recordBytes)
      throw ArgumentError('Incorrect record length');
    final payload = Uint8List.sublistView(data);
    final now = LayerClock.nowNs();
    final source = sourceNs ?? now;
    if (source < 0) throw RangeError.value(source);
    if (shared) {
      final seq = native.write(_id, payload, source);
      if (seq <= 0) return 0;
      _written = seq;
      if (_notify) _offer(null);
    } else {
      final packet = Uint8List(recordBytes + 32);
      ByteData.sublistView(packet)
        ..setInt64(0, _epoch, Endian.little)
        ..setInt64(8, ++_written, Endian.little)
        ..setInt64(16, source, Endian.little)
        ..setInt64(24, now, Endian.little);
      packet.setRange(32, packet.length, payload);
      _append(packet);
      _offer(packet);
    }
    return _written;
  }

  /// Omit after for latest, or pass a sequence for the oldest retained newer
  /// record. A failed read leaves the caller's destination untouched.
  LayerRecord readInto(TypedData target, {int? after, int? atNs}) {
    if (_state == LayerConnection.closed) throw StateError('Closed buffer');
    if (target.lengthInBytes != recordBytes ||
        (after != null && atNs != null) ||
        (after ?? 0) < 0 ||
        (atNs ?? 0) < 0)
      throw ArgumentError('Invalid read');
    Uint8List? packet;
    if (shared) {
      if (native.read(_id, _scratch, after ?? -1, atNs ?? -1) == 1)
        packet = _scratch;
    } else {
      if (after == null && atNs == null && _records.isNotEmpty) {
        packet = _records.last;
      } else
        for (final row in _records) {
          final header = ByteData.sublistView(row);
          if (atNs != null && header.getInt64(16, Endian.little) > atNs)
            continue;
          if (after != null && header.getInt64(8, Endian.little) <= after)
            continue;
          packet = row;
          if (after != null) break;
        }
    }
    if (packet == null) return const LayerRecord(0, 0, 0, 0, 0, false);
    final h = ByteData.sublistView(packet);
    final seq = h.getInt64(8, Endian.little);
    final previous = after ?? _last;
    final updated = atNs != null || seq > previous;
    if (after == null && atNs == null) _last = seq;
    Uint8List.sublistView(target).setRange(0, recordBytes, packet, 32);
    return LayerRecord(
      h.getInt64(0, Endian.little),
      seq,
      h.getInt64(16, Endian.little),
      h.getInt64(24, Endian.little),
      seq > previous ? seq - previous - 1 : 0,
      updated,
    );
  }

  List<LayerRecord> readBatch(Uint8List destination, {int after = 0}) {
    if (destination.length % recordBytes != 0 ||
        destination.length > recordBytes * capacity)
      throw ArgumentError('Invalid batch length');
    final rows = <LayerRecord>[];
    for (int i = 0; i < destination.length; i += recordBytes) {
      final item = readInto(
        Uint8List.sublistView(destination, i, i + recordBytes),
        after: after,
      );
      if (!item.updated) break;
      rows.add(item);
      after = item.sequence;
    }
    return rows;
  }

  Future<Map<String, dynamic>> metrics() async => {
    ...?(await _bridge.invokeMapMethod<String, dynamic>('metrics', _args)),
    'written': _written,
    'mergedInDart': _merged,
    'polling': _polling,
    'lastRead': _last,
    'shared': shared,
  };

  Future<void> close() async {
    if (_state == LayerConnection.closed) return;
    _state = LayerConnection.closed;
    _active.remove(_id);
    _records.clear();
    _pending = null;
    _states.add(_state);
    unawaited(_changes.close());
    unawaited(_states.close());
    await _bridge.invokeMethod<void>('close', _args);
  }
}
