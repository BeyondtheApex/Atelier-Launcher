import 'dart:async';
import 'dart:convert';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

typedef Json = Map<String, dynamic>;

/// Installed in the target isolate. Only the host may initiate a request.
class LauncherAutomation {
  static const _channel = MethodChannel('dev.flutterlauncher/automation');
  final _pending = <String>{};
  SemanticsHandle? _handle;
  Timer? _idle;
  bool _busy = false;

  void install() {
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'frame')
        return render(Json.from(call.arguments as Map));
      if (call.method == 'cancel') {
        _pending.remove(call.arguments);
        return null;
      }
      if (call.method != 'invoke') throw MissingPluginException();
      if (_busy) return {'error': 'busy'};
      final id = call.arguments['id'] as String;
      _busy = true;
      _pending.add(id);
      try {
        return await execute(
          Json.from(call.arguments['arguments'] as Map),
          () => !_pending.contains(id),
        );
      } catch (e) {
        return {'error': 'action_failed', 'reason': e.runtimeType.toString()};
      } finally {
        _busy = false;
        _pending.remove(id);
      }
    });
    unawaited(_channel.invokeMethod<void>('ready').catchError((Object _) {}));
  }

  Duration? _origin;
  Duration _elapsed = Duration.zero;
  String? _recording;
  static int? _layerTimeNs;
  static int? get layerTimeNs => _layerTimeNs;
  ui.FrameCallback? _begin;
  ui.VoidCallback? _draw;
  Timer? _watchdog;
  Offset? _finger;
  int _pointer = 0;
  void _resume() {
    if (_origin == null) return;
    final binding = WidgetsBinding.instance;
    try {
      if (_finger != null) {
        binding.handlePointerEvent(
          PointerCancelEvent(
            viewId: binding.renderViews.single.flutterView.viewId,
            pointer: _pointer,
            position: _finger!,
            timeStamp: _origin! + _elapsed,
          ),
        );
      }
    } finally {
      _finger = null;
      _origin = null;
      _recording = null;
      _layerTimeNs = null;
      _watchdog?.cancel();
      final dispatcher = binding.platformDispatcher;
      dispatcher.onBeginFrame = _begin;
      dispatcher.onDrawFrame = _draw;
      binding.resetEpoch();
      dispatcher.scheduleFrame();
    }
  }

  Future<void> _step(Json args) async {
    final binding = WidgetsBinding.instance;
    final dispatcher = binding.platformDispatcher;
    final recording = args['recording'] as String?;
    if (_origin != null && recording != _recording) {
      throw StateError('Renderer already recording');
    }
    if (_origin == null) {
      _recording = recording;
      _origin = binding.currentSystemFrameTimeStamp;
      _begin = dispatcher.onBeginFrame;
      _draw = dispatcher.onDrawFrame;
      dispatcher.onBeginFrame = (_) {};
      dispatcher.onDrawFrame = () {};
    }
    _watchdog?.cancel();
    _watchdog = Timer(const Duration(seconds: 12), _resume);
    _elapsed = Duration(microseconds: args['timeUs'] as int);
    _layerTimeNs = args['clockNs'] as int?;
    await LauncherRenderClock.callback?.call(args['frame'] as int, _elapsed);
    await _pump();
  }

  Future<void> _pump() async {
    final binding = WidgetsBinding.instance;
    binding.handleBeginFrame(_origin! + _elapsed);
    await Future<void>.microtask(() {});
    binding.handleDrawFrame();
  }

  Future<Uint8List> render(Json args) async {
    if (args['resume'] == true) {
      if (args['recording'] == _recording) _resume();
      return Uint8List.fromList([1]);
    }
    if (args['timeUs'] != null) {
      await _step(args);
      if (args['prepare'] == true) return Uint8List.fromList([1]);
    } else if (args['recording'] != null) {
      if (args['recording'] != _recording) {
        throw StateError('Recording clock expired');
      }
      if (args['redraw'] == true) await _pump();
    }
    final view = WidgetsBinding.instance.renderViews.single;
    final scale = (args['scale'] as num? ?? 1).toDouble();
    final selector = args['element'] as Map?;
    late final ui.Image image;
    if (selector == null) {
      final size = view.flutterView.physicalSize;
      _checkSize(size, scale);
      // RenderView's root transform already includes the device pixel ratio.
      // ignore: invalid_use_of_protected_member
      image = await (view.layer! as OffsetLayer).toImage(
        Offset.zero & size,
        pixelRatio: scale,
      );
    } else {
      final query = _Query(Json.from(selector));
      query.elements(WidgetsBinding.instance.rootElement!);
      final index = selector['index'] as int?;
      if (query.overflow ||
          query.selected.isEmpty ||
          (query.selected.length != 1 && index == null)) {
        throw StateError(
          'Expected one component, found ${query.selected.length}',
        );
      }
      final box = query.selected[index ?? 0].findRenderObject();
      if (box is! RenderBox || !box.attached || !box.hasSize)
        throw StateError('Not a laid-out box');
      final ratio = view.flutterView.devicePixelRatio * scale;
      _checkSize(box.size, ratio);
      if (box.isRepaintBoundary) {
        // ignore: invalid_use_of_protected_member
        final layer = box.layer;
        if (layer is! OffsetLayer) throw StateError('No painted layer');
        image = await layer.toImage(Offset.zero & box.size, pixelRatio: ratio);
      } else {
        final layer = OffsetLayer();
        final handle = LayerHandle<OffsetLayer>()..layer = layer;
        try {
          final ctx = PaintingContext(layer, Offset.zero & box.size);
          ctx.paintChild(box, Offset.zero);
          // ignore: invalid_use_of_protected_member
          ctx.stopRecordingIfNeeded();
          image = await layer.toImage(
            Offset.zero & box.size,
            pixelRatio: ratio,
          );
        } finally {
          layer.removeAllChildren();
          handle.layer = null;
          box.markNeedsPaint();
        }
      }
    }
    try {
      final data = (await image.toByteData(
        format: args['raw'] == true
            ? ui.ImageByteFormat.rawRgba
            : ui.ImageByteFormat.png,
      ))!;
      if (args['raw'] != true)
        return data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
      final bytes = Uint8List(data.lengthInBytes + 8);
      ByteData.sublistView(bytes)
        ..setUint32(0, image.width)
        ..setUint32(4, image.height);
      bytes.setRange(
        8,
        bytes.length,
        data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes),
      );
      return bytes;
    } finally {
      image.dispose();
    }
  }

  void _checkSize(Size size, double ratio) {
    if (size.isEmpty ||
        !size.isFinite ||
        ratio <= 0 ||
        (size.width * ratio).ceil() * (size.height * ratio).ceil() > 9000000)
      throw StateError('Invalid capture size');
  }

  void dispose() {
    _idle?.cancel();
    _handle?.dispose();
    _handle = null;
  }

  static const actions = <String, ui.SemanticsAction>{
    'tap': ui.SemanticsAction.tap,
    'longPress': ui.SemanticsAction.longPress,
    'setText': ui.SemanticsAction.setText,
    'setSelection': ui.SemanticsAction.setSelection,
    'scrollUp': ui.SemanticsAction.scrollUp,
    'scrollDown': ui.SemanticsAction.scrollDown,
    'scrollLeft': ui.SemanticsAction.scrollLeft,
    'scrollRight': ui.SemanticsAction.scrollRight,
    'increase': ui.SemanticsAction.increase,
    'decrease': ui.SemanticsAction.decrease,
    'showOnScreen': ui.SemanticsAction.showOnScreen,
    'dismiss': ui.SemanticsAction.dismiss,
    'focus': ui.SemanticsAction.focus,
    'expand': ui.SemanticsAction.expand,
    'collapse': ui.SemanticsAction.collapse,
  };

  Future<bool> _frame() async {
    // Vsync is suspended. Flush semantics, focus and tap effects at the
    // current video timestamp, without consuming another output frame.
    if (_origin != null) {
      await _pump();
      return true;
    }
    try {
      await WidgetsBinding.instance.endOfFrame.timeout(
        const Duration(milliseconds: 900),
      );
      return true;
    } on TimeoutException {
      return false;
    }
  }

  Json _touch(Json args) {
    if (_recording == null) return {'error': 'recording_required'};
    final binding = WidgetsBinding.instance;
    final view = binding.renderViews.single.flutterView;
    final size = view.physicalSize / view.devicePixelRatio;
    final point = Offset(
      (args['x'] as num) * size.width,
      (args['y'] as num) * size.height,
    );
    final time = _origin! + _elapsed;
    final previous = _finger;
    final phase = args['phase'];
    if (phase == 'down') {
      if (previous != null) return {'error': 'pointer_busy'};
      // Negative IDs keep synthetic contacts distinct from engine pointers.
      _pointer--;
      _finger = point;
      binding.handlePointerEvent(
        PointerDownEvent(
          viewId: view.viewId,
          pointer: _pointer,
          timeStamp: time,
          position: point,
        ),
      );
    } else {
      if (previous == null) return {'error': 'pointer_missing'};
      _finger = point;
      // Keep the final move and release together. VelocityTracker also checks
      // wall time since its last sample, which can exceed 40 ms during encoding.
      binding.handlePointerEvent(
        PointerMoveEvent(
          viewId: view.viewId,
          pointer: _pointer,
          timeStamp: time,
          position: point,
          delta: point - previous,
        ),
      );
      if (phase == 'up') {
        binding.handlePointerEvent(
          PointerUpEvent(
            viewId: view.viewId,
            pointer: _pointer,
            timeStamp: time,
            position: point,
          ),
        );
        _finger = null;
      }
    }
    return {'dispatched': phase};
  }

  Future<Json> execute(Json args, bool Function() cancelled) async {
    final action = args['action'] ?? 'inspect';
    if (action == '_touch') {
      return cancelled() ? {'error': 'cancelled'} : _touch(args);
    }
    final binding = WidgetsBinding.instance;
    if (action == 'back') {
      if (cancelled()) return {'error': 'cancelled'};
      NavigatorState? navigator;
      void visit(Element e) {
        if (e is StatefulElement && e.state is NavigatorState) {
          final state = e.state as NavigatorState;
          if (state.canPop()) navigator = state;
        }
        if (e.widget is! Offstage || !(e.widget as Offstage).offstage)
          e.visitChildren(visit);
      }

      binding.rootElement?.visitChildren(visit);
      if (navigator == null) return {'handled': false};
      final handled = await navigator!.maybePop();
      return {'handled': handled, 'frame': await _frame()};
    }
    final elements = args['tree'] == 'elements';
    if (!elements) {
      _idle?.cancel();
      _idle = Timer(const Duration(seconds: 45), dispose);
      if (_handle == null) {
        _handle = binding.ensureSemantics();
        await _frame();
      }
    }
    final timeout = (args['timeoutMs'] as int? ?? (action == 'wait' ? 3000 : 0))
        .clamp(0, 15000);
    final clock = Stopwatch()..start();
    while (true) {
      if (cancelled()) return {'error': 'cancelled'};
      final view = binding.renderViews.firstOrNull;
      final owner = view?.owner?.semanticsOwner;
      final root = owner?.rootSemanticsNode;
      if (view == null || (!elements && root == null))
        return {'error': 'tree_unavailable'};
      final query = _Query(args);
      if (elements) {
        final element = binding.rootElement;
        if (element == null) return {'error': 'tree_unavailable'};
        query.elements(element);
      } else {
        query.semantics(root!, Matrix4.identity());
      }
      if (query.overflow) return {'error': 'tree_limit'};
      final found = query.matches;
      final absent = action == 'wait' && args['absent'] == true;
      if ((found.isEmpty != absent) && clock.elapsedMilliseconds < timeout) {
        await Future<void>.delayed(const Duration(milliseconds: 100));
        continue;
      }
      if (action == 'inspect') return query.page();
      if (action == 'wait') {
        if (found.isEmpty != absent)
          return {'error': 'timeout', 'count': found.length};
        return query.page();
      }
      if (found.isEmpty) return {'error': 'not_found'};
      final index = args['index'] as int?;
      if (found.length > 1 && index == null)
        return {...query.page(), 'error': 'ambiguous'};
      if (index != null && (index < 0 || index >= found.length))
        return {'error': 'invalid_index'};
      final target = found[index ?? 0];
      if (cancelled()) return {'error': 'cancelled'};
      if (elements) {
        final element = query.selected[index ?? 0];
        if (action == 'showOnScreen') {
          await Scrollable.ensureVisible(element, alignment: 0.5);
        } else if (action == 'scrollTo' &&
            element is StatefulElement &&
            element.state is ScrollableState) {
          final pos = (element.state as ScrollableState).position;
          pos.jumpTo(
            (args['offset'] as num).toDouble().clamp(
              pos.minScrollExtent,
              pos.maxScrollExtent,
            ),
          );
        } else {
          return {'error': 'unsupported', 'node': target};
        }
      } else {
        // Flutter exposes setText only after the field gains focus. Recheck
        // the same id after layout instead of tapping a newly matched sibling.
        if (action == 'setText' &&
            target['role'] == 'textField' &&
            target['focused'] != true &&
            target['enabled'] != false &&
            (target['actions'] as List).contains('tap') &&
            !(target['actions'] as List).contains(action)) {
          if (args['text'] is! String || (args['text'] as String).length > 8192)
            return {'error': 'invalid_text'};
          final id = target['id'] as int;
          owner!.performAction(id, ui.SemanticsAction.tap);
          await _frame();
          if (cancelled()) return {'error': 'cancelled'};
          final node = owner.getSemanticsNode(id);
          if (node == null ||
              !node.getSemanticsData().hasAction(ui.SemanticsAction.setText) ||
              node.flagsCollection.isFocused != ui.Tristate.isTrue)
            return {'error': 'focus_failed'};
          owner.performAction(id, ui.SemanticsAction.setText, args['text']);
          return {'dispatched': action, 'id': id, 'frame': await _frame()};
        }
        final op = actions[action];
        if (op == null || !(target['actions'] as List).contains(action))
          return {'error': 'unsupported', 'node': target};
        if (target['enabled'] == false) return {'error': 'disabled'};
        Object? value;
        if (action == 'setText') {
          value = args['text'];
          if (value is! String || value.length > 8192)
            return {'error': 'invalid_text'};
        } else if (action == 'setSelection') {
          final base = args['base'], extent = args['extent'];
          if (base is! int ||
              extent is! int ||
              base < 0 ||
              extent < 0 ||
              base > (target['value'] as String? ?? '').length ||
              extent > (target['value'] as String? ?? '').length) {
            return {'error': 'invalid_range'};
          }
          value = {'base': base, 'extent': extent};
        }
        owner!.performAction(target['id'] as int, op, value);
      }
      return {
        'dispatched': action,
        'id': target['id'],
        'frame': await _frame(),
      };
    }
  }
}

