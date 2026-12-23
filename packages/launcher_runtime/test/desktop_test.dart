import 'dart:async';

import 'package:test/test.dart';
import 'package:launcher_runtime/launcher_runtime.dart';

void main() {
  test('Home and launch coalesce, a hidden engine commits without a frame', () {
    final finishes = <void Function()>[];
    var commits = 0;
    final home = HomeCoordinator(
      animate: finishes.add,
      commit: () => commits++,
    );
    home.request();
    home.request();
    expect(finishes, hasLength(1));
    home.setVisible(false);
    finishes.single();
    expect(commits, 1);
    home.setVisible(true);
    home.setVisible(false);
    expect(commits, 1);
    home.request();
    expect(commits, 2);
    expect(finishes, hasLength(1));
  });

  test('an interrupted completion cannot finish the next return', () {
    final finishes = <void Function()>[];
    var commits = 0;
    final home = HomeCoordinator(
      animate: finishes.add,
      commit: () => commits++,
    );
    home.request();
    home.cancel();
    home.request();
    finishes.first();
    expect(commits, 0);
    finishes.last();
    finishes.last();
    expect(commits, 1);
    home.request();
    finishes.last();
    expect(commits, 2);
  });

  test(
    'an instant desktop releases its listener and keeps search on lock',
    () async {
      var search = true;
      var reloads = 0;
      final home = HomeCoordinator(commit: () => search = false);
      final desktop = DesktopSession(onVisibility: home.setVisible);
      addTearDown(desktop.dispose);
      void Function()? press;
      late Future<void> Function() reload;
      desktop.bindDesktop(
        listen: ({required onHome, required onConfiguration}) {
          press = onHome;
          reload = onConfiguration;
        },
        stop: () => press = null,
        onHome: home.request,
        onConfiguration: () async {
          reloads++;
        },
      );
      desktop.hide();
      desktop.inactive();
      expect(desktop.visible, isTrue);
      expect(search, isTrue);
      await reload();
      expect(reloads, 1);
      press!();
      expect(search, isFalse);
      desktop.dispose();
      expect(press, isNull);
    },
  );

  test(
    'wallpaper reattaches with cached content and reports false on reconnect',
    () {
      final gate = WallpaperGate();
      bool? send({bool reconnect = false}) =>
          gate.update(visible: true, reconnect: reconnect);
      const ready = {'visible': true, 'frameReady': true};
      gate.surface(ready, initial: true);
      expect(send(reconnect: true), isFalse);
      gate.artworkPainted();
      expect(send(), isTrue);
      gate.pause();
      expect(send(), isFalse);
      gate.surface({'visible': true, 'frameReady': false});
      gate.artworkPainted();
      expect(send(), isNull);
      expect(send(reconnect: true), isFalse);
      gate.surface(ready);
      expect(send(), isTrue);
      expect(send(), isNull);
      gate.artworkPainted(false);
      expect(send(), isFalse);
      gate.surface({'visible': true});
      gate.artworkPainted();
      expect(send(), isTrue);
    },
  );

  test('a shared wallpaper reports unlock even when it stays visible', () async {
    final events = StreamController<Map>(sync: true);
    addTearDown(events.close);
    final locks = <bool>[];
    final session = DesktopSession.wallpaper(
      gate: WallpaperGate(),
      surfaces: events.stream,
      current: () async => null,
      onVisibility: (_) => fail('visibility did not change'),
      onSurface: (state) => locks.add(state['keyguardLocked'] as bool),
      onError: (error) => fail(error.toString()),
    );
    addTearDown(session.dispose);
    for (final locked in [true, false]) {
      events.add({
        'visible': true,
        'frameReady': true,
        'keyguardLocked': locked,
        'isHomeWallpaper': true,
        'isLockWallpaper': true,
      });
    }
    expect(locks, [true, false]);
  });

  test('live surface wins over a late query including its rotation', () async {
    final snapshot = Completer<Map>();
    final surfaces = StreamController<Map>(sync: true);
    addTearDown(surfaces.close);
    final gate = WallpaperGate()..artworkPainted();
    final rotations = <int>[];
    final session = DesktopSession.wallpaper(
      gate: gate,
      surfaces: surfaces.stream,
      current: () {
        surfaces.add({'visible': true, 'frameReady': false, 'rotation': 3});
        return snapshot.future;
      },
      onError: (e) => fail(e.toString()),
      onSurface: (event) => rotations.add(event['rotation'] as int),
      onVisibility: (_) {},
    );
    addTearDown(session.dispose);
    snapshot.complete({'visible': true, 'frameReady': true, 'rotation': 1});
    await Future<void>.delayed(Duration.zero);
    expect(rotations, [3]);
    expect(gate.update(visible: session.visible, reconnect: true), isFalse);
    session.hide();
    session.inactive();
    expect(session.visible, isFalse);
    surfaces.add({'visible': true, 'frameReady': true, 'rotation': 3});
    expect(gate.update(visible: session.visible), isTrue);
    session.dispose();
    expect(surfaces.hasListener, isFalse);
  });

  test(
    'disposing before a surface query completes ignores the reply',
    () async {
      final snapshot = Completer<Map>();
      final session = DesktopSession.wallpaper(
        gate: WallpaperGate(),
        surfaces: const Stream.empty(),
        current: () => snapshot.future,
        onSurface: (_) => fail('late event'),
        onVisibility: (_) => fail('late visibility'),
        onError: (e) => fail(e.toString()),
      );
      session.dispose();
      snapshot.complete({'visible': false});
      await Future<void>.delayed(Duration.zero);
    },
  );

  test(
    'resolve Hz on each display, ignore other sizes and reset to auto',
    () async {
      var id = 4;
      final requests = <int>[];
      const size = {'width': 1080, 'height': 2400};
      final display = DisplayPreferences(
        activeMode: () async => size,
        supportedModes: () async => [
          {...size, 'id': id, 'refreshRate': 119.88},
          {...size, 'id': 9, 'refreshRate': 90, 'width': 720},
        ],
        setPreferredMode: (mode) async => requests.add(mode),
      );
      await display.request(120);
      id = 7;
      await display.request(120);
      await expectLater(display.request(90), throwsStateError);
      expect(display.hz, 120);
      await display.request(0);
      expect(requests, [4, 7, 0]);
    },
  );
}
