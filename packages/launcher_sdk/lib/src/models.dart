import 'dart:async';
import 'dart:math';

import 'package:flutter/services.dart';

class ModelReply {
  const ModelReply(this.text, this.usage);
  final String text;
  final Map<String, Object?> usage;
}

/// Keep the ID to reconnect after an engine restart. Retrying a submission with
/// the same ID and arguments attaches to its existing result.
class LauncherModelRequest {
  const LauncherModelRequest(this.id);
  final String id;

  Stream<String> text({int cursor = 0}) async* {
    while (true) {
      final page = await LauncherModels._channel
          .invokeMapMethod<String, Object?>('ai.events', {
            'requestId': id,
            'cursor': cursor,
          });
      final next = page!['cursor'] as int;
      final delta = page['delta'] as String;
      if (delta.isNotEmpty) yield delta;
      switch (page['state']) {
        case 'done':
          return;
        case 'running':
          if (next == cursor)
            await Future<void>.delayed(const Duration(milliseconds: 140));
        default:
          throw PlatformException(
            code: page['error'] as String? ?? page['state'] as String,
          );
      }
      cursor = next;
    }
  }

  Future<ModelReply> result() async {
    final value = await text().join();
    final last = await LauncherModels._channel.invokeMapMethod<String, Object?>(
      'ai.events',
      {'requestId': id, 'cursor': 2147483647},
    );
    return ModelReply(
      value,
      Map<String, Object?>.from(last?['usage'] as Map? ?? {}),
    );
  }

  Future<void> cancel() async {
    await LauncherModels._channel.invokeMethod<Object?>('ai.cancel', {
      'requestId': id,
    });
  }
}

class LauncherModels {
  static const _channel = MethodChannel('dev.flutterlauncher/host');
  static final _random = Random.secure();

  static Future<List<Map<String, Object?>>> profiles() async => [
    for (final row in (await _channel.invokeListMethod<Object?>(
      'ai.profiles',
    ))!)
      Map<String, Object?>.from(row as Map),
  ];

  static Future<Map<String, Object?>> capabilities(String profile) async =>
      (await _channel.invokeMapMethod<String, Object?>('ai.capabilities', {
        'profile': profile,
      }))!;

  static Future<void> openSettings() =>
      _channel.invokeMethod('ai.openSettings');

  static Future<LauncherModelRequest> start(
    String profile,
    List<Map<String, String>> messages, {
    String? requestId,
    bool streaming = false,
    List<Map<String, String>> attachments = const [],
  }) async {
    final id =
        requestId ??
        List.generate(
          16,
          (_) => _random.nextInt(256).toRadixString(16).padLeft(2, '0'),
        ).join();
    await _channel.invokeMethod<Object?>(
      streaming ? 'ai.stream' : 'ai.generate',
      {
        'profile': profile,
        'requestId': id,
        'messages': messages,
        'attachments': attachments,
      },
    );
    return LauncherModelRequest(id);
  }

  static Future<ModelReply> generate(
    String profile,
    List<Map<String, String>> messages, {
    String? requestId,
    List<Map<String, String>> attachments = const [],
  }) async => (await start(
    profile,
    messages,
    requestId: requestId,
    attachments: attachments,
  )).result();
}
