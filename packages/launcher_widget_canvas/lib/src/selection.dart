part of '../launcher_widget_canvas.dart';

/// Reusable single selection. Children are laid out again only on pointer up.
class WidgetSelection extends StatefulWidget {
  const WidgetSelection({
    super.key,
    required this.rect,
    required this.neighbors,
    required this.onChanged,
    this.onSelect,
    this.onEnd,
    this.onMoveEdge,
    this.onDragPoint,
    this.onTapItem,
    this.region,
    this.hitRects,
    this.autoScroll = true,
    this.lockAspect = false,
    this.snap = true,
    this.columns = 16,
    this.middle,
    this.color = const Color(0xff146c76),
  });

  /// Select a different item on pointer down. Return its bounds to let the
  /// same gesture drag it. Blank space remains available for scrolling.
  final Rect? Function(Offset point)? onSelect;
  final VoidCallback? onEnd;
  final ValueChanged<double>? onMoveEdge;
  final ValueChanged<Offset>? onDragPoint, onTapItem;
  final Rect? region;
  final List<Rect>? hitRects;
  final int columns;
  final double? middle;
  final Rect rect;
  final Iterable<Rect> neighbors;
  final bool lockAspect, snap, autoScroll;
  final Color color;
  final ValueChanged<Rect> onChanged;
  @override
  State<WidgetSelection> createState() => _SelectionState();
}

class _SelectionState extends State<WidgetSelection> {
  Rect? start;
  int? pointer;
  Offset? origin, corner;
  double? x, y;
  bool _moved = false;
  bool _center = true;
  EdgeSnaps? _edges;
  List<GapGuide> marks = const [];
  void rebase(Rect r, Offset point) {
    start = r;
    origin = point;
    corner = null;
    x = y = null;
    marks = const [];
    _edges = null;
  }

  Timer? _scroll;
  Offset? _last;
  Offset local(Offset global) =>
      (context.findRenderObject() as RenderBox).globalToLocal(global);

