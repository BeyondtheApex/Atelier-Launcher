import '../launcher_sdk.dart' show LauncherHost;

/// A console program or Flutter rendering experiment hosted by the companion app.
class LauncherDartRun {
  const LauncherDartRun(this.id);

  final String id;

  /// List this caller's runs in the current project and the runner capacity.
  static Future<Map> list() async =>
      (await LauncherHost.invoke<Map>('dart.list', {}))!;

  /// Supply either a project-relative Dart file or the source of a program.
  static Future<LauncherDartRun> start({
    String mode = 'console',
    String? requestId,
    String? path,
    String? source,
    List<String> arguments = const [],
  }) async {
    if ((path == null) == (source == null)) {
      throw ArgumentError('Supply exactly one of path and source.');
    }
    final reply = await LauncherHost.invoke<Map>('dart.start', {
      'mode': mode,
      if (requestId != null) 'requestId': requestId,
      if (path != null) 'path': path,
      if (source != null) 'source': source,
      'arguments': arguments,
    });
    return LauncherDartRun(reply!['run'] as String);
  }

  /// Pass the returned cursor to get subsequent stdout and stderr events.
  Future<Map> read({int cursor = 0}) async =>
      (await LauncherHost.invoke<Map>('dart.read', {'run': id, 'cursor': cursor}))!;

  Future<void> input(String text, {bool eof = false}) =>
      LauncherHost.invoke<void>('dart.input', {'run': id, 'text': text, 'eof': eof});

  Future<Map> capture() async => (await LauncherHost.invoke<Map>('dart.capture', {'run': id}))!;
  Future<Map> reload({String? source}) async => (await LauncherHost.invoke<Map>('dart.reload', {
    'run': id, if (source != null) 'source': source,
  }))!;

  /// Release the handle, terminating the program if it is still running.
  Future<void> cancel() => LauncherHost.invoke<void>('dart.cancel', {'run': id});
}
