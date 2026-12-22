import '../launcher_sdk.dart'
    show LauncherAgent, LauncherHost, LauncherIconSets;
import 'storage.dart';

/// Shared across all desktops bound to the same Profile. Read and modify only
/// supported fields. The app drawer is derived from the installed app catalog.
abstract final class BoundProfile {
  static const library = LauncherStorage.library();
  static const theme = LauncherStorage.component('launcher.theme/v1');
  static const fonts = LauncherStorage.component('launcher.fonts/v1');

  /// Ordered IDs use the same serial:component form as the launcher catalog.
  /// Folder IDs use folder:<id>. Absence of dock means use theme defaults.
  static Future<int> update({
    List<String>? pins,
    List<String>? dock,
    List<String>? hidden,
    List<String>? outsideIndex,
    List<Map<String, Object?>>? folders,
    String? iconSource,
    int? expectedRevision,
  }) => library.writeBatch({
    if (pins != null) 'pins': pins,
    if (dock != null) 'dock': dock,
    if (hidden != null) 'hidden': hidden,
    if (outsideIndex != null) 'outsideIndex': outsideIndex,
    if (folders != null) 'folders': folders,
    if (iconSource != null) 'iconSource': iconSource,
  }, expectedRevision: expectedRevision);

  static Future<int> setFonts({String? body, String? title, String? numbers}) =>
      fonts.writeBatch({
        if (body != null) 'body': body,
        if (title != null) 'title': title,
        if (numbers != null) 'numbers': numbers,
      });

  /// mode = system/light/dark. seed = auto or a six-digit RGB hex value.
  static Future<int> setTheme({String? mode, String? seed, String? style}) =>
      theme.writeBatch({
        if (mode != null) 'mode': mode,
        if (seed != null) 'seed': seed,
        if (style != null) 'style': style,
      });

  static Future<void> setAppNames(
    String component,
    int androidUser, {
    required String displayName,
    required List<String> aliases,
    Map<String, Object?>? icon,
  }) => LauncherHost.setAppNames(
    component,
    androidUser,
    displayName: displayName,
    aliases: aliases,
    icon: icon,
  );

  static Future<void> setFallback(String source, String fallback) =>
      LauncherIconSets.setFallback(source, fallback);
}

class LauncherProfiles {
  static Future<List<Map>> list() async =>
      (await LauncherHost.invoke<List>('profiles.list'))!.cast<Map>();

  static Future<String> create(String name, {String? requestId}) async =>
      (await LauncherHost.invoke<Map>('profiles.create', {
            'name': name,
            'requestId': requestId ?? LauncherAgent.newId(),
          }))!['id']
          as String;

  static Future<String> clone(
    String profile,
    String name, {
    String? requestId,
  }) async =>
      (await LauncherHost.invoke<Map>('profiles.clone', {
            'profile': profile,
            'name': name,
            'requestId': requestId ?? LauncherAgent.newId(),
          }))!['id']
          as String;

  static Future<void> remove(String profile, {String? requestId}) =>
      LauncherHost.invoke<void>('profiles.remove', {
        'profile': profile,
        'requestId': requestId ?? LauncherAgent.newId(),
      });

  static Future<Map> select(
    String profile, {
    required String requestId,
  }) async => (await LauncherHost.invoke<Map>('profiles.select', {
    'profile': profile,
    'requestId': requestId,
  }))!;
}
