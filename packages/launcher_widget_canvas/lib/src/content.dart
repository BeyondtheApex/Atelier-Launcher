part of '../launcher_widget_canvas.dart';

/// One stable, locally built card. The builder receives the current reading
/// order among local cards on this page (zero based) and whether the canvas is editing the collapsed layout.
class CanvasWidget {
  CanvasWidget({
    required this.id,
    required this.label,
    required this.size,
    required this.builder,
    this.icon = Icons.widgets_outlined,
    this.initiallyVisible = false,
    this.expandable = false,
    this.lockAspect = true,
  }) : assert(id != ''),
       assert(size.width > 0 && size.height > 0);
  final String id, label;
  final IconData icon;
  final Size size;
  final bool initiallyVisible, expandable, lockAspect;
  final Widget Function(BuildContext context, int index, bool editing) builder;
  String get handle => 'local:$id';
}

enum ContainerOverflow { expand, clip, scale }

class _Item {
  _Item.group(String id, String label)
    : group = id,
      groupLabel = label,
      local = null,
      native = null;
  final String? group, groupLabel;
  _Item.local(CanvasWidget value)
    : local = value,
      native = null,
      group = null,
      groupLabel = null;
  _Item.native(SystemWidgetPlacement value)
    : native = value,
      local = null,
      group = null,
      groupLabel = null;
  final SystemWidgetPlacement? native;
  final CanvasWidget? local;
  String get handle => group ?? local?.handle ?? native!.handle;
  String get label => groupLabel ?? local?.label ?? native!.label;
  bool get locked =>
      group == null &&
      (local?.lockAspect ??
          (!native!.horizontallyResizable && !native!.resizable));
  IconData get icon =>
      group != null ? Icons.select_all : local?.icon ?? Icons.android_outlined;
}

// Measure at the card's design width. The parent applies the user's scale
// afterwards. Only actual height changes schedule a canvas layout.
class _Measure extends SingleChildRenderObjectWidget {
  const _Measure({required this.changed, required super.child});
  final ValueChanged<double> changed;
  @override
  _HeightBox createRenderObject(BuildContext context) => _HeightBox(changed);
  @override
  void updateRenderObject(BuildContext context, _HeightBox box) =>
      box.changed = changed;
}

class _HeightBox extends RenderProxyBox {
  _HeightBox(this.changed);
  ValueChanged<double> changed;
  double? last;
  @override
  void performLayout() {
    super.performLayout();
    if (last == size.height) return;
    last = size.height;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (attached) changed(size.height);
    });
  }
}

CanvasStrings _strings(BuildContext context) =>
    Localizations.of<CanvasStrings>(context, CanvasStrings) ??
    CanvasStringsEn();

class _Optical {
  const _Optical(this.content, this.initial);
  final Rect content;
  // The normalized extent at enable time determines the provider's layout.
  // Separating it from the latest measured crop avoids a resize feedback loop.
  final Size initial;
  List<double> encode() => [
    content.left,
    content.top,
    content.right,
    content.bottom,
    initial.width,
    initial.height,
  ];
  static _Optical? decode(Object? row) {
    if (row is! List ||
        row.length != 6 ||
        !row.every((v) => v is num && v >= 0 && v <= 1))
      return null;
    final a = row.cast<num>().map((v) => v.toDouble()).toList();
    final rect = Rect.fromLTRB(a[0], a[1], a[2], a[3]);
    if (rect.shortestSide < .1 || a[4] < .1 || a[5] < .1) return null;
    return _Optical(rect, Size(a[4], a[5]));
  }
}
