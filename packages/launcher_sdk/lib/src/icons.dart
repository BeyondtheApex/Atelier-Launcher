import 'dart:ui' as ui;
import 'dart:typed_data';

import '../launcher_sdk.dart' show LauncherHost;

/// Host icon artwork. Request 1–12 visible components per batch at 16–192 px.
/// Each entry accepts component, profile, optional source (or legacy pack), drawable and layers
/// (defaults to true). With layers:false, original already includes the badge.
/// Missing components have no tiles. Layer names are original, foreground,
/// background, monochrome, mask and badge. With layers:true the original is
/// unbadged. Adaptive foreground/background share an unmasked viewport, mask
/// holds the system silhouette, and monochrome is present when the source supplies
/// one. Apply the profile badge after painting or clipping. Use sourceRect for
/// the exact bounds of a tile (one transparent pixel separates it on each side).
class LauncherIconSheet {
  LauncherIconSheet._(this.image, this.pixels, this.columns, this.icons);
  final ui.Image image;
  final int pixels, columns;
  final List<Map<String, int>> icons;

  /// Resource revisions for explicit (component, source) pairs, in request order.
  static Future<List<String>> revisions(
    List<Map<String, Object?>> entries,
  ) async => (await LauncherHost.invoke<List>('icons.revisions', {
    'entries': entries,
  }))!.cast<String>();

  static Future<LauncherIconSheet> load(
    List<Map<String, Object?>> entries, {
    required int pixels,
  }) async {
    final result = (await LauncherHost.invoke<Map>('icons.layers', {
      'entries': entries,
      'pixels': pixels,
    }))!;
    final codec = await ui.instantiateImageCodec(result['png'] as Uint8List);
    try {
      final frame = await codec.getNextFrame();
      return LauncherIconSheet._(
        frame.image,
        result['pixels'] as int,
        result['columns'] as int,
        [
          for (final item in result['icons'] as List)
            (item as Map).cast<String, int>(),
        ],
      );
    } finally {
      codec.dispose();
    }
  }

  ui.Rect sourceRect(int tile) => ui.Rect.fromLTWH(
    (tile % columns * (pixels + 2) + 1).toDouble(),
    (tile ~/ columns * (pixels + 2) + 1).toDouble(),
    pixels.toDouble(),
    pixels.toDouble(),
  );

  /// Dispose when every painter using this sheet has detached.
  void dispose() => image.dispose();
}

/// The host manages the icon library. Fallbacks follow the bound Profile. Each package has one vector
/// source per set, shared by its launcher activities and badged by Android.
/// Layers are arrays of filled SVG paths in the 108×108 adaptive viewport.
class LauncherIconSets {
  static Future<Map> sources() async =>
      (await LauncherHost.invoke<Map>('iconSets.sources'))!;

  /// Configure what to try if the requested source lacks an icon. Empty clears it.
  static Future<void> setFallback(String source, String fallback) async {
    await LauncherHost.invoke<Map>('iconSets.setFallback', {
      'source': source,
      'fallback': fallback,
    });
  }

  static Future<void> copy(
    String set,
    String package,
    String toSet,
    String toPackage,
  ) async {
    await LauncherHost.invoke<Map>('iconSets.copy', {
      'set': set,
      'package': package,
      'toSet': toSet,
      'toPackage': toPackage,
    });
  }

  static Future<void> move(
    String set,
    String package,
    String toSet,
    String toPackage,
  ) async {
    await LauncherHost.invoke<Map>('iconSets.move', {
      'set': set,
      'package': package,
      'toSet': toSet,
      'toPackage': toPackage,
    });
  }

  static Future<Map> list() async =>
      (await LauncherHost.invoke<Map>('iconSets.list'))!;

  static Future<Map> entries(String set, {String after = ''}) async =>
      (await LauncherHost.invoke<Map>('iconSets.entries', {
        'set': set,
        'after': after,
      }))!;

  static Future<Map> get(String set, String package) async =>
      (await LauncherHost.invoke<Map>('iconSets.get', {
        'set': set,
        'package': package,
      }))!;

  static Future<Map> put(
    String set,
    String package,
    Map<String, Object?> artwork, {
    String? expectedRevision,
  }) async => (await LauncherHost.invoke<Map>('iconSets.put', {
    'set': set,
    'package': package,
    'artwork': artwork,
    if (expectedRevision != null) 'expectedRevision': expectedRevision,
  }))!;

  static Future<void> remove(String set, String package) async {
    await LauncherHost.invoke<Map>('iconSets.remove', {
      'set': set,
      'package': package,
    });
  }
}
