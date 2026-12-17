import '../launcher_sdk.dart' show LauncherHost;

class DatabaseStatement {
  const DatabaseStatement(this.sql, [this.arguments = const []]);
  final String sql;
  final List<Object?> arguments;
  Map<String, Object?> toMap() => {'sql': sql, 'args': arguments};
}

class DatabasePage {
  const DatabasePage(this.columns, this.rows, this.more);
  final List<String> columns;
  final List<List<Object?>> rows;
  final bool more;
}

/// A handle belongs to its opening engine, profile and component. Use ORDER BY
/// for stable page order; each query observes the currently committed data.
class LauncherDatabase {
  LauncherDatabase._(this._handle, this._instance, this.version);
  final String _handle;
  final String? _instance;
  int version;
  Map<String, Object?> get _scope => {
    'handle': _handle,
    if (_instance != null) 'instance': _instance,
  };
  static Future<LauncherDatabase> open(String name, {String? instance}) async {
    final row = (await LauncherHost.invoke<Map>('storage.openDatabase', {
      'name': name,
      if (instance != null) 'instance': instance,
    }))!;
    return LauncherDatabase._(
      row['handle'] as String,
      instance,
      row['version'] as int,
    );
  }

  Future<DatabasePage> query(
    String sql, {
    List<Object?> arguments = const [],
    int offset = 0,
    int limit = 64,
  }) async {
    final page = (await LauncherHost.invoke<Map>('storage.query', {
      ..._scope,
      'sql': sql,
      'args': arguments,
      'offset': offset,
      'limit': limit,
    }))!;
    return DatabasePage(
      (page['columns'] as List).cast<String>(),
      (page['rows'] as List).map((r) => (r as List).cast<Object?>()).toList(),
      page['more'] as bool,
    );
  }

  Future<void> transaction(
    List<DatabaseStatement> statements, {
    int? expectedVersion,
    int? newVersion,
  }) async {
    final row = (await LauncherHost.invoke<Map>('storage.transaction', {
      ..._scope,
      'statements': statements.map((s) => s.toMap()).toList(),
      if (expectedVersion != null) 'expectedVersion': expectedVersion,
      if (newVersion != null) 'newVersion': newVersion,
    }))!;
    version = row['version'] as int;
  }

  Future<void> close() =>
      LauncherHost.invoke<void>('storage.closeDatabase', _scope);
}
