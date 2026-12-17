import 'dart:ui' as ui;

import 'package:flutter/services.dart';

import '../launcher_sdk.dart' show LauncherHost;

/// Fonts imported by the user are shared across desktop projects on this host.
/// Listing reads metadata only. Pass the family returned by [family] to TextStyle.
class LauncherFonts {
  static const system = 'system';
  static final _families = <String, Future<String>>{};

  static Future<List<Map<Object?, Object?>>> list() async =>
      ((await LauncherHost.invoke<List>('fonts.list'))!)
          .cast<Map<Object?, Object?>>();

  /// System uses the platform default without a host call. An imported font is
  /// registered once in this UI isolate. Flutter keeps registered faces until
  /// its engine is destroyed; this SDK retains only the completed family name.
  static Future<String?> family(String id) {
    if (id == system) return Future.value(null);
    return _families.putIfAbsent(id, () => _register(id));
  }

  static Future<String> _register(String id) async {
    try {
      final bytes = (await LauncherHost.invoke<Uint8List>('fonts.read', {
        'id': id,
      }))!;
      final name = 'LauncherFont-$id';
      await ui.loadFontFromList(bytes, fontFamily: name);
      return name;
    } catch (_) {
      _families.remove(id);
      rethrow;
    }
  }
}