  void move(Offset global) {
    if (start == null) return;
    _last = global;
    final point = local(global);
    if (!_moved && (point - origin!).distance < 3) return;
    _moved = true;
    update(point);

    if (!widget.autoScroll) return;
    final box = context.findRenderObject() as RenderBox;
    final viewport = RenderAbstractViewport.maybeOf(box);
    final scroll = Scrollable.maybeOf(context, axis: Axis.vertical)?.position;
    if (viewport is! RenderBox || scroll == null) return;
    final dy = (viewport as RenderBox).globalToLocal(global).dy;
    final speed = dy < 36
        ? -5.0
        : dy > scroll.viewportDimension - 36
        ? 5.0
        : 0.0;
    if (speed == 0) {
      _scroll?.cancel();
      _scroll = null;
      return;
    }
    _scroll ??= Timer.periodic(const Duration(milliseconds: 16), (timer) {
      if (!mounted || start == null || !scroll.hasPixels) {
        timer.cancel();
        _scroll = null;
        return;
      }
      final to = (scroll.pixels + speed).clamp(
        scroll.minScrollExtent,
        scroll.maxScrollExtent,
      );
      if (to == scroll.pixels) return;
      scroll.jumpTo(to);
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && start != null) update(local(_last!));
      });
    });
  }

  @override
  void dispose() {
    _scroll?.cancel();
    super.dispose();
  }

  void begin(Offset pos, {bool moveOnly = false}) {
    var r = widget.rect;
    final corners = [r.topLeft, r.topRight, r.bottomLeft, r.bottomRight];
    final nearest = corners.reduce(
      (a, b) => (a - pos).distance < (b - pos).distance ? a : b,
    );
    corner =
        !moveOnly &&
            !centerGrip(r).contains(pos) &&
            (nearest - pos).distance <= math.min(24, r.shortestSide * .32)
        ? nearest
        : null;
    if (!moveOnly &&
        corner == null &&
        !r.contains(pos) &&
        widget.onSelect != null) {
      final other = widget.onSelect!(pos);
      if (other == null) return;
      r = other;
    }
    _center = centerGrip(r).contains(pos);
    _edges = null;
    _moved = false;
    origin = pos;
    start = r;
  }

  void update(Offset point) {
    if (start == null) return;
    final region = widget.region ?? (Offset.zero & context.size!);
    final offset = region.topLeft;
    final size = region.size;
    final neighbors = widget.neighbors.map((r) => r.shift(-offset));
    final snap = widget.snap
        ? math.min(5.0, size.width / widget.columns * .24)
        : 0.0;
    final change =
        CanvasGeometry(
          size,
          columns: widget.columns,
          middle: widget.middle,
        ).drag(
          start!.shift(-offset),
          point - origin!,
          corner: corner == null ? null : corner! - offset,
          neighbors: neighbors,
          snap: _center || corner != null ? snap : 0,
          heldX: x,
          heldY: y,
          ratio: widget.lockAspect ? start!.width / start!.height : null,
        );
    final edges = !_center && corner == null && snap > 0
        ? (_edges ??= EdgeSnaps(
            neighbors,
          )).move(change.rect, size, tolerance: snap)
        : null;
    final next = (edges?.rect ?? change.rect).shift(offset);
    final nx = edges?.x ?? change.x, ny = edges?.y ?? change.y;
    if (x != nx ||
        y != ny ||
        marks.isNotEmpty ||
        edges?.gaps.isNotEmpty == true) {
      setState(() {
        x = nx;
        y = ny;
        marks = edges?.gaps ?? const [];
      });
    }
    if (next != widget.rect) widget.onChanged(next);
    if (corner == null) {
      widget.onMoveEdge?.call(point.dx);
      widget.onDragPoint?.call(point);
    }
  }

  void end() {
    _scroll?.cancel();
    _scroll = null;
    pointer = null;
    setState(() {
      start = null;
      marks = const [];
      _edges = null;
      x = null;
      y = null;
    });
    widget.onEnd?.call();
  }

  @override
  Widget build(BuildContext context) => RawGestureDetector(
    behavior: HitTestBehavior.deferToChild,
    // A scrolling parent recognizes a vertical drag before a normal pan.
    // Claim only the editing surface, leaving the rest of the page scrollable.
    gestures: {
      EagerGestureRecognizer:
          GestureRecognizerFactoryWithHandlers<EagerGestureRecognizer>(
            EagerGestureRecognizer.new,
            (_) {},
          ),
    },
    child: Listener(
      behavior: HitTestBehavior.deferToChild,
      onPointerDown: (e) {
        if (pointer != null) return;
        if (start != null) return;
        begin(e.localPosition);
        if (start != null) pointer = e.pointer;
      },
      onPointerMove: (e) {
        if (pointer == e.pointer) move(e.position);
      },
      onPointerUp: (e) {
        if (pointer == e.pointer) {
          final tap = !_moved && corner == null;
          end();
          if (tap) widget.onTapItem?.call(e.localPosition);
        }
      },
      onPointerCancel: (e) {
        if (pointer == e.pointer) end();
      },
      child: CustomPaint(
        painter: _Guides(
          widget.rect,
          widget.color,
          x,
          y,
          widget.hitRects ??
              (widget.onSelect == null ? null : widget.neighbors.toList()),
          widget.region,
          marks,
          widget.snap,
          widget.columns,
          widget.middle,
        ),
      ),
    ),
  );
}

class _Guides extends CustomPainter {
  _Guides(
    this.rect,
    this.color,
    this.x,
    this.y,
    this.neighbors,
    this.region,
    this.marks,
    this.snap,
    this.columns,
    this.middle,
  );
  final List<Rect>? neighbors;
  final Rect? region;
  final List<GapGuide> marks;
  final bool snap;

