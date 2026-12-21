import 'dart:math' as math;
import 'dart:ui';

import 'package:launcher_sdk/launcher_sdk.dart';

/// All coordinates are local logical pixels. Grid lines are never required.
class CanvasGeometry {
  const CanvasGeometry(this.size, {this.columns = 16, this.middle});
  final int columns;
  final double? middle;

  static int columnsFor(double displayedWidth, double screenWidth) {
    final fraction = displayedWidth / screenWidth;
    return fraction >= .75
        ? 16
        : fraction >= .375
        ? 8
        : 4;
  }

  final Size size;

  // Use the width for both axes. Growing a page must never move a guide.

  double get cell => size.width / columns;

  /// Only nearby lines can win. Keep drag cost independent of page length.
  List<double> _guides(
    double extent,
    List<double> edges,
    Iterable<double> others,
  ) {
    final last = (extent / cell).floor();
    return [
      0,
      extent,
      for (final edge in edges) (edge / cell).round().clamp(0, last) * cell,
      ...others,
    ];
  }

  Size suggested(SystemWidgetProvider p) {
    double span(int cells, int dp) =>
        (cells > 0 ? cells : ((dp + 30) / 80).ceil()).clamp(1, 4) *
        size.width /
        4;
    final w = span(p.targetColumns, p.defaultWidth);
    final h = span(p.targetRows, p.defaultHeight);
    final scale = math.min(1.0, size.height / h);
    return Size(math.max(48, w * scale), math.max(48, h * scale));
  }

  Rect contain(Rect rect, {double minimum = 48}) {
    final w = rect.width
        .clamp(math.min(minimum, size.width), size.width)
        .toDouble();
    final h = rect.height
        .clamp(math.min(minimum, size.height), size.height)
        .toDouble();
    return Rect.fromLTWH(
      rect.left.clamp(0.0, size.width - w),
      rect.top.clamp(0.0, size.height - h),
      w,
      h,
    );
  }

  /// Try existing edges first. Never move another item to make room.
  Rect? place(Size wanted, Iterable<Rect> occupied) {
    final xs = {0.0, for (final r in occupied) r.right}.toList()..sort();
    final ys = {0.0, for (final r in occupied) r.bottom}.toList()..sort();
    for (final y in ys) {
      for (final x in xs) {
        final rect = (Offset(x, y) & wanted);
        if (rect.right <= size.width &&
            rect.bottom <= size.height &&
            !occupied.any((other) => other.overlaps(rect)))
          return rect;
      }
    }
    return null;
  }

  /// A growing page fills gaps first, then appends at the content bottom.
  Rect append(Size wanted, Iterable<Rect> occupied) {
    final bottom = occupied.fold<double>(0, (b, r) => math.max(b, r.bottom));
    return CanvasGeometry(Size(size.width, bottom + wanted.height))
            .place(wanted, occupied) ??
        Rect.fromLTWH(0, bottom, wanted.width, wanted.height);
  }

  /// Insert a row at a clean boundary. Close only a band previously
  /// occupied exclusively by the moving item. Keep the other gaps intact.
  Map<String, Rect> insertRow(
    Map<String, Rect> layout,
    String id,
    String reference, {
    required bool below,
  }) {
    final moving = layout[id]!;
    final rest = Map.of(layout)..remove(id);
    if (!rest.values.any(
      (r) => r.top < moving.bottom - .001 && r.bottom > moving.top + .001,
    )) {
      rest.updateAll(
        (_, r) =>
            r.top >= moving.bottom - .001 ? r.translate(0, -moving.height) : r,
      );
    }
    final target = rest[reference]!;
    var cut = below ? target.bottom : target.top;
    // If another column straddles this boundary, keep its row together.
    final rows = rest.values.toList()
      ..sort(
        (a, b) => below ? a.top.compareTo(b.top) : b.bottom.compareTo(a.bottom),
      );
    for (final r in rows) {
      if (r.top < cut - .001 && r.bottom > cut + .001)
        cut = below ? r.bottom : r.top;
    }
    rest.updateAll(
      (_, r) => r.top >= cut - .001 ? r.translate(0, moving.height) : r,
    );
    rest[id] =
        Offset(
          (target.center.dx - moving.width / 2).clamp(
            0.0,
            math.max(0.0, size.width - moving.width),
          ),
          cut,
        ) &
        moving.size;
    return rest;
  }

