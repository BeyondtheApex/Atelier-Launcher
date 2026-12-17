import 'dart:async';
import 'dart:math';

import 'package:flutter/services.dart';

import '../launcher_sdk.dart' show LauncherHost;

typedef AgentEvent = Map<Object?, Object?>;

/// A durable project-scoped session. Keep the turn ID for retry and cancellation.
class LauncherAgent {
  const LauncherAgent(this.session);
  final String session;

  static Future<void> openPanel() =>
      LauncherHost.invoke<void>('agent.openPanel');
  static final Random _random = Random.secure();
  static String newId() => List.generate(
    16,
    (_) => _random.nextInt(256).toRadixString(16).padLeft(2, '0'),
  ).join();

  static Future<({LauncherAgent agent, String turn})> start({
    required String profile,
    required String task,
    required List<String> tools,
    String? session,
    String? turn,
    Map<String, String>? revisions,
  }) async {
    final id = session ?? newId(), request = turn ?? newId();
    await LauncherHost.invoke('agent.start', {
      'session': id,
      'turn': request,
      'profile': profile,
      'task': task,
      'tools': tools,
      if (revisions != null) 'revisions': revisions,
    });
    return (agent: LauncherAgent(id), turn: request);
  }

  Future<String> send(
    String task, {
    String? turn,
    Map<String, String>? revisions,
  }) async {
    final id = turn ?? newId();
    await LauncherHost.invoke('agent.send', {
      'session': session,
      'turn': id,
      'task': task,
      if (revisions != null) 'revisions': revisions,
    });
    return id;
  }

  /// Continue the current interrupted turn using its original text.
  Future<void> resume(String turn, String task) async {
    await LauncherHost.invoke('agent.send', {
      'session': session,
      'turn': turn,
      'task': task,
      'resume': true,
    });
  }

  Future<void> cancel(String turn) async {
    await LauncherHost.invoke('agent.cancel', {
      'session': session,
      'turn': turn,
    });
  }

  Future<AgentEvent> page({int after = 0, int limit = 40}) async =>
      (await LauncherHost.invoke<AgentEvent>('agent.events', {
        'session': session,
        'after': after,
        'limit': limit,
      }))!;

  Stream<AgentEvent> events({int after = 0, String? untilTurn}) async* {
    int cursor = after;
    while (true) {
      final result = await page(after: cursor);
      final events = (result['items'] as List).cast<AgentEvent>();
      for (final event in events) {
        yield event;
        if (event['turn'] == untilTurn &&
            const {
              'done',
              'cancelled',
              'error',
              'interrupted',
            }.contains(event['kind']))
          return;
      }
      cursor = result['cursor'] as int;
      if (result['more'] == true) continue;
      if (result['state'] != 'running' && result['state'] != 'queued') return;
      await Future<void>.delayed(const Duration(milliseconds: 250));
    }
  }

  static Stream<AgentEvent> history() async* {
    int? before;
    do {
      final result = (await LauncherHost.invoke<AgentEvent>('agent.history', {
        if (before != null) 'before': before,
      }))!;
      for (final row in (result['items'] as List).cast<AgentEvent>()) {
        yield row;
      }
      before = result['next'] as int;
    } while (before != 0);
  }
}

/// A host-issued receipt ties completion and cancellation to one invocation.
class ProvidedToolCall {
  ProvidedToolCall(this.id, this.arguments);
  final String id;
  final Map<Object?, Object?> arguments;
  final _stopped = Completer<void>();
  Future<void> get onCancel => _stopped.future;
  bool get cancelled => _stopped.isCompleted;
}

typedef ProvidedToolHandler = FutureOr<Object?> Function(ProvidedToolCall call);

class LauncherAgentTools {
  static const _channel = MethodChannel('dev.flutterlauncher/provided-tools');
  static final _tools =
      <String, ({String version, ProvidedToolHandler handler})>{};
  static final _calls = <String, ProvidedToolCall>{};

  /// Register again with a new version to replace a handler.
  static Future<String> register({
    required String name,
    required String version,
    required String description,
    required Map<String, Object?> parameters,
    required Map<String, Object?> returns,
    required ProvidedToolHandler handler,
  }) async {
    _channel.setMethodCallHandler(_receive);
    final previous = _tools[name];
    final entry = (version: version, handler: handler);
    _tools[name] = entry;
    try {
      final receipt = await LauncherHost.invoke<Map>('agent.registerTool', {
        'name': name,
        'version': version,
        'description': description,
        'parameters': parameters,
        'returns': returns,
      });
      return receipt!['id'] as String;
    } catch (_) {
      if (_tools[name] == entry) {
        if (previous == null) {
          _tools.remove(name);
        } else {
          _tools[name] = previous;
        }
      }
      rethrow;
    }
  }

  static Future<void> unregister(String name) async {
    await LauncherHost.invoke<Map>('agent.unregisterTool', {'name': name});
    _tools.remove(name);
  }

  static Future<Object?> _receive(MethodCall method) async {
    if (method.method == 'cancel') {
      final call = _calls[method.arguments];
      if (call != null && !call.cancelled) call._stopped.complete();
      return null;
    }
    if (method.method != 'invoke') throw MissingPluginException();
    final args = method.arguments as Map;
    final tool = _tools[args['name']];
    if (tool == null || tool.version != args['version'])
      throw StateError('Tool version unavailable');
    final call = ProvidedToolCall(
      args['id'] as String,
      args['arguments'] as Map,
    );
    _calls[call.id] = call;
    try {
      return await tool.handler(call);
    } finally {
      _calls.remove(call.id);
    }
  }
}
