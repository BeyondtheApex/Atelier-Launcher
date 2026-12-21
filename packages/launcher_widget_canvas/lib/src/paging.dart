part of '../launcher_widget_canvas.dart';

/// Signed distance in pages from the viewport center. Zero is fully visible.
/// With the standard pager, positive values denote later pages in the list.
typedef CanvasPageTransitionBuilder = Widget Function(
  BuildContext context,
  double distance,
  Widget page,
);

/// Replaces the standard PageView, including its gesture recognizers.
typedef CanvasPagerBuilder = Widget Function(
  BuildContext context,
  CanvasPages pages,
);

/// Snapshot passed to a custom pager. Indices are dense and zero-based.
/// Mount each page at most once: it contains real Android host views.
class CanvasPages {
  const CanvasPages._({
    required this.index,
    required this.scope,
    required this.count,
    required this.size,
    required this.enabled,
    required this.buildPage,
    required this.select,
  });

  final int index, count;
  final CanvasScope scope;
  final Size size;

  /// Do not register swipe recognizers when disabled.
  final bool enabled;
  final Widget Function(int index) buildPage;
  final ValueChanged<int> select;

  /// For a custom deck, retain one subtree per page. List the exposed pages
  /// back to front. Hidden pages keep their layout but do not paint or tick.
  Widget stack({
    required List<int> visible,
    required Widget Function(int index, Widget page) wrap,
  }) {
    assert(visible.toSet().length == visible.length);
    final shown = visible.toSet();
    return Stack(
      fit: StackFit.expand,
      children: [
        for (final i in [
          for (var i = 0; i < count; i++)
            if (!shown.contains(i)) i,
          ...visible,
        ])
          _CanvasVisibility(
            key: ValueKey(i),
            visible: shown.contains(i),
            child: wrap(i, buildPage(i)),
          ),
      ],
    );
  }
}

/// The root has an empty id and depth zero. For swipe conflicts, disable
/// the child to yield to an enclosing pager or disable the parent instead.
class CanvasScope {
  const CanvasScope(this.id, this.depth, this.size);
  final String id;
  final int depth;
  final Size size;
}

enum CanvasGesture { swipe, edge, enter }

typedef CanvasGesturePolicy = bool Function(
  CanvasScope scope,
  CanvasGesture gesture,
);
