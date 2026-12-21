import 'dart:io';
import 'dart:convert';

/// Executed only inside a dedicated Runner console child. One outstanding call.
class Automation {
  const Automation();

  dynamic _send(Map<String, dynamic> request) {
    final line = jsonEncode(request);
    if (line.length > 16000) throw ArgumentError('Request too large');
    stdout.writeln('\n@launcher-ui:$line');
    final response = stdin.readLineSync();
    if (response == null) throw StateError('Automation channel closed');
    final envelope = jsonDecode(response);
    if (envelope['error'] != null)
      throw StateError(envelope['error'].toString());
    return envelope['result'];
  }

  Map<String, dynamic> call(Map<String, dynamic> request) {
    final result = _send(request) as Map<String, dynamic>;
    if (result['error'] != null) throw StateError(jsonEncode(result));
    return result;
  }

  List inspect({
    String? label,
    String? contains,
    String? role,
    String? key,
    String? type,
    String? tree,
  }) => call({
    'action': 'inspect',
    if (label != null) 'label': label,
    if (contains != null) 'contains': contains,
    if (role != null) 'role': role,
    if (key != null) 'key': key,
    if (type != null) 'type': type,
    'tree': tree ?? (key != null || type != null ? 'elements' : 'semantics'),
  })['nodes'];

  void tap(String label, {int? index}) => call({
    'action': 'tap',
    'label': label,
    if (index != null) 'index': index,
  });
  void enterText(String label, String text) =>
      call({'action': 'setText', 'label': label, 'text': text});
  void wait(String label, {int timeoutMs = 3000, bool absent = false}) => call({
    'action': 'wait',
    'label': label,
    'timeoutMs': timeoutMs,
    'absent': absent,
  });
  Map<String, dynamic> media(Map<String, dynamic> options) =>
      _send({'media': options}) as Map<String, dynamic>;

  Map<String, dynamic> save({
    String layer = 'auto',
    Map<String, dynamic>? element,
    String? key,
    String? name,
    double scale = 1,
    bool gallery = false,
  }) => media({
    'op': 'save',
    'layer': layer,
    if (element != null) 'element': element,
    if (key != null) 'element': {'key': key},
    if (name != null) 'name': name,
    'scale': scale,
    'gallery': gallery,
  });

  /// Each point is [relative frame, x fraction, y fraction] of the full view.
  Map<String, dynamic> drag(int frame, List<List<num>> points) =>
      {'frame': frame, 'drag': points};

  Map<String, dynamic> record({
    String layer = 'auto',
    Map<String, dynamic>? element,
    required int frames,
    int fps = 30,
    String? clock,
    String codec = 'hevc',
    String? key,
    String? name,
    double scale = 1,
    bool gallery = false,
    List<Map<String, dynamic>> events = const [],
  }) => media({
    'op': 'record',
    'layer': layer,
    if (element != null) 'element': element,
    'frames': frames,
    'fps': fps,
    if (clock != null) 'clock': clock,
    'codec': codec,
    'scale': scale,
    'gallery': gallery,
    if (events.isNotEmpty) 'events': events,
    if (key != null) 'element': {'key': key},
    if (name != null) 'name': name,
  });

  Map<String, dynamic> recording(String job, {bool cancel = false}) =>
      media({'op': cancel ? 'cancel' : 'status', 'job': job});

  dynamic invoke(String tool, String version, Map<String, dynamic> arguments) =>
      _send({'tool': tool, 'version': version, 'arguments': arguments});
}