abstract final class LauncherRenderClock {
  static FutureOr<void> Function(int frame, Duration elapsed)? callback;
}

class _Query {
  _Query(this.args);
  final Json args;
  final matches = <Json>[];
  final selected = <Element>[];
  int visited = 0;
  bool overflow = false;
  static String clip(String s) =>
      s.length <= 320 ? s : s.substring(0, 319) + '…';

  bool accept(Json row, List<int> path) {
    for (final field in [
      'id',
      'identifier',
      'label',
      'key',
      'type',
      'role',
      'enabled',
      'checked',
      'selected',
      'value',
      'focused',
    ]) {
      if (args.containsKey(field) && row[field] != args[field]) return false;
    }
    if (args['within'] != null && !path.contains(args['within'])) return false;
    if (args['contains'] != null &&
        !['label', 'value', 'hint'].any(
          (key) =>
              (row[key] as String? ?? '').contains(args['contains'] as String),
        ))
      return false;
    if (args['supports'] != null &&
        !(row['actions'] as List).contains(args['supports']))
      return false;
    matches.add(row);
    return true;
  }

  Json page() {
    final start = (args['start'] as int? ?? 0).clamp(0, matches.length);
    final limit = (args['limit'] as int? ?? 40).clamp(1, 100);
    final nodes = <Json>[];
    int size = 0;
    for (final row in matches.skip(start).take(limit)) {
      size += jsonEncode(row).length;
      if (size > 38000) break;
      nodes.add(row);
    }
    return {
      'count': matches.length,
      'nodes': nodes,
      if (start + nodes.length < matches.length) 'next': start + nodes.length,
    };
  }

