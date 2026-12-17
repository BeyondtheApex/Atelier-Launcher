import '../launcher_sdk.dart' show LauncherAgent, LauncherHost;

class LauncherProjects {
  /// Android asks the user to select and confirm the project to remove.
  static Future<String> remove() async =>
      (await LauncherHost.invoke<Map>('projects.remove'))!['id'] as String;

  static Future<String> create(String name, {String? requestId}) async =>
      (await LauncherHost.invoke<Map>('projects.create', {
            'name': name,
            'requestId': requestId ?? LauncherAgent.newId(),
          }))!['id']
          as String;

  static Future<String> clone(String name, {String? requestId}) async =>
      (await LauncherHost.invoke<Map>('projects.clone', {
            'name': name,
            'requestId': requestId ?? LauncherAgent.newId(),
          }))!['id']
          as String;

  /// By default only the caller's project is visible. The management picker
  /// lets the user explicitly select additional projects for this response.
  static Future<List<Map>> list({bool choose = false}) async =>
      (await LauncherHost.invoke<List>('projects.list', {
        'choose': choose,
      }))!.cast<Map>();

  static Future<Map> describe({bool choose = false}) async =>
      (await LauncherHost.invoke<Map>('projects.describe', {
        'choose': choose,
      }))!;

  static Future<Map> inspectArchive() async =>
      (await LauncherHost.invoke<Map>('projects.inspectArchive'))!;

  static Future<String> importArchive() async =>
      (await LauncherHost.invoke<Map>('projects.import'))!['id'] as String;

  static Future<String> exportArchive() async =>
      (await LauncherHost.invoke<Map>('projects.export'))!['uri'] as String;

  static Future<String> replaceFromArchive() async =>
      (await LauncherHost.invoke<Map>('projects.replace'))!['id'] as String;
}
