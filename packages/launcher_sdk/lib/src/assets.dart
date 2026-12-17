import 'dart:typed_data';

import '../launcher_sdk.dart' show LauncherHost;

class LauncherAssets {
  const LauncherAssets.profile() : instance = null;
  const LauncherAssets.component(String id) : instance = id;
  final String? instance;
  Map<String, Object?> get _scope => {
    if (instance != null) 'instance': instance,
  };

  Future<Map> importFile({String? mime}) async =>
      (await LauncherHost.invoke<Map>('assets.import', {
        ..._scope,
        if (mime != null) 'mime': mime,
      }))!;

  Stream<Map> list({int pageSize = 64}) async* {
    String? after;
    while (true) {
      final page = (await LauncherHost.invoke<List>('assets.list', {
        ..._scope,
        if (after != null) 'after': after,
        'limit': pageSize,
      }))!.cast<Map>();
      yield* Stream.fromIterable(page);
      if (page.length < pageSize) break;
      after = page.last['id'] as String;
    }
  }

  Stream<Uint8List> open(
    String id, {
    int offset = 0,
    int chunkSize = 65536,
  }) async* {
    while (true) {
      final page = (await LauncherHost.invoke<Map>('assets.open', {
        ..._scope,
        'id': id,
        'offset': offset,
        'limit': chunkSize,
      }))!;
      final data = page['data'] as Uint8List;
      if (data.isNotEmpty) yield data;
      if (page['more'] == false) break;
      offset = page['next'] as int;
    }
  }

  Future<void> remove(String id) =>
      LauncherHost.invoke<void>('assets.remove', {..._scope, 'id': id});
}