  final ancestors = <int>[];
  static List<int> bounds(Rect r) => r.isFinite
      ? [r.left.round(), r.top.round(), r.right.round(), r.bottom.round()]
      : [];

  void semantics(SemanticsNode node, Matrix4 parent) {
    if (++visited > 12000 || ancestors.length > 500) {
      overflow = true;
      return;
    }
    final data = node.getSemanticsData();
    final flags = data.flagsCollection;
    if (flags.isHidden) return;
    final transform = parent.clone();
    if (node.transform != null) transform.multiply(node.transform!);
    final enabled = flags.isEnabled.toBoolOrNull();
    final selected = flags.isSelected.toBoolOrNull();
    final focused = flags.isFocused.toBoolOrNull();
    final toggled = flags.isToggled.toBoolOrNull();
    final checked = flags.isChecked;
    accept({
      'id': node.id,
      if (ancestors.isNotEmpty) 'parent': ancestors.last,
      'role': flags.isTextField
          ? 'textField'
          : flags.isButton
          ? 'button'
          : flags.isSlider
          ? 'slider'
          : toggled != null
          ? 'switch'
          : checked != ui.CheckedState.none
          ? 'checkbox'
          : data.role.name,
      if (data.identifier.isNotEmpty) 'identifier': clip(data.identifier),
      if (data.label.isNotEmpty) 'label': clip(data.label),
      if (data.hint.isNotEmpty) 'hint': clip(data.hint),
      if (flags.isObscured) 'obscured': true,
      if (!flags.isObscured && data.value.isNotEmpty) 'value': clip(data.value),
      if (enabled != null) 'enabled': enabled,
      if (selected != null) 'selected': selected,
      if (focused != null) 'focused': focused,
      if (toggled != null || checked != ui.CheckedState.none)
        'checked': toggled ?? (checked == ui.CheckedState.isTrue),
      'bounds': bounds(MatrixUtils.transformRect(transform, node.rect)),
      'actions': [
        for (final entry in LauncherAutomation.actions.entries)
          if (data.hasAction(entry.value)) entry.key,
      ],
    }, ancestors);
    if (node.mergeAllDescendantsIntoThisNode) return;
    ancestors.add(node.id);
    node.visitChildren((child) {
      semantics(child, transform);
      return !overflow;
    });
    ancestors.removeLast();
  }

