import 'dart:async';
import 'dart:typed_data';

import 'package:launcher_runtime/launcher_runtime.dart';
import 'package:test/test.dart';

class Frames {
  var serial = 0;
  final pending = <int, void Function(Duration)>{};
  LayerFrames get binding => (
    schedule: (callback) {
      pending[++serial] = callback;
      return serial;
    },
    cancel: pending.remove,
  );
  void tick() => pending.remove(pending.keys.single)!(Duration.zero);
}

void main() {
  test('many moves schedule one paint and gaps are bounded', () {
    final frames = Frames();
    final calls = <bool>[];
    final pump = FramePump(
      frames: frames.binding,
      sample: (dirty) {
        calls.add(dirty);
        return dirty;
      },
    );
    for (var i = 0; i < 100; i++) {
      pump.wake();
    }
    frames.tick();
    frames.tick();
    pump.wake();
    for (var i = 0; i < 4; i++) {
      frames.tick();
    }
    expect(calls, [true, false, true, false, false, false]);
    expect(frames.pending, isEmpty);
    pump.wake();
    pump.stop();
    expect(frames.pending, isEmpty);
  });

  test('a failed sample restores wakeups', () {
    final frames = Frames();
    final active = <bool>[];
    final pump = FramePump(
      frames: frames.binding,
      onActive: active.add,
      sample: (_) => throw StateError('failed'),
    );
    pump.wake();
    expect(frames.tick, throwsStateError);
    expect(active, [true, false]);
    expect(frames.pending, isEmpty);
  });

  test(
    'shared writer reuses storage and fallback owns a stable snapshot',
    () async {
      final data = Float64List.fromList([.1]);
      var dragging = true;
      final sent = <Float64List>[];
      final writes = <Float64List>[];
      final link = LayerSession(
        epoch: 1,
        clock: SessionClock(() => 123000),
        fields: 1,
        connections: const Stream.empty(),
        openBuffer: (_, _) async => LayerPort(
          online: () => true,
          connections: const Stream.empty(),
          write: (packet) {
            writes.add(packet); // Inspect identity only, never use stale data.
            return writes.length != 2;
          },
          close: () async {},
        ),
        snapshot: () => data,
        continuous: () => dragging,
        publish: (packet) async {
          sent.add(packet);
          return true;
        },
        onDisconnect: () {},
        onError: (e) => fail('$e'),
      );
      await link.start(connected: true, preferShared: true);
      data[0] = .5;
      link.send();
      dragging = false;
      data[0] = 1;
      link.send();
      expect(writes, hasLength(3));
      expect(identical(writes.first, writes.last), isTrue);
      expect(writes.last, [1, 4, 123, 0, 1]);
      expect(sent.first, [1, 1, 123, 1, .1]);
      expect(sent.last, [1, 3, 123, 1, .5]);
      expect(link.metrics()['topicWrites'], 2);
      await link.close();
    },
  );

  for (final shared in [true, false]) {
    test(
      'stream, last move, quiet race, hide, reconnect and dispose shared=$shared',
      () async {
        final frames = Frames();
        final ipc = StreamController<bool>(sync: true);
        final signals = StreamController<void>(sync: true);
        final accepted = <double>[];
        final states = <bool>[];
        var seq = 0;
        Float64List? latest;
        void write(double value, {double mode = 1}) {
          latest = Float64List.fromList([
            1,
            (++seq).toDouble(),
            0,
            mode,
            value,
          ]);
        }

        var race = false;
        final link = LayerSession(
          clock: SessionClock(() => 0),
          fields: 1,
          connections: ipc.stream,
          messages: const Stream.empty(),
          frames: frames.binding,
          openBuffer: (_, _) async => LayerPort(
            online: () => true,
            connections: const Stream.empty(),
            changes: signals.stream,
            read: () => latest,
            close: () async {},
            setPolling: (active) {
              states.add(active);
              if (!active && race) {
                race = false;
                write(7, mode: 0);
                scheduleMicrotask(() => signals.add(null));
              }
            },
          ),
          receive: (data, _) => accepted.add(data.single),
          onDisconnect: () {},
          onError: (e) => fail('$e'),
        );
        await link.start(connected: true, preferShared: shared);
        write(1);
        signals.add(null);
        write(2);
        signals.add(null);
        write(3);
        if (shared) {
          frames.tick();
        } else {
          signals.add(null);
        }
        write(4, mode: 2);
        signals.add(null);
        write(5, mode: 0);
        if (shared) {
          frames.tick();
        } else {
          signals.add(null);
        }
        expect(accepted, shared ? [1, 3, 5] : [1, 2, 3, 5]);
        expect(states, shared ? [true, false] : isEmpty);
        expect(frames.pending, isEmpty);
        write(6);
        signals.add(null);
        if (shared) {
          race = true;
          for (var i = 0; i < 3; i++) {
            frames.tick();
          }
          await Future<void>.delayed(Duration.zero);
          expect(accepted.last, 7);
        }
        write(8);
        signals.add(null);
        link.setVisible(false);
        expect(frames.pending, isEmpty);
        write(9);
        signals.add(null);
        expect(frames.pending, isEmpty);
        write(10);
        link.setVisible(true);
        expect(accepted.last, 10);
        ipc.add(false);
        expect(frames.pending, isEmpty);
        write(11);
        signals.add(null);
        expect(accepted.last, 10);
        ipc.add(true);
        expect(accepted.last, 11);
        expect(frames.pending.length, shared ? 1 : 0);
        await link.close();
        expect(frames.pending, isEmpty);
        expect(states.where((x) => x).length, states.where((x) => !x).length);
        await ipc.close();
        await signals.close();
      },
    );
  }
}
