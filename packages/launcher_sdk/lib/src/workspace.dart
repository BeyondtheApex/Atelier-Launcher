import '../launcher_sdk.dart' show LauncherHost;

typedef WorkspaceRecord = Map<Object?, Object?>;

/// One optimistic edit. Use the revision returned by read, including "absent"
/// when creating a file. The host checks every edit before changing any file.
class SourceEdit {
  const SourceEdit.write(this.path, this.expectedRevision, String this.text)
    : _operation = 'write',
      oldText = null;
  const SourceEdit.delete(this.path, this.expectedRevision)
    : _operation = 'delete',
      text = null,
      oldText = null;

  /// Replace exactly one occurrence. The whole batch fails if the match is ambiguous.
  const SourceEdit.replace(
    this.path,
    this.expectedRevision,
    String this.oldText,
    String newText,
  ) : _operation = 'replace',
      text = newText;

  const SourceEdit.move(this.path, this.expectedRevision, String destination)
    : _operation = 'move',
      text = destination,
      oldText = null;

  const SourceEdit.removeEmptyDirectory(this.path)
    : _operation = 'rmdir',
      expectedRevision = 'empty-directory',
      text = null,
      oldText = null;

  final String _operation;
  final String path;
  final String expectedRevision;
  final String? text;
  final String? oldText;

  Map<String, Object?> toMap() => {
    'path': path,
    'expectedRevision': expectedRevision,
    'operation': _operation,
    if (oldText != null) 'oldText': oldText,
    if (oldText != null) 'newText': text,
    if (_operation == 'write') 'text': text,
    if (_operation == 'move') 'destination': text,
  };
}

class LauncherWorkspace {
  static Future<WorkspaceRecord> _call(
    String name,
    Map<String, Object?> args,
  ) async => (await LauncherHost.invoke<WorkspaceRecord>(name, args))!;

  static Future<WorkspaceRecord> locations() =>
      _call('workspace.locations', {});

  static Future<String> export() async =>
      (await _call('workspace.export', {}))['uri'] as String;

  static Future<WorkspaceRecord> buildLog(
    String build, {
    int after = 0,
    int limit = 16384,
    int waitMs = 0,
  }) => _call(waitMs == 0 ? 'logs.read' : 'logs.follow', {
    'build': build,
    'after': after,
    'limit': limit,
    if (waitMs != 0) 'waitMs': waitMs,
  });

  static Future<String> exportBuildLog(String build) async =>
      (await _call('logs.export', {'build': build}))['uri'] as String;

  static Future<({String revision, String? text})> read(String path) async {
    final file = await _call('files.read', {'path': path});
    return (
      revision: file['revision'] as String,
      text: file['text'] as String?,
    );
  }

  static Stream<WorkspaceRecord> _pages(
    String name,
    Map<String, Object?> args,
  ) async* {
    String? after;
    do {
      final page = await _call(name, {
        ...args,
        if (after != null) 'after': after,
      });
      yield* Stream.fromIterable(
        (page['items'] as List).cast<WorkspaceRecord>(),
      );
      after = page['next'] as String?;
    } while (after != null);
  }

  static Stream<WorkspaceRecord> list([
    String path = '',
    bool includeRevision = false,
  ]) => _pages('files.list', {
    'path': path,
    if (includeRevision) 'includeRevision': true,
  });

  static Stream<WorkspaceRecord> search(String query, {String path = ''}) =>
      _pages('files.search', {'path': path, 'query': query});

  static Future<String> checkpoint(String label) async =>
      (await _call('changes.checkpoint', {'label': label}))['id'] as String;

  static Future<String> applyPatch(
    List<SourceEdit> edits, {
    String? checkpoint,
  }) async =>
      (await _call('files.applyPatch', {
            'edits': edits.map((e) => e.toMap()).toList(),
            if (checkpoint != null) 'checkpoint': checkpoint,
          }))['id']
          as String;

  static Future<WorkspaceRecord> diff(String checkpoint, {String? path}) =>
      _call('files.diff', {
        'checkpoint': checkpoint,
        if (path != null) 'path': path,
      });

  static Stream<WorkspaceRecord> changes() => _pages('changes.list', {});

  static Future<WorkspaceRecord> restore(String checkpoint) =>
      _call('changes.restore', {'checkpoint': checkpoint});
}
