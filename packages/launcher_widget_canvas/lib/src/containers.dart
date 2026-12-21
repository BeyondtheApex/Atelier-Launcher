part of '../launcher_widget_canvas.dart';

/// All saved rectangles are local to the containing page. The root overlay
/// uses canvas coordinates, including when a drag crosses a container.
extension _ContainerLayout on SystemWidgetCanvasState {
  String _owner(String? id) => _parents[id] ?? '';
  String get _scope => _owner(selected);
  Size _size(String id) => id.isEmpty ? _area : _layout[id]!.rect.size;
  Size get _available => _size(_scope);
  bool get _growing => _scope.isEmpty && widget.growVertically;
  int _depth(String id) {
    int depth = 0;
    while (id.isNotEmpty) {
      depth++;
      id = _owner(id);
    }
    return depth;
  }

  List<int> _pages(String id) {
    final raw = _layout;
    final values = {
      for (final e in raw.entries)
        if (_owner(e.key) == id) e.value.page,
      if (editing && id == _scope) _at[id] ?? 0,
    };
    return values.toList()..sort();
  }

  int _currentPage(String id) {
    final order = _pages(id);
    return order.contains(_at[id]) ? _at[id]! : order.firstOrNull ?? 0;
  }

  void _openPath(String id) {
    final raw = _layout;
    while (id.isNotEmpty) {
      _at[_owner(id)] = raw[id]!.page;
      id = _owner(id);
    }
  }

  bool _contains(String ancestor, String candidate) {
    while (candidate.isNotEmpty) {
      if (ancestor == candidate) return true;
      candidate = _owner(candidate);
    }
    return false;
  }

  void _restoreContainers(Map data) {
    if (editing) return;
    _modes.clear();
    _parents.clear();
    for (final e in data.entries) {
      if (e.key is! String || e.value is! Map) continue;
      final key = e.key as String;
      final row = e.value as Map;
      if (!key.startsWith('group:') || row['overflow'] == null) continue;
      _modes[key] =
          ContainerOverflow.values
              .where((v) => v.name == row['overflow'])
              .firstOrNull ??
          ContainerOverflow.expand;
    }
    // Ignore dangling or cyclic links, keeping their content accessible.
    for (final e in data.entries) {
      if (e.key is! String || e.value is! Map) continue;
      final id = e.key as String;
      final parent = e.value['parent'];
      if (parent is String &&
          _modes.containsKey(parent) &&
          !_contains(id, parent))
        _parents[id] = parent;
    }
  }

  List<_Item> get _siblings {
    final raw = _layout;
    return items
        .where(
          (i) =>
              _owner(i.handle) == _scope &&
              (selected == i.handle || raw[i.handle]?.page == page),
        )
        .toList();
  }

  bool _enabled(String id, CanvasGesture gesture, Size size) =>
      widget.gesturePolicy?.call(CanvasScope(id, _depth(id), size), gesture) ??
      true;

  Map<String, _Slot> _computeDisplay() {
    final raw = {
      ..._layout,
      if (editing) selected!: (page: page, rect: draft!),
    };
    _natural.clear();
    _frames.clear();
    _readingIndex.clear();
    final result = <String, _Slot>{};
    final children = <String, Map<int, List<_Item>>>{};
    for (final item in items) {
      final id = item.handle;
      if (!raw.containsKey(id)) continue;
      ((children[_owner(id)] ??= {})[raw[id]!.page] ??= []).add(item);
    }
    double layout(String id) {
      final groups = children[id];
      final size = id.isEmpty ? _area : raw[id]!.rect.size;
      double bottom = 0;
      if (groups != null)
        for (final group in groups.entries) {
          final base = <String, Rect>{}, heights = <String, double>{};
          final local = <_Item>[];
          for (final item in group.value) {
            final key = item.handle;
            final r = base[key] = raw[key]!.rect;
            if (item.group != null) {
              final h = layout(key);
              if (!editing && _modes[key] == ContainerOverflow.expand)
                heights[key] = h;
            } else if (item.local != null) {
              local.add(item);
              if (!editing && item.local!.expandable && _heights[key] != null) {
                heights[key] =
                    _heights[key]! * r.height / item.local!.size.height;
              }
            }
          }
          local.sort((a, b) {
            final x = base[a.handle]!, y = base[b.handle]!;
            return x.top != y.top
                ? x.top.compareTo(y.top)
                : x.left.compareTo(y.left);
          });
          for (final (i, item) in local.indexed) {
            _readingIndex[item.handle] = i;
          }
          final display = heights.isEmpty
              ? base
              : expandedLayout(base, heights);
          for (final e in display.entries) {
            result[e.key] = (page: group.key, rect: e.value);
            bottom = math.max(bottom, e.value.bottom);
          }
        }
      _natural[id] = math.max(size.height, bottom);
      return bottom;
    }

    layout('');
    void frames(String id, Offset offset, double scale) {
      final pages = children[id];
      if (pages == null) return;
      final visible = pages[_at[id]] ?? pages[pages.keys.reduce(math.min)]!;
      for (final item in visible) {
        final key = item.handle;
        final r = result[key]!.rect;
        final frame = _frames[key] =
            (offset + r.topLeft * scale) & (r.size * scale);
        if (item.group != null) {
          final factor = !editing && _modes[key] == ContainerOverflow.scale
              ? math.min(1.0, r.height / _natural[key]!)
              : 1.0;
          frames(
            key,
            frame.topLeft + Offset(frame.width * (1 - factor) / 2, 0),
            scale * factor,
          );
        }
      }
    }

    frames('', Offset.zero, 1);
    return result;
  }

