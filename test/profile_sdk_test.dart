import 'dart:async';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:launcher_sdk/launcher_sdk.dart';

/// Run with flutter_tester. Simulates switching between equally revised Profiles.
class _Host extends WidgetsFlutterBinding {
  final channel = _Channel();

  @override
  BinaryMessenger createBinaryMessenger() => channel;
}

class _Channel implements BinaryMessenger {
  static const codec = StandardMethodCodec();
  MessageHandler? changes;
  String mode = 'light';
  final calls = <MethodCall>[];

  @override
  void setMessageHandler(String channel, MessageHandler? handler) {
    if (channel.endsWith('/storage.watch')) changes = handler;
  }

  @override
  Future<ByteData?> send(String channel, ByteData? message) async {
    if (!channel.startsWith('dev.flutterlauncher/')) return null;
    final call = codec.decodeMethodCall(message);
    calls.add(call);
    final args = call.arguments;
    return codec.encodeSuccessEnvelope(switch (call.method) {
      'storage.watch' => {
        'revision': 3,
        if (args['afterRevision'] != 3) 'values': {'mode': mode},
      },
      'storage.writeBatch' => 4,
      _ => null,
    });
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void check(bool valid, String reason) {
  if (!valid) throw StateError(reason);
}

Future<void> main() async {
  try {
    final channel = _Host().channel;
    final stream = StreamIterator(BoundProfile.theme.watch());
    Future<String> nextMode() async {
      check(
        await stream.moveNext().timeout(const Duration(seconds: 3)),
        'watch ended',
      );
      return stream.current.values['mode'] as String;
    }

    check(await nextMode() == 'light', 'initial theme');
    channel.mode = 'dark';
    await channel.changes!(_Channel.codec.encodeSuccessEnvelope(null));
    check(await nextMode() == 'dark', 'profile switch with identical revision');
    await stream.cancel();

    await BoundProfile.update(dock: ['folder:1'], expectedRevision: 3);
    final args = channel.calls.last.arguments;
    check(
      args['instance'] == 'launcher.library/v1' &&
          args['expectedRevision'] == 3,
      'library scope',
    );
    check(
      args['values'].length == 1 && args['values']['dock'].single == 'folder:1',
      'partial update',
    );
    await BoundProfile.setTheme(mode: 'dark', seed: '436899');
    check(
      channel.calls.last.arguments['instance'] == 'launcher.theme/v1',
      'theme scope',
    );
    await BoundProfile.setFonts(title: 'system');
    check(
      channel.calls.last.arguments['instance'] == 'launcher.fonts/v1',
      'font scope',
    );
    await BoundProfile.setAppNames(
      'pkg/.Main',
      0,
      displayName: 'Music',
      aliases: ['Play'],
    );
    check(
      channel.calls.last.method == 'apps.setNames' &&
          channel.calls.last.arguments['aliases'].single == 'Play',
      'alias routing',
    );
    print('Profile SDK checks passed');
    exit(0);
  } catch (error, stack) {
    print('$error\n$stack');
    exit(1);
  }
}