  /// Explicit alignment for precise layouts, independent of snap tolerance.
  Rect alignTo(Rect r, Rect other, String mode, {bool lockAspect = false}) {
    final delta = switch (mode) {
      'left' => Offset(other.left - r.left, 0),
      'right' => Offset(other.right - r.right, 0),
      'top' => Offset(0, other.top - r.top),
      'bottom' => Offset(0, other.bottom - r.bottom),
      'middle' => Offset(0, other.center.dy - r.center.dy),
      'center' => Offset(other.center.dx - r.center.dx, 0),
      _ => null,
    };
    if (delta != null) return contain(r.shift(delta), minimum: 0);
    final ratio = r.width / r.height;
    var w = mode == 'height' ? r.width : other.width;
    var h = mode == 'width' ? r.height : other.height;
    if (lockAspect) {
      if (mode == 'height') {
        w = h * ratio;
      } else {
        h = w / ratio;
      }
      final factor = math.min(size.width / w, size.height / h);
      final scale = math.min(factor, math.max(1.0, 48 / math.min(w, h)));
      w *= scale;
      h *= scale;
    }
    return contain(r.topLeft & Size(w, h));
  }

  /// [corner] is null for translation, otherwise one of the four corners.
  ({Rect rect, double? x, double? y}) drag(
    Rect start,
    Offset delta, {
    Offset? corner,
    required Iterable<Rect> neighbors,
    double snap = 5,
    double? ratio,
    double? heldX,
    double? heldY,
  }) {
    final left = corner?.dx == start.left, top = corner?.dy == start.top;
    final anchor = Offset(
      left ? start.right : start.left,
      top ? start.bottom : start.top,
    );
    if (corner != null) {
      final sx = left ? -1.0 : 1.0, sy = top ? -1.0 : 1.0;
      final maxW = left ? anchor.dx : size.width - anchor.dx;
      final maxH = top ? anchor.dy : size.height - anchor.dy;
      final minW = math.min(48.0, maxW), minH = math.min(48.0, maxH);
      final rawW = start.width + delta.dx * sx;
      final rawH = start.height + delta.dy * sy;
      // Project a locked resize first so the line search uses the actual
      // moving corner, even when the finger is well off the diagonal.
      double w, h;
      double lower = minW, limit = maxW;
      if (ratio != null) {
        limit = math.min(maxW, maxH * ratio);
        lower = math.min(limit, math.max(minW, minH * ratio));
        w = ((rawW * ratio + rawH) * ratio / (ratio * ratio + 1))
            .clamp(lower, limit)
            .toDouble();
        h = w / ratio;
      } else {
        w = rawW.clamp(minW, maxW).toDouble();
        h = rawH.clamp(minH, maxH).toDouble();
      }
      final xs = _guides(
        size.width,
        [anchor.dx + sx * w],
        [
          for (final r in neighbors) ...[r.left, r.right],
        ],
      );
      final ys = _guides(
        size.height,
        [anchor.dy + sy * h],
        [
          middle ?? size.height / 2,
          for (final r in neighbors) ...[r.top, r.bottom],
        ],
      );
      double? target(
        List<double> guides,
        double anchor,
        double sign,
        double length,
        double min,
        double max,
      ) {
        double? best;
        var distance = snap;
        for (final guide in guides) {
          final candidate = (guide - anchor) * sign;
          final d = (candidate - length).abs();
          if (candidate >= min &&
              candidate <= max &&
              snap > 0 &&
              d <= distance) {
            best = candidate;
            distance = d;
          }
        }
        return best;
      }

      // A captured line has a slightly larger release radius. This prevents
      // touch noise from toggling between a nearby edge and a grid line.
      double? held(
        double? line,
        double anchor,
        double sign,
        double length,
        double min,
        double max,
        double scale,
      ) {
        if (snap <= 0 || line == null) return null;
        final value = (line - anchor) * sign;
        if (value < min ||
            value > max ||
            (value - length).abs() * scale > snap * 1.45)
          return null;
        return value;
      }

      if (ratio != null) {
        final scale = math.sqrt(1 + 1 / (ratio * ratio));
        final keep =
            held(heldX, anchor.dx, sx, w, lower, limit, scale) ??
            held(
              heldY == null ? null : heldY * ratio,
              anchor.dy * ratio,
              sy,
              w,
              lower,
              limit,
              scale,
            );
        final wx = target(xs, anchor.dx, sx, w, lower, limit);
        final hy = target(
          ys,
          anchor.dy,
          sy,
          w / ratio,
          lower / ratio,
          limit / ratio,
        );
        final wy = hy == null ? null : hy * ratio;
        final chosen = wx == null
            ? wy
            : wy == null
            ? wx
            : (wx - w).abs() <= (wy - w).abs()
            ? wx
            : wy;
        if (keep != null) {
          w = keep;
        } else if (chosen != null &&
            (chosen - w).abs() * math.sqrt(1 + 1 / (ratio * ratio)) <= snap)
          w = chosen;
        h = w / ratio;
      } else {
        w =
            held(heldX, anchor.dx, sx, w, minW, maxW, 1) ??
            target(xs, anchor.dx, sx, w, minW, maxW) ??
            w;
        h =
            held(heldY, anchor.dy, sy, h, minH, maxH, 1) ??
            target(ys, anchor.dy, sy, h, minH, maxH) ??
            h;
      }
      final point = anchor + Offset(w * sx, h * sy);
      double? match(double value, List<double> lines) =>
          snap > 0 && lines.any((v) => (v - value).abs() < .001) ? value : null;
      return (
        rect: Rect.fromPoints(anchor, point),
        x: match(point.dx, xs),
        y: match(point.dy, ys),
      );
    }
    // Translating a small optical crop must never enlarge it.
    final moved =
        Offset(
          (start.left + delta.dx).clamp(
            0.0,
            math.max(0.0, size.width - start.width),
          ),
          (start.top + delta.dy).clamp(
            0.0,
            math.max(0.0, size.height - start.height),
          ),
        ) &
        start.size;
    if (snap <= 0) return (rect: moved, x: null, y: null);
    // The grip is the center. Only resize gestures use the outer edges.
    (double, double?) align(
      double low,
      double high,
      double extent,
      List<double> others,
      double? held,
    ) {
      final center = (low + high) / 2;
      bool reachable(double d) => low + d >= -1e-8 && high + d <= extent + 1e-8;
      final axis = others.first;
      final guides = _guides(extent, [center], others);
      // A near-coincident grid line must not hide the canvas center.
      // Exact hits always win, even over a previously captured line.
      if (guides.any((g) => (g - center).abs() < 1e-8)) return (0, center);
      final toAxis = axis - center;
      if (toAxis.abs() <= math.min(2.5, snap) && reachable(toAxis))
        return (toAxis, axis);
      if (held != null &&
          (held - center).abs() <= snap * 1.45 &&
          reachable(held - center))
        return (held - center, held);
      double? target;
      double shift = 0;
      for (final guide in guides) {
        final d = guide - center;
        if (d.abs() > snap || !reachable(d)) continue;
        if (target == null || d.abs() < shift.abs()) {
          target = guide;
          shift = d;
        }
      }
      return (shift, target);
    }

    final (dx, x) = align(moved.left, moved.right, size.width, [
      size.width / 2,
      for (final r in neighbors) r.center.dx,
    ], heldX);
    final (dy, y) = align(moved.top, moved.bottom, size.height, [
      middle ?? size.height / 2,
      for (final r in neighbors) r.center.dy,
    ], heldY);
    return (rect: moved.shift(Offset(dx, dy)), x: x, y: y);
  }

