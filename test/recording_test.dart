import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';
import 'package:launcher_sdk/launcher_sdk.dart';
import 'package:launcher_sdk/src/launcher_automation.dart'
    show LauncherAutomation;
import 'package:search_home/app_directory.dart';
import 'package:search_home/folio/home.dart';
import 'package:search_home/folio/motion.dart';

void check(bool condition, String message) {
  if (!condition) throw StateError(message);
}

// Run with flutter_tester and the bundled Flutter assets.
Future<void> main() async {
  try {
    await verify();
    print('Folio recording passed');
    exit(0);
  } catch (error, stack) {
    print('$error\n$stack');
    exit(1);
  }
}

Future<void> verify() async {
  final binding = WidgetsFlutterBinding.ensureInitialized();
  debugDefaultTargetPlatformOverride = TargetPlatform.windows;
  var cancelled = 0;
  runApp(
    Directionality(
      textDirection: TextDirection.ltr,
      child: Center(
        child: SizedBox(
          width: 280,
          height: 560,
          child: Listener(
            onPointerCancel: (_) => cancelled++,
            child: const RepaintBoundary(
              key: ValueKey('folio'),
              child: MediaQuery(
                data: MediaQueryData(size: Size(280, 560)),
                child: AppDirectory(child: FolioHome()),
              ),
            ),
          ),
        ),
      ),
    ),
  );
  await binding.endOfFrame;
  await Future<void>.delayed(const Duration(milliseconds: 300));
  Motion? motion;
  void find(Element element) {
    if (element is StatefulElement &&
        element.state.runtimeType.toString() == '_HomeState') {
      motion = (element.state as dynamic).m as Motion;
    } else {
      element.visitChildren(find);
    }
  }

  find(binding.rootElement!);
  final m = motion!;
  final automation = LauncherAutomation();
  final view = binding.renderViews.single.flutterView;
  final size = view.physicalSize / view.devicePixelRatio;
  final begin = binding.platformDispatcher.onBeginFrame;
  final draw = binding.platformDispatcher.onDrawFrame;
  Future<void> touch(String phase, double y) async {
    final result = await automation.execute({
      'action': '_touch',
      'phase': phase,
      'x': .5,
      'y': .5 + y / size.height,
    }, () => false);
    check(result['dispatched'] == phase, '$result');
  }

  final output = Platform.environment['FOLIO_FRAMES'];
  for (var i = 0; i < 90; ++i) {
    final us = i * 1000000 ~/ 60;
    final ns = 1000000000000 + us * 1000;
    await automation.render({
      'prepare': true,
      'frame': i,
      'timeUs': us,
      'clockNs': ns,
      'recording': 'test',
    });
    if (i == 19) await Future<void>.delayed(const Duration(milliseconds: 450));
    check(LayerClock.nowNs() == ns, 'Clock drift');
    if (i == 5) await touch('down', 100);
    if (i > 5 && i <= 17)
      await touch(i == 17 ? 'up' : 'move', 100 - (i - 5) * 8.0);
    if (i == 23) await touch('down', 0);
    if (i > 23 && i <= 35)
      await touch(i == 35 ? 'up' : 'move', (i - 23) * 10.0);
    final bytes = await automation.render({
      'recording': 'test',
      'redraw': (i >= 5 && i <= 17) || (i >= 23 && i <= 35),
      'element': {'key': 'folio'},
      'scale': output == null ? .2 : 1.0,
    });
    if (output != null) File('$output/$i.png').writeAsBytesSync(bytes);
    check(m.now == ns ~/ 1000, 'Folio drifted at frame $i');
    if (i == 24) check(m.running && m.position < 1, 'already settled');
    if (i == 20)
      check(
        m.running && m.position > 0 && m.position < 1,
        'transition skipped',
      );
    if (i == 30)
      check(
        !m.running && m.position > 0 && m.position < 1,
        'drag did not take over',
      );
  }
  check(m.page == PageId.home && !m.running, 'return did not settle');
  await touch('down', 10);
  await automation.render({'resume': true, 'recording': 'test'});
  check(
    cancelled == 1 && LauncherAutomation.layerTimeNs == null,
    'resume did not cancel',
  );
  check(
    binding.platformDispatcher.onBeginFrame == begin &&
        binding.platformDispatcher.onDrawFrame == draw,
    'callbacks not restored',
  );
  await binding.endOfFrame.timeout(const Duration(seconds: 2));
}
