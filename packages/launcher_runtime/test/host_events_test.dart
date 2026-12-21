import 'dart:async';
import 'dart:typed_data';

import 'package:launcher_runtime/launcher_runtime.dart';
import 'package:test/test.dart';

Future<void> flush() => Future<void>.delayed(Duration.zero);
void main() {
  test(
    'shared failure, binary contention, offline edits and recovery',
    () async {
      final ipc = StreamController<bool>(sync: true);
      final states = StreamController<bool>(sync: true);
      final attempts = <bool>[];
      final topic = <Float64List>[], buffer = <Float64List>[];
      final data = Float64List.fromList([1]);
      var online = true, busy = false, closed = false, lost = 0;
      final errors = <Object>[];
      final link = LayerSession(
        clock: SessionClock(() => 1000000),
        fields: 1,
        connections: ipc.stream,
        onError: errors.add,
        onDisconnect: () => lost++,
        openBuffer: (shared, bytes) async {
          expect(bytes, 40);
          attempts.add(shared);
          if (shared) throw UnsupportedError('no shared memory');
          return LayerPort(
            online: () => online,
            connections: states.stream,
            write: (packet) {
              if (busy) return false;
              buffer.add(Float64List.fromList(packet));
              return true;
            },
            close: () async {
              closed = true;
            },
          );
        },
        publish: (packet) async {
          topic.add(packet);
          return true;
        },
        snapshot: () => data,
      );
      await link.start(connected: true, preferShared: true);
      expect(attempts, [true, false]);
      expect(errors.single, isA<UnsupportedError>());
      busy = true;
      data[0] = 2;
      link.send();
      expect(topic.last.last, 2);
      expect(topic.last[1], greaterThan(buffer.last[1]));
      online = false;
      states.add(false);
      ipc.add(false);
      expect(lost, 1);
      data[0] = 3;
      ipc.add(true);
      expect(topic.last.last, 3);
      expect(topic.first.last, 1);
      busy = false;
      online = true;
      states.add(true);
      expect(buffer.last.last, 3);
      await link.close();
      expect(closed, isTrue);
      expect(ipc.hasListener || states.hasListener, isFalse);
      await ipc.close();
      await states.close();
    },
  );

  test(
    'shared ordering across transports, old epochs, late and invalid packets',
    () async {
      final ipc = StreamController<bool>(sync: true);
      final topic = StreamController<Float64List>(sync: true);
      final changes = StreamController<void>(sync: true);
      final accepted = <(double, bool)>[];
      Float64List packet(
        double epoch,
        double sequence,
        double value, [
        double time = 20000000,
      ]) => Float64List.fromList([epoch, sequence, time, 0, value]);
      final link = LayerSession(
        clock: SessionClock(() => 20000000000),
        fields: 1,
        connections: ipc.stream,
        openBuffer: (_, _) async => LayerPort(
          online: () => true,
          connections: const Stream.empty(),
          changes: changes.stream,
          read: () => packet(1, 4, 4),
          close: () async {},
        ),
        onError: (e) => fail('$e'),
        onDisconnect: () {},
        messages: topic.stream,
        valid: (data) => data.first >= 0,
        receive: (data, sync) => accepted.add((data.first, sync)),
      );
      await link.start(connected: true, preferShared: true);
      topic.add(packet(1, 3, 3));
      topic.add(packet(1, 5, 5));
      changes.add(null);
      topic.add(packet(1, 6, 6, 1));
      topic.add(packet(1, 6, 6, 20000001));
      topic.add(packet(1, 6, double.nan));
      topic.add(packet(2, 1, -1));
      topic.add(Float64List(1));
      ipc.add(false);
      topic.add(packet(1, 6, 6));
      ipc.add(true);
      topic.add(packet(2, 1, 7, 0));
      topic.add(packet(1, 100, 8));
      expect(accepted, [(4.0, true), (5.0, true), (7.0, false)]);
      await link.close();
      await topic.close();
      await ipc.close();
      await changes.close();
    },
  );

  test(
    'a topic-only preview without the Android clock never extrapolates',
    () async {
      final sent = <Float64List>[];
      final clock = SessionClock(() => throw UnsupportedError('no clock'));
      final link = LayerSession(
        clock: clock,
        fields: 1,
        connections: const Stream.empty(),
        openBuffer: (_, _) async => throw UnsupportedError('no buffers'),
        onError: (_) {},
        onDisconnect: () {},
        snapshot: () => Float64List(1),
        publish: (p) async {
          sent.add(p);
          return true;
        },
      );
      await link.start(connected: true, preferShared: false);
      link.send();
      expect(sent.last[2], 0);
      expect(clock.ageUs(500), isNull);
      await link.close();
    },
  );

  test('release a port that finishes opening after disposal', () async {
    final pending = Completer<LayerPort>();
    var closed = false;
    final link = LayerSession(
      clock: SessionClock(() => 1000000),
      fields: 1,
      connections: const Stream.empty(),
      openBuffer: (_, _) => pending.future,
      onError: (e) => fail('$e'),
      onDisconnect: () {},
      snapshot: () => Float64List(1),
      publish: (_) async => true,
    );
    final opening = link.start(connected: false, preferShared: true);
    await link.close();
    pending.complete(
      LayerPort(
        online: () => true,
        connections: const Stream.empty(),
        close: () async {
          closed = true;
        },
      ),
    );
    await opening;
    expect(closed, isTrue);
  });

  test(
    'wallpaper yields to desktop, resumes with fallback, stops on hide',
    () async {
      final streams = <StreamController<int>>[];
      final types = <String>[], samples = <int>[];
      final lease = SensorLease<int>(
        wallpaper: true,
        watch: (type, {required hz}) {
          expect(streams.any((s) => s.hasListener), isFalse);
          types.add(type);
          final source = StreamController<int>(sync: true);
          streams.add(source);
          return source.stream;
        },
        onSample: samples.add,
        onError: (_) {},
      );
      await lease.update(visible: true, paired: false, hz: 30);
      streams.first.add(1);
      final stopped = lease.update(visible: true, paired: true, hz: 30);
      streams.first.add(2);
      await stopped;
      expect(streams.first.hasListener, isFalse);
      await lease.update(visible: true, paired: false, hz: 60);
      streams.last.addError(StateError('missing gravity'));
      await flush();
      expect(types.last, 'android.sensor.accelerometer');
      streams.last.add(3);
      await lease.update(visible: false, paired: false, hz: 60);
      expect(samples, [1, 3]);
      expect(streams.last.hasListener, isFalse);
      await lease.close();
      for (final s in streams) {
        await s.close();
      }
    },
  );

  test(
    'dirty results are dropped, profiles revalidated, hidden data restricted',
    () async {
      final changes = StreamController<void>(sync: true);
      final pending = Completer<List<int>>();
      var count = 0, locked = false;
      final visible = <List<int>>[];
      final catalog = ProfileCatalog<int>(
        load: () async => ++count == 1 ? pending.future : [1, 2, 3],
        profiles: () async => [
          {'profile': 1, 'unlocked': true},
          {'profile': 2, 'unlocked': !locked},
          {'profile': 3, 'quiet': true, 'kind': 'private'},
        ],
        profileOf: (id) => id,
        isCurrent: (id) => id == 1,
        publish: (apps, quiet) {
          expect(quiet, isEmpty);
          visible.add(apps);
        },
        onError: (e, _) => fail('$e'),
      );
      catalog.start(changes.stream);
      changes.add(null);
      pending.complete([2]);
      await flush();
      expect(visible.single, [1, 2]);
      locked = true;
      changes.add(null);
      expect(visible.last, [1]);
      await flush();
      expect(visible.last, [1]);
      catalog.hide();
      final before = count;
      changes.add(null);
      expect(count, before);
      locked = false;
      catalog.resume();
      await flush();
      expect(visible.last, [1, 2]);
      catalog.dispose();
      expect(changes.hasListener, isFalse);
      await changes.close();
    },
  );
}