  @override
  bool hitTest(Offset position) =>
      neighbors == null ||
      rect.contains(position) ||
      [
        rect.topLeft,
        rect.topRight,
        rect.bottomLeft,
        rect.bottomRight,
      ].any((p) => (p - position).distance <= 24) ||
      neighbors!.any((r) => r.contains(position));
  final int columns;
  final double? middle;
  final Rect rect;
  final Color color;
  final double? x, y;
  @override
  void paint(Canvas canvas, Size viewport) {
    canvas.save();
    final offset = region?.topLeft ?? Offset.zero;
    canvas.translate(offset.dx, offset.dy);
    final size = region?.size ?? viewport;
    final rect = this.rect.shift(-offset);
    final bounds = Offset.zero & size;
    canvas.clipRect(bounds);
    final mask = Path()
      ..fillType = PathFillType.evenOdd
      ..addRect(bounds)
      ..addRect(rect);
    canvas.drawPath(mask, Paint()..color = color.withValues(alpha: .055));
    // Hairline width stays one physical pixel inside a scaled launcher.
    final line = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = 0
      ..color = color.withValues(alpha: .52);
    canvas.drawRect(bounds, line);
    if (snap) {
      final cell = CanvasGeometry(size, columns: columns).cell;
      final clip = canvas.getLocalClipBounds().intersect(bounds);
      void grid(bool vertical, double from, double to) {
        for (int i = math.max(1, (from / cell).ceil()); i * cell < to; i++) {
          final v = cell * i;
          line.color = color.withValues(
            alpha: i % (columns ~/ 4) == 0
                ? .49
                : i.isEven
                ? .31
                : .18,
          );
          canvas.drawLine(
            vertical ? Offset(v, clip.top) : Offset(clip.left, v),
            vertical ? Offset(v, clip.bottom) : Offset(clip.right, v),
            line,
          );
        }
      }

      grid(true, clip.left, clip.right);
      grid(false, clip.top, clip.bottom);
      final mid = middle ?? size.height / 2;
      line.color = color.withValues(alpha: .68);
      canvas.drawLine(Offset(0, mid), Offset(size.width, mid), line);
      canvas.drawLine(
        Offset(size.width / 2, clip.top),
        Offset(size.width / 2, clip.bottom),
        line,
      );
      final grip = centerGrip(rect);
      canvas.drawRect(grip, Paint()..color = color.withValues(alpha: .09));
      canvas.drawRect(
        grip,
        line
          ..strokeWidth = 1
          ..color = color,
      );
      canvas.drawCircle(rect.center, 2.5, Paint()..color = color);
    }
    line
      ..color = color
      ..strokeWidth = 1.25;
    canvas.drawRect(rect.deflate(.625), line);
    line
      ..strokeWidth = 1
      ..color = const Color(0xffd04960);
    if (x != null)
      canvas.drawLine(Offset(x!, 0), Offset(x!, size.height), line);
    if (y != null) canvas.drawLine(Offset(0, y!), Offset(size.width, y!), line);
    for (final m in marks) {
      void mark(Offset a, Offset b) {
        final normal = a.dx == b.dx ? const Offset(5, 0) : const Offset(0, 5);
        final mid = (a + b) / 2;
        line.strokeWidth = 1.6;
        canvas.drawLine(a, b, line);
        for (final v in [a, b]) canvas.drawLine(v - normal, v + normal, line);
        canvas.drawCircle(mid, 7, Paint()..color = line.color);
        final white = Paint()
          ..color = const Color(0xffffffff)
          ..strokeWidth = 1.4;
        for (final dy in [-1.6, 1.6])
          canvas.drawLine(mid + Offset(-3.5, dy), mid + Offset(3.5, dy), white);
      }

      mark(m.a, m.b);
      mark(m.c, m.d);
    }
    for (final p in [
      rect.topLeft,
      rect.topRight,
      rect.bottomLeft,
      rect.bottomRight,
    ]) {
      final center = Offset(
        p.dx.clamp(
          math.min(8.0, size.width / 2),
          math.max(size.width / 2, size.width - 8),
        ),
        p.dy.clamp(
          math.min(8.0, size.height / 2),
          math.max(size.height / 2, size.height - 8),
        ),
      );
      canvas.drawCircle(center, 7, Paint()..color = color);
      canvas.drawCircle(center, 4, Paint()..color = const Color(0xffffffff));
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(_Guides old) =>
      region != old.region ||
      marks != old.marks ||
      columns != old.columns ||
      middle != old.middle ||
      snap != old.snap ||
      rect != old.rect ||
      color != old.color ||
      x != old.x ||
      y != old.y;
}
