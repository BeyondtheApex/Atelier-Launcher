import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:launcher_widget_canvas/launcher_widget_canvas.dart';

void main() {
  test(
    'outside grip snaps facing edges and shows both equal gaps in either axis',
    () {
      final snaps = EdgeSnaps([
        const Rect.fromLTWH(20, 20, 60, 50),
        const Rect.fromLTWH(20, 82, 60, 50),
        const Rect.fromLTWH(20, 152, 60, 50),
        const Rect.fromLTWH(180, 20, 60, 50),
      ]);
      expect(snaps.widths, containsAll([12.0, 20.0]));
      final split = EdgeSnaps([
        const Rect.fromLTWH(0, 0, 180, 50),
        const Rect.fromLTWH(0, 62, 70, 30),
        const Rect.fromLTWH(90, 74, 80, 40),
      ]);
      expect(split.widths, containsAll([12.0, 24.0]));
      const size = Size(350, 350);
      for (final (y, target) in [
        (203.0, 202.0),
        (213.0, 214.0),
        (223.0, 222.0),
      ]) {
        final m = snaps.move(Rect.fromLTWH(24, y, 60, 50), size);
        expect(m.rect.top, target);
        expect(m.rect.left, 20);
        if (target != 202) {
          final g = m.gaps.single;
          expect((g.a - g.b).distance, (g.c - g.d).distance);
        }
      }
      expect(
        snaps.move(const Rect.fromLTWH(109, 20, 60, 50), size).rect.right,
        168,
      );
      expect(
        snaps.move(const Rect.fromLTWH(251, 20, 60, 50), size).rect.left,
        252,
      );
      expect(
        snaps.move(const Rect.fromLTWH(120, 20, 60, 50), size).rect.right,
        180,
      );
      expect(
        centerGrip(const Rect.fromLTWH(0, 0, 120, 60)),
        const Rect.fromLTWH(30, 15, 60, 30),
      );
    },
  );

  late GlobalKey<SystemWidgetCanvasState> key;
  late ValueNotifier<double> height;
  Map<String, Object?> store = {};
  const channel = MethodChannel('dev.flutterlauncher/host');
  void setup(WidgetTester tester, Map<String, Object?> data) {
    key = GlobalKey<SystemWidgetCanvasState>();
    height = ValueNotifier(60);
    final m = tester.binding.defaultBinaryMessenger;
    store = {
      'widgetCanvas.v1': jsonEncode({
        '_mixed': true,
        '_manualPages': true,
        ...data,
      }),
    };
    m.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'storage.read')
        return {'revision': 0, 'values': store};
      if (call.method == 'storage.writeBatch') {
        store = Map<String, Object?>.from(call.arguments['values']);
        return 1;
      }
      throw StateError(call.method);
    });
    addTearDown(() => m.setMockMethodCallHandler(channel, null));
  }

  Map row(
    double x,
    double y,
    double w,
    double h, {
    String? parent,
    String? mode,
    int page = 0,
  }) => {
    'rect': [x / 400, y / 400, w / 400, h / 400],
    'page': page,
    if (parent != null) 'parent': parent,
    if (mode != null) 'overflow': mode,
  };
  Widget app({
    CanvasGesturePolicy? policy,
    CanvasPagerBuilder? pager,
    String lang = 'en',
  }) => MaterialApp(
    locale: Locale(lang),
    supportedLocales: CanvasStrings.supportedLocales,
    localizationsDelegates: [
      CanvasStrings.delegate,
      ...GlobalMaterialLocalizations.delegates,
    ],
    home: Scaffold(
      body: Align(
        alignment: Alignment.topLeft,
        child: SingleChildScrollView(
          child: SystemWidgetCanvas(
            key: key,
            area: const Size(400, 400),
            growVertically: true,
            systemWidgets: false,
            gesturePolicy: policy,
            pagerBuilder: pager,
            widgets: [
              for (final k in ['a', 'b', 'c', 'd', 'e'])
                CanvasWidget(
                  id: k,
                  label: 'Card $k',
                  size: const Size(120, 60),
                  expandable: k == 'a',
                  builder: (c, i, editing) => ValueListenableBuilder(
                    valueListenable: height,
                    builder: (c, h, _) => SizedBox(
                      height: k == 'a' && !editing ? h : 60,
                      child: ColoredBox(color: Colors.blue, child: Text(k)),
                    ),
                  ),
                ),
            ],
          ),
        ),
      ),
    ),
  );
  Rect rect(WidgetTester t, String id) => t.getRect(find.byKey(ValueKey(id)));
  const outer = 'group:outer', inner = 'group:inner';
  Map<String, Object?> nested([String mode = 'expand']) => {
    outer: row(20, 10, 300, 120, mode: 'expand'),
    inner: row(20, 10, 200, 80, parent: outer, mode: mode),
    'local:a': row(10, 20, 120, 60, parent: inner),
    'local:b': row(20, 90, 120, 30, parent: outer),
    'local:c': row(20, 130, 120, 60),
  };
  for (final mode in ['expand', 'clip', 'scale']) {
    testWidgets('nested content $mode and restore with no drift', (
      tester,
    ) async {
      setup(tester, nested(mode));
      await tester.pumpWidget(app());
      await tester.pumpAndSettle();
      expect(rect(tester, 'local:a').topLeft, const Offset(50, 40));
      height.value = 120;
      await tester.pumpAndSettle();
      final delta = mode == 'expand' ? 60 : 0;
      expect(rect(tester, inner).height, 80 + delta);
      expect(rect(tester, outer).height, 120 + delta);
      expect(rect(tester, 'local:c').top, 130 + delta);
      expect(rect(tester, 'local:b').top, 100 + delta);
      if (mode == 'scale')
        expect(rect(tester, 'local:a').width, closeTo(120 * 80 / 140, .01));
      height.value = 60;
      await tester.pumpAndSettle();
      expect(rect(tester, 'local:c').top, 130);
    });
  }
  testWidgets(
    'child pager wins, policy can yield to parent, host receives scope',
    (tester) async {
      setup(tester, {
        ...nested(),
        'local:d': row(10, 20, 120, 60, parent: inner, page: 2),
        'local:e': row(10, 0, 100, 60, page: 3),
      });
      await tester.pumpWidget(app());
      await tester.pumpAndSettle();
      final state = key.currentState!;
      await tester.dragFrom(const Offset(215, 60), const Offset(-165, 0));
      await tester.pumpAndSettle();
      expect(state.pageOf(inner), 2);
      expect(state.page, 0);
      await tester.pumpWidget(app(policy: (scope, g) => scope.depth == 0));
      await tester.pumpAndSettle();
      await tester.dragFrom(const Offset(220, 60), const Offset(-320, 0));
      await tester.pumpAndSettle();
      expect(state.page, 3);
      state.showPage(0);
      await tester.pumpAndSettle();
      final scopes = <String, int>{};
      await tester.pumpWidget(
        app(
          pager: (c, pages) {
            scopes[pages.scope.id] = pages.scope.depth;
            return pages.buildPage(pages.index);
          },
        ),
      );
      await tester.pumpAndSettle();
      expect(scopes, {'': 0, inner: 2});
    },
  );
  testWidgets(
    'tree selects parent despite coincident bounds, guide, overflow and cancel',
    (tester) async {
      setup(tester, {
        ...nested(),
        'local:a': row(0, 0, 200, 80, parent: inner),
      });
      await tester.pumpWidget(app(lang: 'zh'));
      await tester.pumpAndSettle();
      final state = key.currentState!;
      await tester.longPressAt(const Offset(110, 66));
      await tester.pumpAndSettle();
      expect(state.selected, 'local:a');
      await tester.tap(find.byTooltip('编辑规则'));
      await tester.pumpAndSettle();
      expect(find.text('移动与缩放'), findsOneWidget);
      await tester.tap(find.byIcon(Icons.close).last);
      await tester.pumpAndSettle();
      state.manage();
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('tree:group:inner')));
      await tester.pumpAndSettle();
      expect(state.selected, inner);
      await tester.tap(find.byTooltip('组件选项'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('裁剪超出部分'));
      await tester.pumpAndSettle();
      expect(state.overflowOf(inner), ContainerOverflow.clip);
      await state.cancel();
      await tester.pumpAndSettle();
      expect(state.overflowOf(inner), ContainerOverflow.expand);
    },
  );
  testWidgets(
    'dwell enters, local page edge, lift then cancel, persisted ownership',
    (tester) async {
      setup(tester, {
        outer: row(100, 100, 250, 180, mode: 'expand'),
        'local:a': row(0, 0, 120, 60),
        'local:b': row(0, 0, 120, 60, parent: outer),
      });
      await tester.pumpWidget(app());
      await tester.pumpAndSettle();
      final state = key.currentState!;
      Future<void> enter() async {
        await tester.longPressAt(const Offset(60, 30));
        await tester.pumpAndSettle();
        final drag = await tester.startGesture(const Offset(60, 30));
        await drag.moveTo(const Offset(210, 210));
        await tester.pump(const Duration(milliseconds: 300));
        expect(state.parentOf('local:a'), isNull);
        await tester.pump(const Duration(milliseconds: 300));
        expect(state.parentOf('local:a'), outer);
        await drag.moveTo(const Offset(220, 210));
        await tester.pump();
        await drag.up();
        await tester.pumpAndSettle();
      }

      await enter();
      final gesture = await tester.startGesture(rect(tester, 'local:a').center);
      await gesture.moveTo(const Offset(342, 210));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 600));
      await gesture.up();
      await tester.pumpAndSettle();
      expect(state.pageOf(outer), 1);
      expect(state.pageOf(''), 0);
      await state.action(state.current!, 'down');
      await tester.pumpAndSettle();
      expect(state.parentOf('local:a'), isNull);
      await state.cancel();
      await tester.pumpAndSettle();
      expect(rect(tester, 'local:a').topLeft, Offset.zero);
      await enter();
      await state.save();
      await tester.pumpAndSettle();
      await state.refresh();
      await tester.pumpAndSettle();
      expect(state.parentOf('local:a'), outer);
      expect(rect(tester, 'local:a').center, const Offset(225, 210));
    },
  );

  testWidgets('add nested containers via picker, then save and restore', (
    tester,
  ) async {
    setup(tester, {});
    await tester.pumpWidget(app());
    await tester.pumpAndSettle();
    final state = key.currentState!;
    Future<void> add(String name) async {
      state.choose();
      await tester.pumpAndSettle();
      await tester.tap(find.text(name).last);
      await tester.pumpAndSettle();
    }

    await add('Container');
    final one = state.selected!;
    await tester.tapAt(rect(tester, one).center);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Container').last);
    await tester.pumpAndSettle();
    final two = state.selected!;
    expect(two, isNot(one));
    await add('Card b');
    expect(state.parentOf(two), one);
    expect(state.parentOf('local:b'), two);
    await state.save();
    await tester.pumpAndSettle();
    await state.refresh();
    await tester.pumpAndSettle();
    expect(state.parentOf(two), one);
    expect(state.parentOf('local:b'), two);
  });
}
