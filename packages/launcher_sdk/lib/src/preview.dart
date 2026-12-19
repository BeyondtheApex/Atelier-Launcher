import '../launcher_sdk.dart' show LauncherHost;

/// Identifies code accepted by one running JIT engine.
class LauncherPreview {
  const LauncherPreview(this.session, this.loadedRevision);
  final String session;
  final String loadedRevision;

  /// A foreground request can be approved in the manager. Retry the ID to read its state.
  static Future<Map> start({
    required String requestId,
    String mode = 'jit',
    String? build,
    String? profile,
    String? target,
    String? previewId,
  }) async => (await LauncherHost.invoke<Map>('preview.start', {
    'requestId': requestId,
    'mode': mode,
    if (build != null) 'build': build,
    if (profile != null) 'profile': profile,
    if (target != null) 'target': target,
    if (previewId != null) 'previewId': previewId,
  }))!;

  static Future<Map> restart({
    required String requestId,
    String mode = 'jit',
    String? session,
  }) async => (await LauncherHost.invoke<Map>('preview.restart', {
    'requestId': requestId,
    if (session != null) 'session': session,
    'mode': mode,
  }))!;

  static Future<Map> stop({
    required String requestId,
    String mode = 'jit',
    String? session,
  }) async => (await LauncherHost.invoke<Map>('preview.stop', {
    'requestId': requestId,
    if (session != null) 'session': session,
    'mode': mode,
  }))!;

  factory LauncherPreview._from(Map value) => LauncherPreview(
    value['session'] as String,
    value['loadedRevision'] as String,
  );

  static Future<List<Map>> instances() async {
    final result = await LauncherHost.invoke<Map>('preview.list');
    return (result!['instances'] as List).cast<Map>();
  }

  static Future<Map> display(String session, bool visible) async =>
      (await LauncherHost.invoke<Map>('preview.display', {
        'session': session,
        'visible': visible,
      }))!;

  static Future<LauncherPreview> current({
    String? target,
    String? session,
    String? previewId,
  }) async {
    final result = (await LauncherHost.invoke<Map>('preview.current', {
      if (target != null) 'target': target,
      if (session != null) 'session': session,
      if (previewId != null) 'previewId': previewId,
    }))!;
    if (result['session'] == null)
      throw StateError(
        'Multiple previews. Specify a session from instances().',
      );
    return LauncherPreview._from(result);
  }

  /// Map each changed Dart path to its working-copy revision, or "absent" for a deletion.
  Future<
    ({
      LauncherPreview preview,
      bool reassembled,
      String? warning,
      Duration? compilation,
      Duration? loading,
      Duration? reassembly,
    })
  >
  reload(Map<String, String> sources) async {
    final reply = (await LauncherHost.invoke<Map>('preview.reload', {
      'session': session,
      'loadedRevision': loadedRevision,
      'sources': sources,
    }))!;
    Duration? time(String key) =>
        reply[key] is int ? Duration(microseconds: reply[key] as int) : null;
    return (
      compilation: time('compileMicros'),
      loading: time('loadMicros'),
      reassembly: time('reassembleMicros'),
      preview: LauncherPreview._from(reply),
      reassembled: reply['reassembled'] as bool,
      warning: reply['warning'] as String?,
    );
  }

  /// The PNG stays in the project's local cache. Pass {type: capture, path: id}
  /// in an explicit model attachment to send it using an image-enabled profile.
  Future<Map> capture({int maxEdge = 960, String layer = 'auto'}) async =>
      (await LauncherHost.invoke<Map>('preview.capture', {
        'session': session,
        'loadedRevision': loadedRevision,
        'maxEdge': maxEdge,
        'layer': layer,
      }))!;

  /// A local WebSocket VM Service URI and the adb command for this preview.
  Future<Map> debugConnection() async => (await LauncherHost.invoke<Map>(
    'debug.connection',
    {'session': session},
  ))!;

  Future<void> closeDebugConnection() async {
    await LauncherHost.invoke<Map>('debug.close', {'session': session});
  }

  Future<Map> frameStats() async => (await LauncherHost.invoke<Map>(
    'preview.frameStats',
    {'session': session, 'loadedRevision': loadedRevision},
  ))!;

  static Future<String> exportDiagnostics({String? session}) async =>
      (await LauncherHost.invoke<Map>('logs.export', {
            if (session != null) 'session': session,
          }))!['uri']
          as String;

  static Future<({List<Map> items, int cursor, bool more})> diagnostics({
    String? session,
    int after = 0,
    int limit = 40,
  }) async {
    final page = (await LauncherHost.invoke<Map>('diagnostics.read', {
      if (session != null) 'session': session,
      'after': after,
      'limit': limit,
    }))!;
    return (
      items: (page['items'] as List).cast<Map>(),
      cursor: page['cursor'] as int,
      more: page['more'] as bool,
    );
  }
}
