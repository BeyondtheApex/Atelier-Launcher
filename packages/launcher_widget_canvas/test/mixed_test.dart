import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:launcher_widget_canvas/launcher_widget_canvas.dart';

void main() {
  testWidgets(
    'local only, management, cross-column resize and fixed canvas scaling',
    (tester) async {
      final key = GlobalKey<SystemWidgetCanvasState>();
      const channel = MethodChannel('dev.flutterlauncher/host');
      final messenger = tester.binding.defaultBinaryMessenger;
      final storage = <String, Object?>{};
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'storage.read')
          return {'revision': 1, 'values': storage};
        if (call.method == 'storage.writeBatch') {
          storage.addAll(Map<String, Object?>.from(call.arguments['values']));
          return 2;
        }
        throw StateError(call.method);
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      Widget host(Size area) => MaterialApp(
        home: Scaffold(
          body: Align(
            alignment: Alignment.topLeft,
            child: SystemWidgetCanvas(
              key: key,
              area: area,
              systemWidgets: false,
              widgets: [
                CanvasWidget(
                  id: 'first',
                  label: 'Local',
                  size: const Size(300, 100),
                  initiallyVisible: true,
                  builder: (context, index, editing) =>
                      const SizedBox(height: 100),
                ),
                CanvasWidget(
                  id: 'second',
                  label: 'Local two',
                  size: const Size(200, 100),
                  builder: (context, index, editing) =>
                      const SizedBox(height: 100),
                ),
              ],
            ),
          ),
        ),
      );
      await tester.pumpWidget(host(const Size(400, 400)));
      await tester.pumpAndSettle();
      final state = key.currentState!;
      state.manage();
      await tester.pumpAndSettle();
      await tester.tap(find.text('Local'));
      await tester.pumpAndSettle();
      expect(state.selected, 'local:first');
      await tester.tap(find.byTooltip('Add widget'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Local two'));
      await tester.pumpAndSettle();
      await state.save();
      await tester.pumpAndSettle();
      await state.refresh();
      await tester.pumpWidget(host(const Size(600, 200)));
      await tester.pumpAndSettle();
      expect(
        tester.getRect(find.byKey(const ValueKey('local:first'))),
        const Rect.fromLTWH(200, 0, 150, 50),
      );
      expect(
        tester.getRect(find.byKey(const ValueKey('local:second'))),
        const Rect.fromLTWH(200, 50, 100, 50),
      );
    },
  );

  test('insert a system widget between cards, then put it back, without double shifting', () {
    const g = CanvasGeometry(Size(350, 350));
    const layout = {
      'calendar': Rect.fromLTWH(0, 0, 350, 100),
      'battery': Rect.fromLTWH(0, 100, 350, 110),
      'native': Rect.fromLTWH(75, 210, 200, 60),
    };
    final inserted = g.insertRow(layout, 'native', 'calendar', below: true);
    expect(inserted['native']!.top, 100);
    expect(inserted['battery']!.top, 160);
    expect(expandedLayout(inserted, {'calendar': 170})['native']!.top, 170);
    expect(g.insertRow(inserted, 'native', 'battery', below: true), layout);
    expect(g.insertRow(layout, 'native', 'battery', below: false), inserted);
  });
  test('small optical crops survive translation, alignment and reload', () {
    const g = CanvasGeometry(Size(350, 350));
    const rect = Rect.fromLTWH(10, 12, 95, 32);
    expect(
      g.drag(rect, const Offset(10, 5), neighbors: []).rect.size,
      rect.size,
    );
    expect(g.alignTo(rect, Offset.zero & g.size, 'center').size, rect.size);
    final restored = g.decode(g.encode(rect), minimum: 1)!;
    expect((restored.topLeft - rect.topLeft).distance, lessThan(.000001));
    expect(
      (restored.bottomRight - rect.bottomRight).distance,
      lessThan(.000001),
    );
  });

  test('guide density, odd-sized center and non-grid midline', () {
    for (final (width, cols) in [
      (300.0, 16),
      (299.9, 8),
      (150.0, 8),
      (149.0, 4),
    ]) {
      final g = CanvasGeometry(
        Size(width, 375),
        columns: CanvasGeometry.columnsFor(width, 400),
      );
      expect(g.columns, cols);
      final r = g.drag(
        const Rect.fromLTWH(0, 0, 65, 57),
        Offset(width / 2 - 34, 157),
        neighbors: [],
      );
      expect(r.rect.center, Offset(width / 2, 187.5));
      final corner = g.drag(
        const Rect.fromLTWH(0, 0, 65, 57),
        Offset(width * .75 - 66, 2 * g.cell + width - 57 - 1),
        corner: const Offset(65, 57),
        neighbors: [],
      );
      expect(corner.rect.right, width * .75);
      expect(corner.rect.bottom, width + 2 * g.cell);
    }
  });

  test('dynamic heights propagate through spanning rows without moving independent columns', () {
    const base = {
      'left': Rect.fromLTWH(0, 0, 150, 90),
      'right': Rect.fromLTWH(150, 0, 150, 100),
      'other': Rect.fromLTWH(150, 100, 150, 60),
      'wide': Rect.fromLTWH(0, 170, 300, 75),
      'below': Rect.fromLTWH(0, 250, 70, 50),
    };
    final grown = expandedLayout(base, {'left': 240, 'wide': 105});
    expect(grown['other'], base['other']);
    expect(grown['wide']!.top, 320);
    expect(grown['below']!.top, 430);
    expect(expandedLayout(base, {}), base);
  });

  test('visible center stays fixed as asymmetric texture padding changes', () {
    const box = Rect.fromLTWH(33, 55, 150, 84);
    for (final crop in [
      const Rect.fromLTRB(.1, .2, .9, .95),
      const Rect.fromLTRB(.25, .05, .97, .8),
    ]) {
      final frame = widgetTextureRect(box, crop);
      final restored = visibleWidgetRect(frame, crop);
      expect((restored.center - box.center).distance, lessThan(.0001));
      expect(restored.width, closeTo(box.width, .001));
    }
  });

  testWidgets(
    'legacy migration, expand and restore, local add, cancel, align, save and reload at new width',
    (tester) async {
      final messenger = tester.binding.defaultBinaryMessenger;
      const channel = MethodChannel('dev.flutterlauncher/host');
      const watch = MethodChannel('dev.flutterlauncher/widgets.watch');
      Map<String, Object?> storage = {
        'widgetCanvas.v1': jsonEncode({
          '_manualPages': true,
          'clock': {
            'page': 0,
            'rect': [.25, 0, .5, .5],
          },
        }),
      };
      final calls = <String>[];
      messenger.setMockMethodCallHandler(watch, (_) async => null);
      messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call.method);
        switch (call.method) {
          case 'widgets.list':
            return [
              {
                'provider': 'app',
                'label': 'Clock',
                'handle': 'clock',
                'user': 0,
                'height': 100,
              },
            ];
          case 'widgets.providers':
            return [];
          case 'storage.read':
            return {'revision': 0, 'values': storage};
          case 'storage.writeBatch':
            storage = Map<String, Object?>.from(call.arguments['values']);
            return 1;
          default:
            throw StateError(call.method);
        }
      });
      final key = GlobalKey<SystemWidgetCanvasState>();
      final height = ValueNotifier(100.0);
      Widget app(double width) => MaterialApp(
        locale: const Locale('zh'),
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
                area: Size(width, 320),
                growVertically: true,
                widgets: [
                  CanvasWidget(
                    id: 'card',
                    label: '日历',
                    initiallyVisible: true,
                    expandable: true,
                    size: const Size(320, 100),
                    builder: (c, i, editing) => ValueListenableBuilder(
                      valueListenable: height,
                      builder: (c, h, _) => SizedBox(height: h),
                    ),
                  ),
                  CanvasWidget(
                    id: 'local2',
                    label: '电池',
                    size: const Size(80, 60),
                    builder: (c, i, editing) => const SizedBox(height: 60),
                  ),
                ],
              ),
            ),
          ),
        ),
      );
      await tester.pumpWidget(app(320));
      await tester.pumpAndSettle();
      Rect box(String id) => tester.getRect(find.byKey(ValueKey(id)));
      expect(box('clock'), const Rect.fromLTWH(80, 100, 160, 160));
      height.value = 180;
      await tester.pumpAndSettle();
      expect(box('clock').top, 180);
      height.value = 100;
      await tester.pumpAndSettle();
      expect(box('clock').top, 100);
      final state = key.currentState!;
      state.choose();
      await tester.pumpAndSettle();
      await tester.tap(find.text('桌面').first);
      await tester.pumpAndSettle();
      await tester.tap(find.text('电池'));
      await tester.pumpAndSettle();
      expect(state.selected, 'local:local2');
      await state.cancel();
      await tester.pumpAndSettle();
      expect(calls, isNot(contains('widgets.release')));
      await tester.longPressAt(const Offset(130, 152));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('对齐和尺寸'));
      await tester.pumpAndSettle();
      expect(find.text('容器'), findsOneWidget);
      await tester.tap(find.text('容器'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('日历').last);
      await tester.pumpAndSettle();
      await tester.tap(find.text('插到上方'));
      await tester.pumpAndSettle();
      expect(box('clock').top, 0);
      expect(box('local:card').top, 160);
      await state.cancel();
      await tester.pumpAndSettle();
      expect(box('clock').top, 100);
      await tester.longPressAt(const Offset(130, 152));
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('对齐和尺寸'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('左对齐'));
      await tester.pumpAndSettle();
      expect(state.draft!.left, 0);
      await state.save();
      await tester.pumpAndSettle();
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpWidget(app(160));
      await tester.pumpAndSettle();
      expect(box('clock'), const Rect.fromLTWH(0, 50, 80, 80));
      expect(box('local:card').size, const Size(160, 50));
      expect(key.currentState!.items.length, 2);
      await SystemWidgetCanvas.resetWidgets();
      final reset = jsonDecode(storage['widgetCanvas.v1'] as String);
      expect(reset['clock']['rect'][1], 0);
      expect(reset.containsKey('local:card'), false);
      await tester.pumpWidget(const SizedBox.shrink());
      messenger.setMockMethodCallHandler(channel, null);
      messenger.setMockMethodCallHandler(watch, null);
    },
  );
}