  _Item? _hit(Offset point, {bool groupsOnly = false}) {
    final hits = items.reversed.where((i) {
      final id = i.handle;
      if (groupsOnly &&
          (i.group == null ||
              _contains(selected!, id) ||
              _contains(id, selected!)))
        return false;
      if (_frames[id]?.contains(point) != true) return false;
      for (
        var parent = _owner(id);
        parent.isNotEmpty;
        parent = _owner(parent)
      ) {
        if (_frames[parent]?.contains(point) != true) return false;
      }
      return true;
    });
    _Item? best;
    for (final hit in hits) {
      if (best == null ||
          _depth(hit.handle) > _depth(best.handle) ||
          (_depth(hit.handle) == _depth(best.handle) &&
              hit.group != null &&
              best.group != null &&
              _frames[hit.handle]!.size.area < _frames[best.handle]!.size.area))
        best = hit;
    }
    return best;
  }

  void _scaleChildren(String parent, Size before, Size after) {
    if (!_modes.containsKey(parent) || before == after) return;
    final scale = math.min(
      after.width / before.width,
      after.height / before.height,
    );
    final offset = Offset(
      (after.width - before.width * scale) / 2,
      (after.height - before.height * scale) / 2,
    );
    final raw = _layout;
    for (final e
        in raw.entries.where((e) => _owner(e.key) == parent).toList()) {
      final r = e.value.rect;
      final next = (offset + r.topLeft * scale) & (r.size * scale);
      _staged[e.key] = (page: e.value.page, rect: next);
      _scaleChildren(e.key, r.size, next.size);
    }
  }

  void _moveInto(String dest, {Offset? finger}) {
    if (!editing || _contains(selected!, dest) || _scope == dest) return;
    final id = selected!;
    final from = _frames[_scope]?.topLeft ?? Offset.zero;
    final to = _frames[dest]?.topLeft ?? Offset.zero;
    final target = _size(dest);
    final grow = dest.isEmpty && widget.growVertically;
    final old = draft!;
    final scale = math.min(
      1.0,
      math.min(
        target.width / old.width,
        grow ? 1.0 : target.height / old.height,
      ),
    );
    final size = old.size * scale;
    final center = (finger ?? (old.center + from)) - to;
    final rect =
        CanvasGeometry(
          Size(
            target.width,
            grow
                ? math.max(_editingHeight, center.dy + size.height)
                : target.height,
          ),
        ).contain(
          Rect.fromCenter(
            center: center,
            width: size.width,
            height: size.height,
          ),
          minimum: 0,
        );
    final targetPage = _currentPage(dest);
    _mutate(() {
      _resetEdge();
      _scaleChildren(id, old.size, rect.size);
      if (dest.isEmpty) {
        _parents.remove(id);
      } else {
        _parents[id] = dest;
      }
      _at[dest] = targetPage;
      _staged[id] = (page: targetPage, rect: rect);
      final active = current!;
      items.remove(active);
      items.add(active);
      draft = preview = rect;
      if (finger != null)
        _selection.currentState?.rebase(rect.shift(to), finger);
    });
  }

