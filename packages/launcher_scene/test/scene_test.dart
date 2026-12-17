import 'package:material_ui/material_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:launcher_scene/launcher_scene.dart';

void main() {
  testWidgets('shared navigation keeps role identity across home redesigns', (
    t,
  ) async {
    final log = <String>[];
    Widget surface(bool second) => MaterialApp(
      home: Scaffold(
        body: SceneShell(
          bindings: const {'chat': '10:app'},
          drawer: DrawerSpec.fromJson({'columns': 2}),
          apps: [
            SceneApp('0:app', '个人', () => log.add('personal')),
            SceneApp('10:app', '工作', () => log.add('work'), aliases: ['WX']),
          ],
          home: (context, actions) => Align(
            alignment: second ? Alignment.bottomLeft : Alignment.center,
            child: TextButton(
              onPressed: () => actions.launch('chat'),
              child: Text(second ? '拨杆' : '声部'),
            ),
          ),
        ),
      ),
    );
    for (final second in [false, true]) {
      await t.pumpWidget(surface(second));
      await t.tap(find.byType(TextButton));
      await t.pumpAndSettle();
      await t.dragFrom(const Offset(250, 450), const Offset(0, -240));
      await t.pumpAndSettle();
      expect(find.text('个人'), findsOneWidget);
      expect(t.testTextInput.isVisible, false);
      await t.binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(find.byType(TextField), findsNothing);
      await t.dragFrom(const Offset(200, 140), const Offset(0, 245));
      await t.pumpAndSettle();
      expect(t.testTextInput.isVisible, true);
      await t.enterText(find.byType(TextField), 'wx');
      await t.pumpAndSettle();
      expect(find.text('个人'), findsNothing);
      await t.tap(find.text('工作'));
      await t.pumpAndSettle();
      expect(find.byType(TextField), findsNothing);
    }
    expect(log, List.filled(4, 'work'));
  });
  testWidgets('missing role opens search and a cancelled swipe returns home', (
    t,
  ) async {
    await t.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SceneShell(
            apps: const [],
            bindings: const {},
            home: (c, a) => TextButton(
              onPressed: () => a.launch('unknown'),
              child: const Text('unassigned'),
            ),
          ),
        ),
      ),
    );
    final gesture = await t.startGesture(const Offset(100, 300));
    await gesture.moveBy(const Offset(0, -125));
    await gesture.cancel();
    await t.pumpAndSettle();
    expect(find.byType(TextField), findsNothing);
    await t.tap(find.text('unassigned'));
    await t.pumpAndSettle();
    expect(find.text('没有匹配的应用'), findsOneWidget);
  });
}
