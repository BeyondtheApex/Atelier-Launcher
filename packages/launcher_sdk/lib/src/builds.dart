import '../launcher_sdk.dart' show LauncherHost;

/// A device build survives closing the management page or the requesting shell.
class LauncherBuild {
  const LauncherBuild(this.task);
  final String task;

  /// Retry with the same requestId to reconnect. An optional revision pins the source snapshot.
  static Future<LauncherBuild> start({
    required String requestId,
    String mode = 'aot',
    String? revision,
    String? entry,
  }) async {
    final job = await LauncherHost.invoke<Map>('build.start', {
      'requestId': requestId,
      'mode': mode,
      if (revision != null) 'revision': revision,
      if (entry != null) 'entry': entry,
    });
    return LauncherBuild(job!['task'] as String);
  }

  Future<Map> status() async =>
      (await LauncherHost.invoke<Map>('build.status', {'task': task}))!;

  /// Resume log bytes at [after] and stage transitions at [afterEvent].
  Future<Map> events({
    int after = 0,
    int afterEvent = 0,
    int limit = 16384,
  }) async => (await LauncherHost.invoke<Map>('build.events', {
    'task': task,
    'after': after,
    'afterEvent': afterEvent,
    'limit': limit,
  }))!;

  Future<Map> cancel() async =>
      (await LauncherHost.invoke<Map>('build.cancel', {'task': task}))!;
}