  Widget _region(String id, Size size, Map<String, _Slot> display) {
    final order = _pages(id);
    final shown = _currentPage(id);
    final scope = CanvasScope(id, _depth(id), size);
    final enabled =
        widget.allowPageSwipe && _enabled(id, CanvasGesture.swipe, size);
    Widget content(int p) {
      final children = items
          .where((i) => _owner(i.handle) == id && display[i.handle]?.page == p)
          .toList();
      // Resolve overlapping peer containers by area. Keep ordinary widgets
      // in their user-defined layers and use hit-test order for swipe priority.
      final groups = children.where((i) => i.group != null).toList();
      if (groups.length > 1) {
        final order = {for (final (i, e) in groups.indexed) e.handle: i};
        groups.sort((a, b) {
          final byArea = display[b.handle]!.rect.size.area.compareTo(
            display[a.handle]!.rect.size.area,
          );
          return byArea == 0
              ? order[a.handle]!.compareTo(order[b.handle]!)
              : byArea;
        });
        int k = 0;
        for (int i = 0; i < children.length; i++) {
          if (children[i].group != null) children[i] = groups[k++];
        }
      }
      return Stack(
        key: ValueKey(p),
        fit: StackFit.expand,
        clipBehavior: Clip.hardEdge,
        children: [
          for (final item in children)
            if (item.group != null)
              _container(item, display[item.handle]!.rect, display)
            else
              _surface(item, display[item.handle]!.rect),
        ],
      );
    }

    if (editing || order.length < 2) return content(shown);
    final index = order.indexOf(shown);
    void select(int i) {
      if (!mounted ||
          editing ||
          i < 0 ||
          i >= order.length ||
          _at[id] == order[i])
        return;
      _mutate(() => _at[id] = order[i]);
      if (id.isEmpty) widget.onPageChanged?.call(i);
      widget.onScopePageChanged?.call(scope, i);
    }

    final pages = CanvasPages._(
      scope: scope,
      index: index,
      count: order.length,
      size: size,
      enabled: enabled,
      buildPage: (i) => content(order[i]),
      select: select,
    );
    if (widget.pagerBuilder != null)
      return widget.pagerBuilder!(context, pages);
    final controller = _controller(id, order);
    return PageView.builder(
      key: ValueKey((id, order.join(','))),
      controller: controller,
      scrollDirection: widget.pageAxis,
      reverse: widget.reversePages,
      allowImplicitScrolling: true,
      physics: enabled
          ? const ClampingScrollPhysics()
          : const NeverScrollableScrollPhysics(),
      itemCount: order.length,
      onPageChanged: select,
      itemBuilder: (context, i) {
        final child = pages.buildPage(i);
        final transition = widget.pageTransitionBuilder;
        return _CanvasPage(
          child: AnimatedBuilder(
            animation: controller,
            child: child,
            builder: (c, child) {
              final position =
                  controller.hasClients &&
                      controller.position.hasContentDimensions
                  ? controller.page
                  : null;
              final distance = i - (position ?? index.toDouble());
              return TickerMode(
                enabled: distance.abs() < 1,
                child: transition?.call(c, distance, child!) ?? child!,
              );
            },
          ),
        );
      },
    );
  }

  Widget _container(_Item item, Rect r, Map<String, _Slot> display) {
    final id = item.handle;
    final natural = _natural[id]!;
    final resizing = editing && selected == id && preview!.size != r.size;
    final scale =
        !editing && _modes[id] == ContainerOverflow.scale && natural > r.height;
    final size = resizing
        ? preview!.size
        : scale
        ? Size(r.width, natural)
        : r.size;
    Widget body = _region(id, size, display);
    if (scale || resizing)
      body = FittedBox(
        alignment: resizing ? Alignment.center : Alignment.topCenter,
        child: SizedBox.fromSize(size: size, child: body),
      );
    final color = Theme.of(context).colorScheme.primary;
    final empty = _pages(id).isEmpty;
    return Positioned.fromRect(
      key: ValueKey(id),
      rect: r,
      child: ClipRect(
        child: Stack(
          fit: StackFit.expand,
          children: [
            body,
            if (editing || empty)
              IgnorePointer(
                child: DecoratedBox(
                  decoration: BoxDecoration(
                    color: color.withValues(alpha: .035),
                    border: Border.all(
                      color: color.withValues(alpha: .55),
                      width: 1,
                    ),
                  ),
                ),
              ),
            if (empty)
              Center(
                child: FittedBox(
                  fit: BoxFit.scaleDown,
                  child: TextButton.icon(
                    onPressed: () {
                      edit(item);
                      choose();
                    },
                    icon: const Icon(Icons.add),
                    label: Text(_strings(context).addInside),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

extension on Size {
  double get area => width * height;
}