  void elements(Element element) {
    if (++visited > 16000 || ancestors.length > 700) {
      overflow = true;
      return;
    }
    final widget = element.widget;
    if (widget is Offstage && widget.offstage) return;
    final id = identityHashCode(element);
    final key = widget.key;
    final text = widget is Text ? widget.data : null;
    final scroll =
        element is StatefulElement && element.state is ScrollableState
        ? element.state as ScrollableState
        : null;
    final render = element is RenderObjectElement ? element.renderObject : null;
    final row = <String, dynamic>{
      'id': id,
      'type': widget.runtimeType.toString(),
      if (ancestors.isNotEmpty) 'parent': ancestors.last,
      if (key is ValueKey<String> || key is ValueKey<int>)
        'key': clip((key as ValueKey).value.toString()),
      if (text != null) 'label': clip(text),
      if (render is RenderBox && render.hasSize && render.attached)
        'bounds': bounds(
          MatrixUtils.transformRect(
            render.getTransformTo(null),
            render.paintBounds,
          ),
        ),
      if (scroll != null && scroll.position.hasContentDimensions)
        'scroll': [
          scroll.position.pixels,
          scroll.position.minScrollExtent,
          scroll.position.maxScrollExtent,
        ].map((n) => n.isFinite ? n : null).toList(),
      'actions': ['showOnScreen', if (scroll != null) 'scrollTo'],
    };
    if (accept(row, ancestors)) selected.add(element);
    ancestors.add(id);
    element.visitChildren((child) {
      if (!overflow) elements(child);
    });
    ancestors.removeLast();
  }
}
