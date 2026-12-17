import '../launcher_sdk.dart' show LauncherHost;

typedef PackageRecord = Map<Object?, Object?>;

/// Published versions are immutable. All edits target the requesting engine's working copy.
class LauncherPackages {
  static Future<PackageRecord> _map(
    String op,
    Map<String, Object?> args,
  ) async => (await LauncherHost.invoke<PackageRecord>(op, args))!;
  static Future<List<PackageRecord>> _list(
    String op,
    Map<String, Object?> args,
  ) async => (await LauncherHost.invoke<List>(op, args))!.cast<PackageRecord>();

  static Future<List<PackageRecord>> list() => _list('packages.list', {});
  static Future<PackageRecord> inspect(String name, String version) =>
      _map('packages.inspect', {'name': name, 'version': version});
  static Future<PackageRecord> importArchive() => _map('packages.import', {});
  static Future<String> checkout(
    String name,
    String version,
    String path,
  ) async => (await LauncherHost.invoke<String>('packages.checkout', {
    'name': name,
    'version': version,
    'path': path,
  }))!;
  static Future<PackageRecord> publishLocal(String path) =>
      _map('packages.publishLocal', {'path': path});
  static Future<List<PackageRecord>> usage(String name, {String? version}) =>
      _list('packages.usage', {
        'name': name,
        if (version != null) 'version': version,
      });

  static Future<PackageRecord> add(
    String name, {
    String? constraint,
    bool preview = false,
    String? expectedPlan,
  }) => _change('packages.add', name, constraint, preview, expectedPlan);
  static Future<PackageRecord> update(
    String name, {
    String? constraint,
    bool preview = false,
    String? expectedPlan,
  }) => _change('packages.update', name, constraint, preview, expectedPlan);
  static Future<PackageRecord> remove(
    String name, {
    bool preview = false,
    String? expectedPlan,
  }) => _change('packages.remove', name, null, preview, expectedPlan);
  static Future<PackageRecord> resolve({
    bool preview = false,
    String? expectedPlan,
  }) => _change('packages.resolve', null, null, preview, expectedPlan);
  static Future<PackageRecord> _change(
    String op,
    String? name,
    String? constraint,
    bool preview,
    String? expected,
  ) => _map(op, {
    if (name != null) 'name': name,
    if (constraint != null) 'constraint': constraint,
    'preview': preview,
    if (expected != null) 'expectedPlan': expected,
  });
}
