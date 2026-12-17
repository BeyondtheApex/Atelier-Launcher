import 'package:flutter/widgets.dart';
import 'package:launcher_sdk/launcher_sdk.dart';

import 'l10n/app_localizations.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  LauncherMetrics.startFrameTimings();
  runApp(WidgetsApp(
    color: const Color(0xff172721),
    localizationsDelegates: AppLocalizations.localizationsDelegates,
    supportedLocales: AppLocalizations.supportedLocales,
    builder: (context, _) => const Greeting(),
  ));
}

class Greeting extends StatelessWidget {
  const Greeting({super.key});

  @override
  Widget build(BuildContext context) =>
      Center(child: Text(AppLocalizations.of(context)!.greeting));
}
