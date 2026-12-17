import '../launcher_sdk.dart' show LauncherAgent, LauncherHost;

class LauncherProfiles {
  static Future<List<Map>> list() async =>
      (await LauncherHost.invoke<List>('profiles.list'))!.cast<Map>();

  static Future<String> create(String name, {String? requestId}) async =>
      (await LauncherHost.invoke<Map>('profiles.create', {
            'name': name,
            'requestId': requestId ?? LauncherAgent.newId(),
          }))!['id']
          as String;

  static Future<String> clone(
    String profile,
    String name, {
    String? requestId,
  }) async =>
      (await LauncherHost.invoke<Map>('profiles.clone', {
            'profile': profile,
            'name': name,
            'requestId': requestId ?? LauncherAgent.newId(),
          }))!['id']
          as String;

  static Future<void> remove(String profile, {String? requestId}) =>
      LauncherHost.invoke<void>('profiles.remove', {
        'profile': profile,
        'requestId': requestId ?? LauncherAgent.newId(),
      });

  static Future<Map> select(
    String profile, {
    required String requestId,
  }) async => (await LauncherHost.invoke<Map>('profiles.select', {
    'profile': profile,
    'requestId': requestId,
  }))!;
}
