import '../launcher_sdk.dart' show LauncherHost;

/// Restore points include every saved profile belonging to the calling project.
class LauncherBackups {
  static Future<List<Map<Object?, Object?>>> list() async =>
      (await LauncherHost.invoke<List>(
        'backups.list',
        {},
      ))!.cast<Map<Object?, Object?>>();

  static Future<Map<Object?, Object?>> create({
    required bool personal,
    bool settings = false,
    bool instances = false,
    bool photos = false,
    bool workspaceFiles = false,
  }) async =>
      (await LauncherHost.invoke<Map<Object?, Object?>>('backups.create', {
        'mode': personal ? 'personal' : 'template',
        'settings': settings,
        'instances': instances,
        'photos': photos,
        'workspaceFiles': workspaceFiles,
      }))!;

  static Future<Map<Object?, Object?>> restore(
    String id, {
    String? requestId,
  }) async => (await LauncherHost.invoke<Map<Object?, Object?>>(
    'backups.restore',
    {'id': id, if (requestId != null) 'requestId': requestId},
  ))!;
}