  List<double> encode(Rect rect) => [
    rect.left / size.width,
    rect.top / size.height,
    rect.width / size.width,
    rect.height / size.height,
  ];
  Rect? decode(Object? data, {bool grow = false, double minimum = 48}) {
    if (data is! List ||
        data.length != 4 ||
        !data.every((v) => v is num && v.isFinite))
      return null;
    final n = data.cast<num>();
    if (n[2] <= 0 || n[3] <= 0) return null;
    final rect = Rect.fromLTWH(
      n[0] * size.width,
      n[1] * size.height,
      n[2] * size.width,
      n[3] * size.height,
    );
    if (!rect.isFinite || rect.bottom > 1000000) return null;
    if (grow)
      return CanvasGeometry(
        Size(size.width, math.max(size.height, rect.bottom)),
      ).contain(rect, minimum: minimum);
    return contain(rect, minimum: minimum);
  }
}

/// Let responsive providers reflow inside their limits. For smaller slots,
/// scale the entire native surface, including its touch coordinates.
Size widgetHostSize(SystemWidgetPlacement item, Size slot) {
  double bounded(double value, int min, int max) => value.clamp(
    min.toDouble(),
    max >= min ? max.toDouble() : double.infinity,
  );
  final w = item.horizontallyResizable
      ? bounded(slot.width, item.minimumDisplayWidth, item.maxWidth)
      : math.max(slot.width, item.defaultWidth.toDouble());
  final h = item.resizable
      ? bounded(slot.height, item.minHeight, item.maxHeight)
      : math.max(slot.height, item.defaultHeight.toDouble());
  if (!item.horizontallyResizable && !item.resizable) {
    // Reserve room for the default host insets and large system fonts.
    // Keep one native size even as the user scales a fixed design.
    final scale = math.max(
      (item.defaultWidth * 1.5 + 16) / slot.width,
      (item.defaultHeight * 1.5 + 16) / slot.height,
    );
    return slot * scale;
  }
  return Size(w, h);
}

