import 'package:flutter/services.dart';
import 'package:launcher_sdk/launcher_sdk.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:launcher_widget_canvas/launcher_widget_canvas.dart';
import 'package:material_ui/material_ui.dart';

class _Signal extends ChangeNotifier {
  bool get listening => hasListeners;
  int value = 0;

  void advance() {
    value++;
    notifyListeners();
  }
}

void main() {
  testWidgets('hidden resumes defer one list and layout read until visible', (
    tester,
  ) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    const host = MethodChannel('dev.flutterlauncher/host');
    const watch = MethodChannel('dev.flutterlauncher/widgets.watch');
    final calls = <String>[];
    messenger.setMockMethodCallHandler(watch, (_) async => null);
    messenger.setMockMethodCallHandler(host, (call) async {
      calls.add(call.method);
      if (call.method == 'widgets.list') return [];
      if (call.method == 'storage.read') return {'revision': 1, 'values': {}};
      throw StateError(call.method);
    });
    addTearDown(() {
      messenger.setMockMethodCallHandler(host, null);
      messenger.setMockMethodCallHandler(watch, null);
    });
    final key = GlobalKey<SystemWidgetCanvasState>();
    Widget panel(bool visible, {bool enabled = true}) => MaterialApp(
      home: Scaffold(
        body: LauncherPanelHost(
          visible: visible,
          child: SystemWidgetCanvas(
            key: key,
            visible: enabled,
            area: const Size(300, 300),
          ),
        ),
      ),
    );
    await tester.pumpWidget(panel(false));
    await tester.pumpAndSettle();
    expect(calls, ['widgets.list', 'storage.read']);
    calls.clear();
    for (var i = 0; i < 5; i++) {
      key.currentState!.didChangeAppLifecycleState(AppLifecycleState.resumed);
      await tester.pump();
    }
    expect(calls, isEmpty);
    await tester.pumpWidget(panel(true));
    await tester.pumpAndSettle();
    expect(calls, ['widgets.list', 'storage.read']);
    calls.clear();
    await tester.pumpWidget(panel(true, enabled: false));
    key.currentState!.didChangeAppLifecycleState(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await tester.pumpWidget(panel(true));
    await tester.pumpAndSettle();
    expect(calls, ['widgets.list', 'storage.read']);
  });

  testWidgets(
    'native surface sleeps below screen and wakes without recreation',
    (tester) async {
      final messenger = tester.binding.defaultBinaryMessenger;
      const host = MethodChannel('dev.flutterlauncher/host');
      final activity = <bool>[];
      var created = 0;
      var disposed = 0;
      messenger.setMockMethodCallHandler(
        host,
        (call) async => [
          {
            'provider': 'clock',
            'user': 0,
            'label': 'Clock',
            'handle': 'clock',
            'height': 100,
            'state': 'ready',
          },
        ],
      );
      addTearDown(() => messenger.setMockMethodCallHandler(host, null));
      messenger.setMockMethodCallHandler(SystemChannels.platform_views, (
        call,
      ) async {
        if (call.method == 'create') {
          created++;
          final id = call.arguments['id'];
          final channel = MethodChannel(
            'dev.flutterlauncher/widget.bounds/$id',
          );
          messenger.setMockMethodCallHandler(channel, (call) async {
            if (call.method == 'active') activity.add(call.arguments as bool);
            return null;
          });
          addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
          return 42;
        }
        if (call.method == 'dispose') disposed++;
        return null;
      });
      addTearDown(
        () => messenger.setMockMethodCallHandler(
          SystemChannels.platform_views,
          null,
        ),
      );
      final placement = (await LauncherWidgets.list()).single;
      final native = SystemWidgetView(
        placement: placement,
        hostSize: const Size(100, 100),
      );
      Widget panel(double top, {bool visible = true}) => Directionality(
        textDirection: TextDirection.ltr,
        child: LauncherPanelHost(
          visible: visible,
          child: Stack(
            children: [Positioned(top: top, left: 10, child: native)],
          ),
        ),
      );
      await tester.pumpWidget(panel(800));
      await tester.pumpAndSettle();
      expect(activity, [false]);
      await tester.pumpWidget(panel(850));
      await tester.pumpWidget(panel(400));
      await tester.pumpWidget(panel(400, visible: false));
      await tester.pumpWidget(panel(400));
      await tester.pumpAndSettle();
      expect(activity, [false, true, false, true]);
      expect(created, 1);
      expect(disposed, 0);
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpAndSettle();
      expect(disposed, 1);
    },
  );

  testWidgets('hidden panel drops data listeners and resumes at newest value', (
    tester,
  ) async {
    final signal = _Signal();
    addTearDown(signal.dispose);
    final builds = <int>[];
    final key = GlobalKey();
    final body = PanelListenableBuilder(
      listenable: signal,
      builder: (_, _) {
        builds.add(signal.value);
        return SizedBox(key: key);
      },
    );
    Widget host(bool visible) =>
        LauncherPanelHost(visible: visible, child: body);
    await tester.pumpWidget(host(true));
    final view = key.currentContext!;
    expect(signal.listening, isTrue);
    signal.advance();
    await tester.pump();
    expect(builds.last, 1);
    await tester.pumpWidget(host(false));
    expect(signal.listening, isFalse);
    final start = builds.length;
    for (var i = 0; i < 25; i++) {
      signal.advance();
      await tester.pump();
    }
    expect(builds.length, start);
    await tester.pumpWidget(host(true));
    expect(key.currentContext, same(view));
    expect(signal.listening, isTrue);
    expect(builds.skip(start), [26]);
  });

  for (final custom in [false, true]) {
    testWidgets('retain and pause cards in ${custom ? "stack" : "PageView"}', (
      tester,
    ) async {
      final board = GlobalKey<SystemWidgetCanvasState>();
      final cards = List.generate(4, (_) => GlobalKey());
      bool ticking(int i) =>
          TickerMode.valuesOf(cards[i].currentContext!).enabled;
      Widget host({bool shown = true, bool visible = true}) => MaterialApp(
        home: Scaffold(
          body: LauncherPanelHost(
            visible: shown,
            child: SystemWidgetCanvas(
              key: board,
              visible: visible,
              systemWidgets: false,
              area: const Size(300, 300),
              pagerBuilder: custom
                  ? (_, pages) => pages.stack(
                      visible: [pages.index],
                      wrap: (_, page) => page,
                    )
                  : null,
              widgets: [
                for (int i = 0; i < cards.length; i++)
                  CanvasWidget(
                    id: 'card$i',
                    label: 'Card $i',
                    size: const Size(300, 100),
                    builder: (_, index, editing) => SizedBox(key: cards[i]),
                  ),
              ],
            ),
          ),
        ),
      );
      await tester.pumpWidget(host(shown: false));
      expect(board.currentState, isNull);
      await tester.pumpAndSettle();
      final state = board.currentState!;
      state.populate(const [], {
        '_mixed': true,
        '_manualPages': true,
        for (int i = 0; i < cards.length; i++)
          'local:card$i': {
            'page': i,
            'rect': [0, 0, 1, .33],
          },
      });
      await tester.pumpWidget(host(shown: false));
      await tester.pumpAndSettle();
      final first = cards.first.currentContext!;
      expect(ticking(0), isFalse);
      if (custom) expect(ticking(3), isFalse);
      await tester.pumpWidget(host());
      await tester.pumpAndSettle();
      expect(ticking(0), isTrue);
      state.showPage(3);
      await tester.pumpAndSettle();
      expect(cards.first.currentContext, same(first));
      expect(ticking(0), isFalse);
      expect(ticking(3), isTrue);
      state.resetPageProgress();
      await tester.pumpAndSettle();
      expect(state.page, 0);
      expect(cards.first.currentContext, same(first));
      expect(ticking(0), isTrue);
      expect(ticking(3), isFalse);
      final last = cards.last.currentContext!;
      await tester.pumpWidget(host(visible: false));
      expect(ticking(3), isFalse);
      await tester.pumpWidget(host(shown: false));
      expect(ticking(3), isFalse);
      await tester.pumpWidget(host());
      expect(cards.last.currentContext, same(last));
      expect(ticking(0), isTrue);
      expect(ticking(3), isFalse);
      state.showPage(0);
      await tester.pumpAndSettle();
      expect(cards.first.currentContext, same(first));
      expect(ticking(0), isTrue);
      tester.binding.handleMemoryPressure();
      await tester.pump();
      expect(board.currentState, same(state));
      await tester.pumpWidget(host(shown: false));
      tester.binding.handleMemoryPressure();
      await tester.pump();
      expect(board.currentState, isNull);
      await tester.pumpWidget(host());
      await tester.pumpAndSettle();
      expect(board.currentState, isNotNull);
      expect(board.currentState, isNot(same(state)));
    });
  }
}
