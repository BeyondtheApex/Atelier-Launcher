import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:launcher_widget_canvas/launcher_widget_canvas.dart';

void main() {
  const g = CanvasGeometry(Size(350, 350));
  test(
    'growing canvas appends below an occupied row and restores the full height',
    () {
      final row = [
        const Rect.fromLTWH(0, 0, 175, 175),
        const Rect.fromLTWH(175, 0, 175, 175),
      ];
      final large = g.append(const Size(350, 350), row);
      expect(large, const Rect.fromLTWH(0, 175, 350, 350));
      expect(g.decode(g.encode(large), grow: true), large);
      expect(g.append(const Size(100, 120), [...row, large]).top, 525);
    },
  );
  test('aspect lock projects before snapping and never snaps to a neighbor midpoint', () {
    const r = Rect.fromLTWH(20, 20, 100, 100);
    const others = [Rect.fromLTWH(150, 20, 80, 80)];
    Rect resize(double x, double y) => g
        .drag(
          r,
          Offset(x, y),
          corner: r.bottomRight,
          neighbors: others,
          ratio: 1,
        )
        .rect;
    expect(resize(25, 32).right, 150);
    expect(resize(68, 68).right, 188);
    expect(resize(42, -41).right, closeTo(resize(41, -42).right, 1.1));
    expect(resize(42, -41).topLeft, r.topLeft);
  });
  test('locked ratio uses the closest reachable edge and draws only matching guides', () {
    const r = Rect.fromLTWH(20, 30, 120, 60);
    final result = g.drag(
      r,
      const Offset(15.5, 7.75),
      corner: r.bottomRight,
      neighbors: [const Rect.fromLTWH(156, 95, 50, 50)],
      ratio: 2,
    );
    expect(result.rect, const Rect.fromLTWH(20, 30, 136, 68));
    expect(result.x, 156);
    expect(result.y, isNull);
  });
  test('nearer visible grid line wins over an off-grid neighbor during locked resize', () {
    const rect = Rect.fromLTWH(20, 30, 120, 60);
    final result = g.drag(
      rect,
      const Offset(14, 7),
      corner: rect.bottomRight,
      neighbors: [const Rect.fromLTWH(156, 95, 50, 50)],
      ratio: 2,
    );
    expect(result.x, 7 * g.cell);
    expect(result.y, isNull);
    expect(result.rect.topLeft, rect.topLeft);
    expect(result.rect.width / result.rect.height, 2);
  });

  test('every reachable row and column snaps as a page grows', () {
    for (final height in [350.0, 631.0, 1721.0]) {
      final board = CanvasGeometry(Size(350, height));
      expect(board.cell, g.cell);
      const r = Rect.fromLTWH(0, 0, 90, 90);
      for (int i = 3; i * g.cell < height; i++) {
        final y = i * g.cell;
        final x = (3 + i % 14) * g.cell;
        final resize = board.drag(
          r,
          Offset(x - 92, y - 92),
          corner: r.bottomRight,
          neighbors: [],
        );
        expect(resize.rect.bottomRight, Offset(x, y));
        expect(resize.x, x);
        expect(resize.y, y);
        if (x + 1.5 * g.cell <= 350 && y + 1.5 * g.cell <= height) {
          final move = board.drag(
            Rect.fromLTWH(0, 0, 3 * g.cell, 3 * g.cell),
            Offset(x - 1.5 * g.cell - 2, y - 1.5 * g.cell - 2),
            neighbors: [],
          );
          expect(move.rect.center, Offset(x, y));
          expect(move.x, x);
          expect(move.y, y);
        }
        final free = board.drag(
          r,
          Offset(x - 92, y - 92),
          corner: r.bottomRight,
          neighbors: [],
          snap: 0,
        );
        expect(free.rect.bottomRight, Offset(x - 2, y - 2));
        expect(free.x, isNull);
        expect(free.y, isNull);
      }
    }
  });

  test('each moving corner snaps to both axes without changing its anchor', () {
    const r = Rect.fromLTRB(65, 66, 240, 241);
    for (final (corner, anchor) in [
      (r.topLeft, r.bottomRight),
      (r.topRight, r.bottomLeft),
      (r.bottomRight, r.topLeft),
      (r.bottomLeft, r.topRight),
    ]) {
      final target = Offset(
        (corner.dx < anchor.dx ? 2 : 13) * g.cell,
        (corner.dy < anchor.dy ? 4 : 12) * g.cell,
      );
      final result = g.drag(
        r,
        target - corner + const Offset(2, -3),
        corner: corner,
        neighbors: [],
      );
      expect(result.rect, Rect.fromPoints(target, anchor));
      expect(result.x, target.dx);
      expect(result.y, target.dy);
    }
  });
  test('places in remaining space and signals overflow', () {
    final occupied = <Rect>[];
    for (var i = 0; i < 4; i++) {
      final r = g.place(const Size(175, 175), occupied)!;
      expect(occupied.any(r.overlaps), false);
      occupied.add(r);
    }
    expect(g.place(const Size(48, 48), occupied), isNull);
  });
  test('snap to neighbor is optional and fits when parent changes size', () {
    const rect = Rect.fromLTWH(45, 35, 80, 90);
    const edges = [Rect.fromLTWH(124, 100, 72, 55)];
    final a = g.drag(rect, const Offset(74, 24), neighbors: edges);
    expect(a.rect.center.dx, 160);
    expect(a.x, 160);
    final b = g.drag(rect, const Offset(74, 24), neighbors: edges, snap: 0);
    expect(b.rect.right, 199);
    expect(b.x, isNull);
    const other = CanvasGeometry(Size(700, 700));
    expect(other.decode(g.encode(b.rect))!.right, 398);
    expect(g.decode([0, 0, -1, 1]), isNull);
  });
  test('all resize corners respect bounds and preserve locked ratio', () {
    const r = Rect.fromLTWH(66, 80, 150, 100);
    for (final p in [r.topLeft, r.topRight, r.bottomLeft, r.bottomRight]) {
      for (final delta in [const Offset(-800, -700), const Offset(800, 700)]) {
        final v = g.drag(r, delta, corner: p, neighbors: [], ratio: 1.5).rect;
        expect(v.width / v.height, closeTo(1.5, .001));
        expect(v.intersect(Offset.zero & g.size), v);
        expect(v.shortestSide, greaterThanOrEqualTo(48));
      }
    }
  });
  testWidgets('drag owns the pointer inside a scrolling parent', (
    tester,
  ) async {
    Rect r = const Rect.fromLTWH(40, 40, 100, 100);
    int releases = 0;
    final scroll = ScrollController();
    await tester.pumpWidget(
      Directionality(
        textDirection: TextDirection.ltr,
        child: ListView(
          controller: scroll,
          children: [
            Align(
              alignment: Alignment.topLeft,
              child: SizedBox.square(
                dimension: 350,
                child: StatefulBuilder(
                  builder: (context, setState) => WidgetSelection(
                    rect: r,
                    neighbors: [],
                    onSelect: (_) => null,
                    onChanged: (v) => setState(() => r = v),
                    onEnd: () => releases++,
                  ),
                ),
              ),
            ),
            const SizedBox(height: 1000),
          ],
        ),
      ),
    );
    await tester.dragFrom(const Offset(90, 90), const Offset(0, -70));
    await tester.pumpAndSettle();
    expect(r.top, 0);
    expect(scroll.offset, 0);
    expect(releases, 1);
    await tester.dragFrom(const Offset(140, 100), const Offset(60, 65));
    await tester.pumpAndSettle();
    expect(r.width, greaterThan(140));
    expect(releases, 2);
    await tester.dragFrom(const Offset(300, 190), const Offset(0, -95));
    await tester.pumpAndSettle();
    expect(scroll.offset, greaterThan(0));
    expect(releases, 2);
    scroll.dispose();
  });

  testWidgets(
    'one edit session switches by touch and saves or cancels all changes',
    (tester) async {
      final key = GlobalKey<SystemWidgetCanvasState>();
      const channel = MethodChannel('dev.flutterlauncher/host');
      const watch = MethodChannel('dev.flutterlauncher/widgets.watch');
      final messenger = tester.binding.defaultBinaryMessenger;
      final storage = <String, Object?>{};
      int saves = 0;
      messenger.setMockMethodCallHandler(watch, (_) async => null);
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'widgets.list':
            return [
              for (final id in ['a', 'b'])
                {
                  'provider': id,
                  'label': id,
                  'handle': id,
                  'user': 0,
                  'height': 100,
                  'targetCellWidth': 2,
                  'targetCellHeight': 2,
                },
            ];
          case 'storage.read':
            return {'revision': saves, 'values': storage};
          case 'storage.writeBatch':
            storage.addAll(Map<String, Object?>.from(call.arguments['values']));
            return ++saves;
          default:
            throw StateError(call.method);
        }
      });
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: Align(
              alignment: Alignment.topLeft,
              child: SizedBox(
                width: 350,
                child: SystemWidgetCanvas(
                  key: key,
                  area: g.size,
                  displayWidth: 700,
                ),
              ),
            ),
          ),
        ),
      );
      final state = key.currentState!;
      await state.refresh();
      await tester.pumpAndSettle();
      const a = Offset(90, 100), b = Offset(250, 100);
      Future<void> editBoth() async {
        await tester.longPressAt(a);
        await tester.pumpAndSettle();
        expect(state.selected, 'a');
        await tester.dragFrom(a, const Offset(0, 44));
        await tester.pumpAndSettle();
        await tester.dragFrom(b, const Offset(0, 66));
        await tester.pumpAndSettle();
        expect(state.selected, 'b');
        expect(state.draft!.top, 3 * g.cell);
        await tester.tapAt(a);
        await tester.pumpAndSettle();
        expect(state.selected, 'a');
        expect(state.draft!.top, 2 * g.cell);
        await state.refresh();
        await tester.pumpAndSettle();
        expect(state.occupied(0, except: 'a').single.top, 3 * g.cell);
      }

      await editBoth();
      await state.cancel();
      await tester.pumpAndSettle();
      expect(state.occupied(0).map((r) => r.top), [0, 0]);
      expect(saves, 0);
      await editBoth();
      await state.save();
      await tester.pumpAndSettle();
      expect(saves, 1);
      expect(
        jsonDecode(storage['widgetCanvas.v1'] as String).keys,
        containsAll(['a', 'b']),
      );
      await state.refresh();
      await tester.pumpAndSettle();
      expect(state.occupied(0).map((r) => r.top), [2 * g.cell, 3 * g.cell]);
      expect(state.editing, false);
      await tester.pumpWidget(const SizedBox.shrink());
      messenger.setMockMethodCallHandler(watch, null);
      messenger.setMockMethodCallHandler(channel, null);
    },
  );

  test(
    'explicit alignment keeps every axis exact and locks fixed proportions',
    () {
      const r = Rect.fromLTWH(23, 41, 100, 80),
          ref = Rect.fromLTWH(150, 133, 140, 95);
      expect(g.alignTo(r, ref, 'top').top, ref.top);
      expect(g.alignTo(r, ref, 'bottom').bottom, ref.bottom);
      expect(g.alignTo(r, ref, 'left').left, ref.left);
      expect(g.alignTo(r, ref, 'right').right, ref.right);
      expect(g.alignTo(r, ref, 'center').center.dx, ref.center.dx);
      expect(g.alignTo(r, ref, 'middle').center.dy, ref.center.dy);
      expect(g.alignTo(r, ref, 'size').size, ref.size);
      expect(
        g.alignTo(r, ref, 'width', lockAspect: true).size,
        const Size(140, 112),
      );
      expect(g.alignTo(r, ref, 'height').size, const Size(100, 95));
    },
  );

  test('tiny movement does not dislodge a snapped edge', () {
    const r = Rect.fromLTWH(0, 0, 175, 175);
    for (final d in [4.9, 5.1, 6.0, 4.8]) {
      final next = g.drag(
        r,
        Offset(d, d),
        corner: r.bottomRight,
        neighbors: [],
        heldX: 175,
        heldY: 175,
      );
      expect(next.rect, r);
    }
    expect(
      g
          .drag(r, const Offset(9, 9), neighbors: [], heldX: 0, heldY: 0)
          .rect
          .left,
      9,
    );
  });

  testWidgets(
    'pager paints both pages mid-drag and yields horizontal gestures to parent when disabled',
    (tester) async {
      final key = GlobalKey<SystemWidgetCanvasState>();
      final messenger = tester.binding.defaultBinaryMessenger;
      const channel = MethodChannel('dev.flutterlauncher/host');
      const watch = MethodChannel('dev.flutterlauncher/widgets.watch');
      final released = <String>[];
      final changes = <bool>[];
      int added = 0, parentDrags = 0;
      Map<String, Object> item(String id) => {
        'label': id,
        'provider': id,
        'user': 0,
        'height': 120,
        'handle': id,
        'targetCellWidth': 1,
        'targetCellHeight': 1,
      };
      messenger.setMockMethodCallHandler(watch, (_) async => null);
      messenger.setMockMethodCallHandler(channel, (call) async {
        switch (call.method) {
          case 'widgets.list':
            return [item('a'), item('b')];
          case 'storage.read':
            return {
              'revision': 1,
              'values': {
                'widgetCanvas.v1': jsonEncode({
                  '_manualPages': true,
                  'a': {
                    'page': 0,
                    'rect': [0, 0, 1, 1],
                  },
                  'b': {
                    'page': 3,
                    'rect': [0, 0, 1, 0.5],
                  },
                }),
              },
            };
          case 'widgets.providers':
            return [item('Clock')];
          case 'widgets.bind':
            return item('new${++added}');
          case 'widgets.release':
            released.add(call.arguments['handle']);
            return null;
          default:
            throw StateError(call.method);
        }
      });
      Widget host(bool swipe) => MaterialApp(
        home: Scaffold(
          body: GestureDetector(
            onHorizontalDragUpdate: (_) => parentDrags++,
            child: Align(
              alignment: Alignment.topLeft,
              child: SizedBox(
                width: 350,
                child: SystemWidgetCanvas(
                  key: key,
                  area: g.size,
                  growVertically: true,
                  allowPageSwipe: swipe,
                  allowEdgePaging: false,
                  onEditingChanged: changes.add,
                ),
              ),
            ),
          ),
        ),
      );
      await tester.pumpWidget(host(true));
      final state = key.currentState!;
      await state.refresh();
      await tester.pumpAndSettle();
      final gesture = await tester.startGesture(const Offset(300, 100));
      await gesture.moveBy(const Offset(-30, 0));
      await tester.pump();
      await gesture.moveBy(const Offset(-130, 0));
      await tester.pump();
      final left = tester.getRect(find.byKey(const ValueKey('a')));
      final right = tester.getRect(find.byKey(const ValueKey('b')));
      expect(left.right, inExclusiveRange(0, 350));
      expect(right.left, closeTo(left.right, .01));
      expect(right.top, left.top);
      await gesture.moveBy(const Offset(-110, 0));
      await gesture.up();
      await tester.pumpAndSettle();
      expect(state.page, 3);
      expect(parentDrags, 0);
      expect(tester.getSize(find.byType(PageView)).height, 350);
      await tester.pumpWidget(host(false));
      await tester.pumpAndSettle();
      await tester.dragFrom(const Offset(80, 90), const Offset(240, 0));
      await tester.pumpAndSettle();
      expect(parentDrags, greaterThan(0));
      expect(state.page, 3);
      state.showPage(0);
      await tester.pumpAndSettle();
      expect(state.page, 0);
      await tester.longPressAt(const Offset(100, 100));
      await tester.pumpAndSettle();
      expect(state.selected, 'a');
      for (int i = 0; i < 2; i++) {
        await tester.tap(find.byIcon(Icons.add));
        await tester.pumpAndSettle();
        await tester.tap(find.text('Clock').first);
        await tester.pumpAndSettle();
        expect(state.selected, 'new${i + 1}');
      }
      expect(state.items.length, 4);
      await state.cancel();
      await tester.pumpAndSettle();
      expect(state.items.length, 2);
      expect(changes, [true, false]);
      expect(released, ['new1', 'new2']);
      await tester.pumpWidget(const SizedBox.shrink());
      messenger.setMockMethodCallHandler(channel, null);
      messenger.setMockMethodCallHandler(watch, null);
    },
  );

  testWidgets('caller can replace gestures or just style the default pager', (
    tester,
  ) async {
    final key = GlobalKey<SystemWidgetCanvasState>();
    final messenger = tester.binding.defaultBinaryMessenger;
    const channel = MethodChannel('dev.flutterlauncher/host');
    const watch = MethodChannel('dev.flutterlauncher/widgets.watch');
    messenger.setMockMethodCallHandler(watch, (_) async => null);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'widgets.list')
        return [
          for (final id in ['a', 'b', 'c'])
            {
              'provider': id,
              'handle': id,
              'user': 0,
              'label': id,
              'height': 90,
            },
        ];
      return {
        'revision': 1,
        'values': {
          'widgetCanvas.v1': jsonEncode({
            '_manualPages': true,
            for (final (i, id) in ['a', 'b', 'c'].indexed)
              id: {
                'page': i * 3,
                'rect': [0, 0, 1, 1],
              },
          }),
        },
      };
    });
    final selected = <int>[];
    final distances = <double>[];
    Widget host({CanvasPagerBuilder? pager, bool enabled = true}) =>
        MaterialApp(
          home: Scaffold(
            body: Align(
              alignment: Alignment.topLeft,
              child: SizedBox(
                width: 350,
                child: SystemWidgetCanvas(
                  key: key,
                  area: g.size,
                  onPageChanged: selected.add,
                  allowPageSwipe: enabled,
                  pagerBuilder: pager,
                  pageAxis: Axis.vertical,
                  reversePages: true,
                  pageTransitionBuilder: (_, distance, child) {
                    distances.add(distance);
                    return Opacity(
                      opacity: 1 - distance.abs().clamp(0.0, 1.0),
                      child: child,
                    );
                  },
                ),
              ),
            ),
          ),
        );
    Widget custom(BuildContext context, CanvasPages pages) {
      expect(pages.size, g.size);
      expect(pages.count, 3);
      return GestureDetector(
        onDoubleTap: pages.enabled
            ? () => pages.select((pages.index + 1) % pages.count)
            : null,
        child: pages.buildPage(pages.index),
      );
    }

    await tester.pumpWidget(host(pager: custom));
    final state = key.currentState!;
    await state.refresh();
    await tester.pumpAndSettle();
    expect(find.byType(PageView), findsNothing);
    expect(distances, isEmpty);
    await tester.tapAt(const Offset(150, 150));
    await tester.pump(const Duration(milliseconds: 90));
    await tester.tapAt(const Offset(150, 150));
    await tester.pumpAndSettle();
    expect(selected, [1]);
    expect(state.page, 3);
    expect(find.byKey(const ValueKey('b')), findsOneWidget);
    await tester.pumpWidget(host());
    await tester.pumpAndSettle();
    expect(tester.widget<PageView>(find.byType(PageView)).reverse, isTrue);
    final gesture = await tester.startGesture(const Offset(140, 55));
    await gesture.moveBy(const Offset(0, 30));
    await tester.pump();
    await gesture.moveBy(const Offset(0, 130));
    await tester.pump();
    expect(distances.any((value) => value > 0 && value < 1), isTrue);
    expect(distances.any((value) => value < 0 && value > -1), isTrue);
    await gesture.moveBy(const Offset(0, 110));
    await gesture.up();
    await tester.pumpAndSettle();
    expect(selected, [1, 2]);
    await tester.pumpWidget(host(pager: custom));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('c')), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(watch, null);
  });
}