/// Compute transient growth in reading order. Preserve intentional overlaps,
/// gaps and independent columns. A spanning row inherits the largest offset.
Map<String, Rect> expandedLayout(
  Map<String, Rect> base,
  Map<String, double> heights,
) {
  final entries = base.entries.toList()
    ..sort((a, b) => a.value.top.compareTo(b.value.top));
  final result = <String, Rect>{};
  for (final entry in entries) {
    final r = entry.value;
    double shift = 0;
    for (final previous in result.entries) {
      final before = base[previous.key]!;
      if (before.bottom <= r.top + .001 &&
          before.left < r.right - .001 &&
          before.right > r.left + .001) {
        shift = math.max(shift, previous.value.bottom - before.bottom);
      }
    }
    result[entry.key] =
        Offset(r.left, r.top + shift) &
        Size(r.width, math.max(r.height, heights[entry.key] ?? 0));
  }
  return result;
}

/// Map normalized Android content bounds between texture and visible slot.
Rect visibleWidgetRect(Rect frame, Rect content) => Rect.fromLTWH(
  frame.left + content.left * frame.width,
  frame.top + content.top * frame.height,
  content.width * frame.width,
  content.height * frame.height,
);

Rect widgetTextureRect(Rect visible, Rect content) {
  final width = visible.width / content.width,
      height = visible.height / content.height;
  return Rect.fromLTWH(
    visible.left - content.left * width,
    visible.top - content.top * height,
    width,
    height,
  );
}

Rect centerGrip(Rect r) => Rect.fromCenter(
  center: r.center,
  width: r.width * .5,
  height: r.height * .5,
);

typedef GapGuide = ({Offset a, Offset b, Offset c, Offset d});
typedef EdgeMove = ({Rect rect, double? x, double? y, List<GapGuide> gaps});

