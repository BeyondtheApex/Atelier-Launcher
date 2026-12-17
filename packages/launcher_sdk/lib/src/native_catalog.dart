import '../launcher_sdk.dart' show LauncherHost;

/// Packages and native bindings shipped with the installed launcher.
class LauncherNativeCatalog {
  static Future<List<Map>> list() async =>
      (await LauncherHost.invoke<List>('nativeCatalog.list'))!.cast<Map>();

  static Future<Map> inspect(String name) async =>
      (await LauncherHost.invoke<Map>('nativeCatalog.inspect', {
        'name': name,
      }))!;

  static Future<Map> check() async =>
      (await LauncherHost.invoke<Map>('nativeCatalog.check'))!;
}

/// Display preferences apply to the window hosting this engine.
class LauncherDisplay {
  static Future<Map> activeMode() async =>
      (await LauncherHost.invoke<Map>('display.activeMode'))!;

  static Future<List<Map>> supportedModes() async =>
      (await LauncherHost.invoke<List>('display.supportedModes'))!.cast<Map>();

  static Future<Map> preferredMode() async =>
      (await LauncherHost.invoke<Map>('display.preferredMode'))!;

  static Future<void> setPreferredMode(int mode) =>
      LauncherHost.invoke<void>('display.setPreferredMode', {'mode': mode});
}