/// Candidate intervals are computed once for a drag, not on every move.
/// A vertical gutter can be reused horizontally and vice versa.
class EdgeSnaps {
  EdgeSnaps(Iterable<Rect> neighbors) : rects = neighbors.toList() {
    for (final vertical in [false, true]) {
      final list = [for (final r in rects) _project(r, vertical)]
        ..sort((a, b) => a.left.compareTo(b.left));
      for (int i = 0; i < list.length; i++) {
        final a = list[i];
        // A wide item can face several narrower ones across different gaps.
        // Once a strip is occluded it cannot form a gap to a farther item.
        var strips = [(a.top, a.bottom)];
        for (final b in list.skip(i + 1)) {
          if (strips.isEmpty) break;
          if (b.right <= a.right) continue;
          final space = b.left - a.right;
          final next = <(double, double)>[];
          for (final strip in strips) {
            final lo = math.max(strip.$1, b.top),
                hi = math.min(strip.$2, b.bottom);
            if (hi <= lo) {
              next.add(strip);
              continue;
            }
            if (space > .001) {
              final mid = (lo + hi) / 2;
              gaps.putIfAbsent(
                space,
                () => (
                  _point(a.right, mid, vertical),
                  _point(b.left, mid, vertical),
                ),
              );
            }
            if (strip.$1 < lo) next.add((strip.$1, lo));
            if (strip.$2 > hi) next.add((hi, strip.$2));
          }
          strips = next;
        }
      }
    }
    widths = gaps.keys.toList()..sort();
  }
  final List<Rect> rects;
  final gaps = <double, (Offset, Offset)>{};
  late final List<double> widths;
  Rect _project(Rect r, bool flip) =>
      flip ? Rect.fromLTRB(r.top, r.left, r.bottom, r.right) : r;
  Offset _point(double x, double y, bool flip) =>
      flip ? Offset(y, x) : Offset(x, y);
  double? _nearest(double value) {
    if (widths.isEmpty) return null;
    int i = 0, j = widths.length;
    while (i < j) {
      final m = (i + j) ~/ 2;
      if (widths[m] < value) {
        i = m + 1;
      } else {
        j = m;
      }
    }
    if (i == 0) return widths.first;
    if (i == widths.length || value - widths[i - 1] < widths[i] - value)
      return widths[i - 1];
    return widths[i];
  }

  EdgeMove move(Rect raw, Size bounds, {double tolerance = 5}) {
    final marks = <GapGuide>[];
    (double, double?) axis(bool vertical) {
      final r = _project(raw, vertical);
      final limit = vertical ? bounds.height : bounds.width;
      double best = tolerance, shift = 0;
      double? guide;
      GapGuide? mark;
      void consider(double delta, double line, [GapGuide? gap]) {
        if (delta.abs() > best ||
            r.left + delta < -.001 ||
            r.right + delta > limit + .001)
          return;
        if (guide != null && delta.abs() == best && gap != null) return;
        best = delta.abs();
        shift = delta;
        guide = line;
        mark = gap;
      }

      for (final other in rects) {
        final ref = _project(other, vertical);
        for (final edge in [ref.left, ref.right]) {
          consider(edge - r.left, edge);
          consider(edge - r.right, edge);
        }
        final lo = math.max(r.top, ref.top),
            hi = math.min(r.bottom, ref.bottom);
        if (hi <= lo) continue;
        final after = r.center.dx > ref.center.dx;
        final anchor = after ? ref.right : ref.left;
        final edge = after ? r.left : r.right;
        final width = _nearest((edge - anchor).abs());
        if (width == null) continue;
        final target = anchor + (after ? width : -width);
        final original = gaps[width]!;
        consider(target - edge, target, (
          a: original.$1,
          b: original.$2,
          c: _point(anchor, (lo + hi) / 2, vertical),
          d: _point(target, (lo + hi) / 2, vertical),
        ));
      }
      if (mark != null) marks.add(mark!);
      return (shift, guide);
    }

    final x = axis(false), y = axis(true);
    return (rect: raw.translate(x.$1, y.$1), x: x.$2, y: y.$2, gaps: marks);
  }
}
