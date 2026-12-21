part of '../launcher_widget_canvas.dart';

/// A profile's widget collection. The supplied area excludes the toolbar.
/// One instance owns the profile's live views.
class SystemWidgetCanvas extends StatefulWidget {
  const SystemWidgetCanvas({
    super.key,
    required this.area,
    this.widgets = const [],
    this.systemWidgets = true,
    this.displayWidth,
    this.manageOnOpen = false,
    this.visible = true,
    this.storageKey = 'widgetCanvas.v1',
    this.onEdit,
    this.onEditingChanged,
    this.allowPageSwipe = true,
    this.allowEdgePaging = true,
    this.allowAutoScroll = true,
    this.onPageChanged,
    this.pageAxis = Axis.horizontal,
    this.reversePages = false,
    this.pageTransitionBuilder,
    this.pagerBuilder,
    this.gesturePolicy,
    this.onScopePageChanged,
    this.showEmpty = true,
    this.growVertically = false,
  });

  /// Reset only registered cards. Preserve system bindings, relative offsets
  /// and pages when the project restores its defaults.
  static Future<void> resetWidgets({
    String storageKey = 'widgetCanvas.v1',
  }) async {
    const storage = LauncherStorage.profile();
    final raw = (await storage.read(keys: [storageKey])).values[storageKey];
    if (raw is! String) return;
    final data = jsonDecode(raw);
    if (data is! Map || data['_mixed'] != true) return;
    data.removeWhere((key, _) => key.toString().startsWith('local:'));
    data.remove('_mixed');
    data.remove('_layers');
    final rows = data.values
        .whereType<Map>()
        .where(
          (r) =>
              r['parent'] == null &&
              r['page'] is int &&
              r['rect'] is List &&
              r['rect'].length == 4 &&
              r['rect'][1] is num,
        )
        .toList();
    if (rows.isNotEmpty) {
      final page = rows.map((r) => r['page'] as int).reduce(math.min);
      final first = rows.where((r) => r['page'] == page);
      final y = first
          .map((r) => (r['rect'][1] as num).toDouble())
          .reduce(math.min);
      for (final row in first) {
        row['rect'][1] -= y;
      }
    }
    await storage.writeBatch({storageKey: jsonEncode(data)});
  }

  final bool showEmpty;
  final List<CanvasWidget> widgets;
  final bool systemWidgets, manageOnOpen;

  /// Actual screen-space width when an ancestor applies a transform.
  final double? displayWidth;

  /// Use area.height as a coordinate unit and grow inside a vertical scroll view.
  final bool growVertically;
  final Size area;

  /// Hide without disposing live views. Keep the canvas mounted in its parent.
  final bool visible;
  final String storageKey;
  final VoidCallback? onEdit;
  final ValueChanged<bool>? onEditingChanged;
  final ValueChanged<int>? onPageChanged;
  final bool allowPageSwipe, allowEdgePaging, allowAutoScroll;

  /// Direction and presentation of the built-in PageView.
  final Axis pageAxis;
  final bool reversePages;
  final CanvasPageTransitionBuilder? pageTransitionBuilder;

  /// Replace browsing, including gestures. Editing remains owned by the canvas.
  final CanvasPagerBuilder? pagerBuilder;
  final CanvasGesturePolicy? gesturePolicy;
  final void Function(CanvasScope scope, int index)? onScopePageChanged;
  @override
  State<SystemWidgetCanvas> createState() => SystemWidgetCanvasState();
}

typedef _Slot = ({int page, Rect rect});

class SystemWidgetCanvasState extends State<SystemWidgetCanvas>
    with WidgetsBindingObserver {
  static const store = LauncherStorage.profile();
  StreamSubscription<void>? changes;
  List<_Item> items = [];
  late Size _area = widget.area;
  int _columns = 16;
  bool _loaded = false;
  bool _refreshOnShow = false;
  late ValueListenable<TickerModeData> _panel;
  bool _manageOnOpen = false;
  Map _memory = const {};
  final _heights = <String, double>{};
  final _optical = <String, _Optical>{};
  Map<String, _Optical> _beforeOptical = {};
  List<String> _beforeOrder = [];
  final _detecting = <String>{};
  double _middle = 0;
  double? _measuredWidth;
  void _measureWidth() {
    if (!mounted || !editing || widget.displayWidth != null) return;
    final box = _surfaceKey.currentContext?.findRenderObject() as RenderBox?;
    if (box == null || !box.attached || !box.hasSize) return;
    final width =
        (box.localToGlobal(Offset(box.size.width, 0)) -
                box.localToGlobal(Offset.zero))
            .distance;
    if (!width.isFinite || width <= 0) return;
    if (_measuredWidth == null || (width - _measuredWidth!).abs() > .01) {
      setState(() => _measuredWidth = width);
    }
  }

  final _parents = <String, String>{};
  final _modes = <String, ContainerOverflow>{};
  final _at = <String, int>{};
  Map<String, String> _oldParents = {};
  Map<String, ContainerOverflow> _oldModes = {};
  Map<String, int> _oldAt = {};
  final _frames = <String, Rect>{};
  final _natural = <String, double>{};
  Rect _regionRect = Rect.zero;
  void _mutate(VoidCallback fn) => setState(fn);
  void _snapshot() {
    _initialPage = _currentPage('');
    _beforeOrder = items.map((i) => i.handle).toList();
    _beforeOptical = Map.of(_optical);
    _oldParents = Map.of(_parents);
    _oldModes = Map.of(_modes);
    _oldAt = Map.of(_at);
  }

  String? parentOf(String id) => _parents[id];
  int pageOf(String id) => _currentPage(id);
  ContainerOverflow? overflowOf(String id) => _modes[id];

  void _sortLayers(Iterable<String> order) {
    final byKey = {for (final i in items) i.handle: i};
    items = [
      for (final k in {...order, ...byKey.keys})
        if (byKey.containsKey(k)) byKey[k]!,
    ];
  }

  final _surfaceKey = GlobalKey();
  // Preserve native view identity when entering/leaving the pager.
  final _liveKeys = <String, GlobalKey>{};
  final _selection = GlobalKey<_SelectionState>();
  final _overlay = OverlayPortalController();
  Timer? _edgeTimer;
  String? _hover;
  Rect? _shade;
  bool _turned = false;
  bool _picking = false;
  final _controllers = <String, ({PageController controller, String order})>{};
  PageController _controller(String id, List<int> order) {
    final signature = order.join(',');
    final old = _controllers[id];
    if (old?.order == signature) return old!.controller;
    if (old != null)
      WidgetsBinding.instance.addPostFrameCallback(
        (_) => old.controller.dispose(),
      );
    final controller = PageController(
      initialPage: math.max(0, order.indexOf(_currentPage(id))),
      keepPage: false,
    );
    _controllers[id] = (controller: controller, order: signature);
    return controller;
  }

  void _clearControllers() {
    final old = _controllers.values.toList();
    _controllers.clear();
    WidgetsBinding.instance.addPostFrameCallback((_) {
      for (final e in old) {
        e.controller.dispose();
      }
    });
  }

  void showPage(int index, {String container = ''}) {
    final order = _pages(container);
    if (editing || index < 0 || index >= order.length) return;
    final pager = _controllers[container]?.controller;
    if (widget.pagerBuilder == null && pager?.hasClients == true) {
      pager!.animateToPage(
        index,
        duration: const Duration(milliseconds: 240),
        curve: Curves.easeOutCubic,
      );
    } else {
      if (_currentPage(container) == order[index]) return;
      setState(() => _at[container] = order[index]);
      if (container.isEmpty) widget.onPageChanged?.call(index);
      widget.onScopePageChanged?.call(
        CanvasScope(container, _depth(container), _size(container)),
        index,
      );
    }
  }

  /// Return the root deck and every nested deck to its first page.
  ///
  /// Layout, widget identities and native bindings are preserved.
  void resetPageProgress() {
    if (editing || pending) return;
    final resets = <(String, int)>[];
    for (final id in ['', ..._modes.keys]) {
      final order = _pages(id);
      if (order.isEmpty) continue;
      final previous = _currentPage(id);
      _at[id] = order.first;
      final controller = _controllers[id]?.controller;
      if (widget.pagerBuilder == null && controller?.hasClients == true) {
        controller!.jumpToPage(0);
      }
      if (previous != order.first) resets.add((id, order.first));
    }
    if (resets.isEmpty) return;
    final idle = _controllers.entries
        .where((entry) => !entry.value.controller.hasClients)
        .toList();
    for (final entry in idle) {
      _controllers.remove(entry.key);
    }
    for (final entry in idle) {
      entry.value.controller.dispose();
    }
    setState(() {});
    for (final (id, page) in resets) {
      final order = _pages(id);
      final index = order.indexOf(page);
      if (id.isEmpty) widget.onPageChanged?.call(index);
      widget.onScopePageChanged?.call(
        CanvasScope(id, _depth(id), _size(id)),
        index,
      );
    }
  }

  double _editingHeight = 0;
  final slots = <String, _Slot>{};
  int generation = 0;
  int get page => _at[_scope] ?? 0;
  set page(int value) => _at[_scope] = value;
  String? error;
  // Pending positions survive selection changes and provider refreshes.
  final _staged = <String, _Slot>{};
  Map<String, _Slot> get _layout =>
      _staged.isEmpty ? slots : {...slots, ..._staged};
  String? selected;
  final _added = <String>{};
  int _initialPage = 0;
  bool pending = false, snap = true;
  Rect? draft, preview;
  CanvasGeometry get geometry => CanvasGeometry(_area, columns: _columns);
  bool get editing => selected != null;
  _Item? get current => items.where((i) => i.handle == selected).firstOrNull;
  List<int> get pages => _pages(_scope);
  Iterable<Rect> occupied(int p, {String? except}) => _layout.entries
      .where(
        (e) => _owner(e.key) == _scope && e.key != except && e.value.page == p,
      )
      .map((e) => e.value.rect);

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    assert(
      widget.widgets.map((w) => w.id).toSet().length == widget.widgets.length,
    );
    _manageOnOpen = widget.manageOnOpen;
    _panel = TickerMode.getValuesNotifier(context)..addListener(_flushRefresh);
    _listen();
  }

  @override
  void activate() {
    super.activate();
    _panel.removeListener(_flushRefresh);
    _panel = TickerMode.getValuesNotifier(context)..addListener(_flushRefresh);
    _flushRefresh();
  }

  // Keep the initial prewarm, but collapse external changes and app resumes
  // while hidden. Listening directly avoids rebuilding the board on each flip.
  void _invalidate() {
    _refreshOnShow = true;
    _flushRefresh();
  }

  void _flushRefresh() {
    if (!_refreshOnShow ||
        !widget.visible ||
        !_panel.value.enabled ||
        pending) {
      return;
    }
    unawaited(refresh());
  }

  void _listen() {
    changes?.cancel();
    if (widget.systemWidgets) {
      changes = LauncherWidgets.changes.listen(
        (_) => _invalidate(),
        onError: showError,
      );
    }
    refresh();
  }

  @override
  void didUpdateWidget(SystemWidgetCanvas old) {
    super.didUpdateWidget(old);
    if ((old.pagerBuilder == null) != (widget.pagerBuilder == null))
      _clearControllers();
    if (!widget.allowEdgePaging && _hover?.startsWith("edge:") == true)
      _resetEdge();
    // Refresh builder closures and labels without rebuilding native bindings.
    final locals = {for (final w in widget.widgets) w.handle: w};
    assert(locals.length == widget.widgets.length);
    if (old.storageKey != widget.storageKey) {
      if (editing) {
        for (final handle in _added) {
          unawaited(_discard(handle));
        }
        stopEditing();
      }
      _at.clear();
      _clearControllers();
      _memory = const {};
      _loaded = false;
    }
    if (old.systemWidgets != widget.systemWidgets ||
        old.storageKey != widget.storageKey) {
      _listen();
    } else if (old.widgets.length != widget.widgets.length ||
        old.widgets.asMap().entries.any((e) {
          final w = widget.widgets[e.key];
          return w.id != e.value.id ||
              w.initiallyVisible != e.value.initiallyVisible;
        })) {
      refresh();
    }
    for (final (i, item) in items.indexed) {
      if (item.local != null && locals.containsKey(item.handle))
        items[i] = _Item.local(locals[item.handle]!);
    }
    if (old.visible != widget.visible) _flushRefresh();
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final t = _strings(context);
    for (final (i, item) in items.indexed) {
      if (item.group != null)
        items[i] = _Item.group(
          item.handle,
          '${t.group} ${_modes.keys.toList().indexOf(item.handle) + 1}',
        );
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) _invalidate();
  }

  @override
  void dispose() {
    _panel.removeListener(_flushRefresh);
    _edgeTimer?.cancel();
    for (final e in _controllers.values) {
      e.controller.dispose();
    }
    changes?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    if (!pending) {
      for (final key in _added) {
        _discard(key);
      }
    }
    super.dispose();
  }

  Future<void> _discard(String handle) async {
    if (handle.startsWith("local:") || handle.startsWith("group:")) return;
    try {
      await LauncherWidgets.release(handle);
    } on PlatformException catch (e) {
      debugPrint('Widget release: ${e.code}');
    }
  }

  void showError(Object e) {
    if (mounted)
      setState(
        () =>
            error = e is PlatformException ? e.message ?? e.code : e.toString(),
      );
  }

  _Slot allocate(_Item entry, {String dest = ''}) {
    final area = _size(dest);
    final geo = CanvasGeometry(area);
    final p = _currentPage(dest);
    final grow = dest.isEmpty && widget.growVertically;
    final layout = _layout;
    Iterable<Rect> taken(int page) => layout.entries
        .where((e) => e.value.page == page && _owner(e.key) == dest)
        .map((e) => e.value.rect);
    final item = entry.native;
    Size wanted;
    if (item != null) {
      wanted = geo.suggested(item);
      if (item.resizable &&
          item.height != item.defaultHeight &&
          item.height > 60) {
        wanted = Size(
          wanted.width,
          item.height.toDouble().clamp(
            math.min(area.height, 48.0),
            area.height,
          ),
        );
      }
    } else {
      final size =
          entry.local?.size ??
          Size(
            area.width,
            math.min(area.height, math.max(48.0, area.width * .5)),
          );
      wanted =
          size *
          math.min(
            1.0,
            math.min(
              area.width / size.width,
              grow ? 1.0 : area.height / size.height,
            ),
          );
    }
    if (grow) return (page: p, rect: geo.append(wanted, taken(p)));
    final factor = math.min(
      1.0,
      math.min(area.width / wanted.width, area.height / wanted.height),
    );
    wanted = wanted * factor;
    for (final n in {p, ..._pages(dest)}) {
      final r = geo.place(wanted, taken(n));
      if (r != null) return (page: n, rect: r);
    }
    return (
      page: (_pages(dest).lastOrNull ?? -1) + 1,
      rect: Offset.zero & wanted,
    );
  }

  void populate(List<SystemWidgetPlacement> list, Map data) {
    final design = data['_design'];
    if (!editing) {
      _area =
          design is List &&
              design.length == 2 &&
              design.every(
                (n) => n is num && n.isFinite && n >= 48 && n <= 100000,
              )
          ? Size(design[0].toDouble(), design[1].toDouble())
          : (_loaded ? _area : widget.area);
      _optical.clear();
    }
    _restoreContainers(data);
    final first = data['_mixed'] != true;
    final layers = data['_layers'];
    final order = editing
        ? items.map((i) => i.handle).toList()
        : layers is List
        ? layers.whereType<String>()
        : const <String>[];
    items = [
      for (final w in widget.widgets)
        if ((first ? w.initiallyVisible : data.containsKey(w.handle)) ||
            _added.contains(w.handle))
          _Item.local(w),
      for (final n in list) _Item.native(n),
      for (final (i, id) in _modes.keys.indexed)
        _Item.group(id, '${_strings(context).group} ${i + 1}'),
    ];
    _sortLayers(order);

    // Until first save a widget may only have its automatically allocated
    // position. A refresh must not reallocate it around its own draft.
    final original = editing ? Map.of(slots) : const <String, _Slot>{};
    slots.clear();
    for (final item in items) {
      final row = data[item.handle];
      if (row is! Map || row['page'] is! int || (row['page'] as int) < 0)
        continue;
      if (!editing && item.native != null) {
        final optical = _Optical.decode(row['optical']);
        if (optical != null) _optical[item.handle] = optical;
      }
      final rect = geometry.decode(
        row['rect'],
        grow: widget.growVertically || _owner(item.handle).isNotEmpty,
        minimum: data['_mixed'] == true ? 1 : 48,
      );
      if (rect != null)
        slots[item.handle] = (page: row['page'] as int, rect: rect);
    }
    // Before explicit pages, overflow was automatic. Stack those pages once,
    // keeping the relative positions within each previous page intact.
    if (widget.growVertically && data['_manualPages'] != true) {
      double y = 0;
      for (final p
          in (slots.values.map((s) => s.page).toSet().toList()..sort())) {
        final group = slots.entries.where((e) => e.value.page == p).toList();
        final bottom = group.map((e) => e.value.rect.bottom).reduce(math.max);
        for (final e in group) {
          slots[e.key] = (page: 0, rect: e.value.rect.shift(Offset(0, y)));
        }
        y += bottom;
      }
      if (!editing) page = 0;
    }
    // Migrate the former Today list as a prefix on the first page only.
    // Keep every existing relative offset and all explicit page IDs.
    if (first && widget.growVertically && widget.widgets.isNotEmpty) {
      final home =
          slots.entries
              .where((e) => _owner(e.key).isEmpty)
              .map((e) => e.value.page)
              .fold<int?>(null, (v, p) => v == null ? p : math.min(v, p)) ??
          0;
      double y = 0;
      for (final i in items.where(
        (i) => i.local != null && !_added.contains(i.handle),
      )) {
        final d = i.local!.size;
        final size = d * math.min(1.0, _area.width / d.width);
        slots[i.handle] = (page: home, rect: Offset(0, y) & size);
        y += size.height;
      }
      for (final n in items.where(
        (i) => i.local == null && _owner(i.handle).isEmpty,
      )) {
        final s = slots[n.handle];
        if (s != null && s.page == home)
          slots[n.handle] = (page: home, rect: s.rect.shift(Offset(0, y)));
      }
    }
    for (final item in items) {
      final before = original[item.handle];
      if (before != null) slots.putIfAbsent(item.handle, () => before);
    }
    for (final item in items) {
      slots.putIfAbsent(item.handle, () => allocate(item));
    }
    _liveKeys.removeWhere((key, _) => !slots.containsKey(key));
    _staged.removeWhere((key, _) => !slots.containsKey(key));
    _added.removeWhere((key) => !slots.containsKey(key));
    if (editing && !slots.containsKey(selected)) _resumeOrStop();

    for (final id in ['', ..._modes.keys]) {
      _at[id] = _currentPage(id);
    }
    _loaded = true;
    if (_manageOnOpen) {
      _manageOnOpen = false;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) manage();
      });
    }
    error = null;
  }

  Future<void> refresh() async {
    if (pending) return;
    _refreshOnShow = false;
    final id = ++generation;
    try {
      List<SystemWidgetPlacement> list = const [];
      PlatformException? unavailable;
      if (widget.systemWidgets) {
        try {
          list = await LauncherWidgets.list();
        } on PlatformException catch (e) {
          if (widget.widgets.isEmpty || _loaded) rethrow;
          unavailable = e;
        }
      }
      if (!mounted || id != generation) return;
      final raw = widget.systemWidgets || LauncherHost.available
          ? (await store.read(keys: [widget.storageKey]))
                .values[widget.storageKey]
          : null;
      if (!mounted || id != generation) return;
      Map data = _memory;
      if (raw is String) {
        try {
          final json = jsonDecode(raw);
          if (json is Map) data = json;
        } on FormatException {
          /* old layout */
        }
      }
      setState(() {
        populate(list, data);
        if (unavailable != null) {
          error = unavailable.message ?? unavailable.code;
          _loaded = false;
        }
      });
    } on PlatformException catch (e) {
      if (id == generation) showError(e);
    }
  }

  Future<void> persist(
    Map<String, _Slot> layout, {
    bool removing = false,
  }) async {
    final parents = removing && editing ? _oldParents : _parents;
    final modes = removing && editing ? _oldModes : _modes;
    final optics = removing && editing ? _beforeOptical : _optical;
    final layers = removing && editing
        ? _beforeOrder
        : items.map((i) => i.handle);
    final data = {
      '_manualPages': true,
      '_mixed': true,
      '_design': [_area.width, _area.height],
      '_layers': [
        for (final id in layers)
          if (layout.containsKey(id)) id,
      ],
      for (final e in layout.entries)
        e.key: {
          'page': e.value.page,
          if (parents[e.key] != null) 'parent': parents[e.key],
          if (modes[e.key] != null) 'overflow': modes[e.key]!.name,
          'rect': geometry.encode(e.value.rect),
          if (optics[e.key] != null) 'optical': optics[e.key]!.encode(),
        },
    };
    if (widget.systemWidgets || LauncherHost.available) {
      await store.writeBatch({widget.storageKey: jsonEncode(data)});
    }
    if (!widget.systemWidgets && !LauncherHost.available) _memory = data;
  }

  Future<void> run(Future<void> Function() action) async {
    if (pending) return;
    setState(() {
      pending = true;
      error = null;
      generation++;
    });
    try {
      await action();
    } on PlatformException catch (e) {
      if (e.code != 'cancelled') showError(e);
    } finally {
      if (mounted) {
        setState(() => pending = false);
        _flushRefresh();
      }
    }
  }

  Future<void> manage() => _manage();

  Future<void> choose({String? container}) async {
    if (_picking || pending) return;
    if (!_loaded) {
      await refresh();
      if (!mounted || !_loaded || _picking) return;
    }
    _picking = true;
    Object? result;
    try {
      result = await _pick(
        context,
        local: widget.widgets,
        used: slots.keys.toSet(),
        system: widget.systemWidgets,
        groups: true,
      );
    } finally {
      _picking = false;
    }
    if (!mounted || result == null) return;
    if (result is CanvasWidget && slots.containsKey(result.handle)) {
      final handle = result.handle;
      edit(items.firstWhere((i) => i.handle == handle));
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _revealSelection();
      });
      return;
    }
    await run(() async {
      final dest = container ?? current?.group ?? _scope;
      if (dest.isNotEmpty && !_modes.containsKey(dest)) return;
      final item = result is ContainerOverflow
          ? _Item.group(
              'group:${DateTime.now().microsecondsSinceEpoch}',
              '${_strings(context).group} ${_modes.length + 1}',
            )
          : result is CanvasWidget
          ? _Item.local(result)
          : _Item.native(
              await LauncherWidgets.bind(result as SystemWidgetProvider),
            );
      if (!mounted) {
        await _discard(item.handle);
        return;
      }
      if (editing) _staged[selected!] = (page: page, rect: draft!);
      if (!editing) _snapshot();
      items = [...items, item];
      if (item.group != null) _modes[item.handle] = ContainerOverflow.expand;
      if (dest.isNotEmpty) _parents[item.handle] = dest;
      slots[item.handle] = allocate(item, dest: dest);
      edit(item, isNew: true);
    });
  }

  void edit(_Item item, {bool isNew = false}) {
    if (selected == item.handle) return;
    _detecting.clear();
    final slot = _layout[item.handle]!;
    final switching = editing;
    if (switching) {
      _resetEdge();
      _staged[selected!] = (page: page, rect: draft!);
    } else if (!isNew) {
      _snapshot();
    }
    setState(() {
      selected = item.handle;
      _openPath(item.handle);
      if (isNew) _added.add(item.handle);
      draft = preview = slot.rect;
    });
    final height =
        math.max(_area.height, math.max(_bottom, slot.rect.bottom)) + 120;
    _editingHeight = switching ? math.max(_editingHeight, height) : height;
    if (!switching) {
      _clearControllers();
      _overlay.show();
      widget.onEdit?.call();
      widget.onEditingChanged?.call(true);
    }
    if (isNew)
      WidgetsBinding.instance.addPostFrameCallback((_) {
        _revealSelection();
      });
  }

  void _revealSelection() {
    if (!mounted || !editing || !widget.allowAutoScroll) return;
    final box = _surfaceKey.currentContext?.findRenderObject() as RenderBox?;
    final scroll = Scrollable.maybeOf(context, axis: Axis.vertical)?.position;
    final viewport = box == null ? null : RenderAbstractViewport.maybeOf(box);
    if (box == null ||
        scroll == null ||
        viewport == null ||
        !scroll.hasContentDimensions)
      return;
    final dest = viewport
        .getOffsetToReveal(box, .5, rect: _frames[selected] ?? draft)
        .offset;
    scroll.animateTo(
      dest.clamp(scroll.minScrollExtent, scroll.maxScrollExtent),
      duration: const Duration(milliseconds: 220),
      curve: Curves.easeOutCubic,
    );
  }

  void stopEditing() {
    _resetEdge();
    _holdStart = null;
    if (_overlay.isShowing) _overlay.hide();
    selected = null;
    _added.clear();
    _detecting.clear();
    if (mounted) widget.onEditingChanged?.call(false);
    _staged.clear();
    draft = preview = null;
    for (final id in ['', ..._modes.keys]) {
      _at[id] = _currentPage(id);
    }
  }

  void _resumeOrStop() {
    final previous = _staged.keys.lastOrNull;
    if (previous == null) {
      stopEditing();
      if (!pages.contains(page)) page = pages.lastOrNull ?? 0;
      return;
    }
    final slot = _staged[previous]!;
    selected = previous;
    _openPath(previous);
    draft = preview = slot.rect;
    _editingHeight =
        math.max(_area.height, math.max(_bottom, draft!.bottom)) + 120;
  }

  void forget(String key) {
    _parents.remove(key);
    _modes.remove(key);
    _at.remove(key);
    _liveKeys.remove(key);
    slots.remove(key);
    _staged.remove(key);
    items = items.where((i) => i.handle != key).toList();
    if (key == selected) _resumeOrStop();
  }

  Future<void> cancel() => run(() async {
    for (final added in _added.toList()) {
      if (!added.startsWith("local:") && !added.startsWith("group:"))
        await LauncherWidgets.release(added);
      _added.remove(added);
      _staged.remove(added);
      _liveKeys.remove(added);
      slots.remove(added);
      items = items.where((i) => i.handle != added).toList();
    }
    _modes
      ..clear()
      ..addAll(_oldModes);
    _parents
      ..clear()
      ..addAll(_oldParents);
    _at
      ..clear()
      ..addAll(_oldAt);
    _sortLayers(_beforeOrder);
    _optical
      ..clear()
      ..addAll(_beforeOptical);
    stopEditing();
    page = pages.contains(_initialPage) ? _initialPage : pages.firstOrNull ?? 0;
  });

  Future<void> save() => run(() async {
    final next = {..._layout, selected!: (page: page, rect: draft!)};
    await persist(next);
    slots.addAll(next);
    stopEditing();
  });

  Future<void> action(_Item item, String op) async {
    if (op.startsWith('select:')) {
      final target = items
          .where((i) => i.handle == op.substring(7))
          .firstOrNull;
      if (target != null) edit(target);
      return;
    }
    if (op.startsWith('overflow:') && item.group != null) {
      setState(
        () => _modes[item.handle] = ContainerOverflow.values.byName(
          op.substring(9),
        ),
      );
      return;
    }
    if (op.startsWith('align:')) {
      final parts = op.split(':');
      final ref = parts.skip(2).join(':');
      final reference = ref.isEmpty
          ? Offset.zero & Size(_available.width, _middle * 2)
          : _layout[ref]?.rect;
      if (reference == null) return;
      if (_growing &&
          ref.isNotEmpty &&
          (parts[1] == 'above' || parts[1] == 'below')) {
        final reordered = geometry.insertRow(
          {
            for (final e in _layout.entries)
              if (_owner(e.key) == _scope && e.value.page == page)
                e.key: e.value.rect,
            selected!: draft!,
          },
          selected!,
          ref,
          below: parts[1] == 'below',
        );
        setState(() {
          for (final entry in reordered.entries) {
            if (entry.key != selected)
              _staged[entry.key] = (page: page, rect: entry.value);
          }
          draft = preview = reordered[selected];
          _editingHeight = math.max(
            _editingHeight,
            math.max(_bottom, draft!.bottom) + 120,
          );
        });
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) _revealSelection();
        });
        return;
      }
      final bounds = _growing
          ? Size(
              _available.width,
              math.max(
                _editingHeight,
                reference.bottom + draft!.height + reference.height,
              ),
            )
          : _available;
      final aligned = CanvasGeometry(bounds)
          .alignTo(draft!, reference, parts[1], lockAspect: item.locked);
      setState(() {
        _scaleChildren(item.handle, draft!.size, aligned.size);
        draft = preview = aligned;
        if (_growing)
          _editingHeight = math.max(_editingHeight, aligned.bottom + 100);
      });
      return;
    }
    if (op == 'new') {
      _changePage(pages.last + 1);
      return;
    }
    if (op.startsWith('page:')) {
      _changePage(int.parse(op.substring(5)));
      return;
    }
    if (op == 'snap') {
      setState(() => snap = !snap);
      return;
    }
    if (op == 'optical') {
      setState(() {
        final optical = _optical.remove(item.handle);
        if (optical == null) {
          if (!_detecting.remove(item.handle)) _detecting.add(item.handle);
        } else {
          final frame = widgetTextureRect(draft!, optical.content);
          draft = preview = CanvasGeometry(
            Size(
              _available.width,
              _growing ? _editingHeight : _available.height,
            ),
          ).contain(frame);
        }
      });
      return;
    }
    if (op == 'up' || op == 'down') {
      final siblings = _siblings;
      final index = siblings.indexWhere((e) => e.handle == item.handle);
      if (index < 0) return;
      final next = index + (op == 'up' ? -1 : 1);
      if (next == siblings.length && _scope.isNotEmpty) {
        _moveInto(_owner(_scope));
        return;
      }
      if (next >= 0 && next < siblings.length) {
        final target = items.indexOf(siblings[next]);
        setState(
          () => items.insert(
            target,
            items.removeAt(items.indexOf(siblings[index])),
          ),
        );
      }
      return;
    }
    if (op == 'remove' &&
        item.group != null &&
        (_parents.containsValue(item.handle) ||
            _oldParents.containsValue(item.handle)))
      return;
    if (op == 'remove' &&
        !_added.contains(item.handle) &&
        !await _confirmRemoval(item))
      return;
    if (!mounted) return;
    await run(() async {
      switch (op) {
        case 'remove':
          if (item.native != null) await LauncherWidgets.release(item.handle);
          final wasNew = _added.remove(item.handle);
          _optical.remove(item.handle);
          _beforeOptical.remove(item.handle);
          _oldModes.remove(item.handle);
          _oldParents.remove(item.handle);
          forget(item.handle);
          if (!wasNew)
            await persist({
              for (final e in slots.entries)
                if (!_added.contains(e.key)) e.key: e.value,
            }, removing: true);
        case 'configure':
          await LauncherWidgets.configure(item.handle);
        case 'bind':
          final n = item.native!;
          final provider = n.user < 0
              ? await pickSystemWidget(context, component: n.component)
              : n;
          if (provider != null && mounted)
            await LauncherWidgets.bind(provider, handle: item.handle);
      }
    });
    if (mounted && error == null) await refresh();
  }

  double get _bottom => occupied(
    page,
    except: selected,
  ).fold<double>(0, (v, r) => math.max(v, r.bottom));

  void _resetEdge() {
    _edgeTimer?.cancel();
    _hover = null;
    _shade = null;
    _turned = false;
  }

  void _changePage(int target, {bool dragging = false}) {
    if (target == page || !editing) return;
    setState(() {
      page = target;
      final bounds = occupied(page, except: selected);
      if (!dragging) {
        final geo = CanvasGeometry(_available);
        draft = preview = _growing
            ? geo.append(draft!.size, bounds)
            : geo.place(draft!.size, bounds) ?? draft;
      }
      _staged[selected!] = (page: target, rect: draft!);
      _editingHeight =
          math.max(_area.height, math.max(_bottom, draft!.bottom)) + 120;
    });
    if (!dragging)
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _revealSelection();
      });
  }

  void _watch(Offset point) {
    final r = _regionRect;
    final dest = _hit(point, groupsOnly: true);
    final vertical = widget.pageAxis == Axis.vertical;
    final pos = vertical ? point.dy - r.top : point.dx - r.left;
    final extent = vertical ? r.height : r.width;
    final band = math.min(22.0, extent * .2);
    final direction =
        (pos < band
            ? -1
            : pos > extent - band
            ? 1
            : 0) *
        (widget.reversePages ? -1 : 1);
    void dwell(String token, Rect rect, VoidCallback fn) {
      if (_hover == token || _turned) return;
      _resetEdge();
      setState(() {
        _hover = token;
        _shade = rect;
      });
      _edgeTimer = Timer(const Duration(milliseconds: 550), () {
        if (!mounted || !editing || _hover != token) return;
        setState(() {
          _shade = null;
          _hover = null;
        });
        fn();
        _turned = token.startsWith('edge:');
      });
    }

    if (dest != null &&
        _frames[dest.handle]!.deflate(5).contains(point) &&
        _enabled(
          dest.handle,
          CanvasGesture.enter,
          _frames[dest.handle]!.size,
        )) {
      dwell(dest.handle, _frames[dest.handle]!, () {
        final state = _selection.currentState;
        final finger = state?._last == null
            ? point
            : state!.local(state._last!);
        _moveInto(dest.handle, finger: finger);
      });
      return;
    }
    if (direction != 0 &&
        widget.allowEdgePaging &&
        r.inflate(12).contains(point) &&
        _enabled(_scope, CanvasGesture.edge, r.size)) {
      final order = pages;
      final index = order.indexOf(page) + direction;
      if (index >= 0 &&
          (index < order.length ||
              occupied(page, except: selected).isNotEmpty)) {
        final target = index < order.length ? order[index] : order.last + 1;
        final end = pos > extent / 2;
        dwell(
          'edge:$direction',
          vertical
              ? Rect.fromLTWH(
                  r.left,
                  end ? r.bottom - band : r.top,
                  r.width,
                  band,
                )
              : Rect.fromLTWH(
                  end ? r.right - band : r.left,
                  r.top,
                  band,
                  r.height,
                ),
          () {
            final state = _selection.currentState;
            if (state != null) {
              final finger = state._last == null
                  ? point
                  : state.local(state._last!);
              state.rebase(draft!.shift(_regionRect.topLeft), finger);
            }
            _changePage(target, dragging: true);
          },
        );
        return;
      }
    }
    if (_hover != null || _turned) setState(_resetEdge);
  }

  void _hold(LongPressStartDetails d) {
    if (pending || !_loaded) return;
    if (editing) {
      choose(
        container: _hit(d.localPosition, groupsOnly: true)?.group ?? _scope,
      );
      return;
    }
    final hit = _hit(d.localPosition);
    if (hit == null) {
      choose();
      return;
    }
    edit(hit);
    _holdStart = d.globalPosition;
  }

  Offset? _holdStart;
  void _continueHold(LongPressMoveUpdateDetails d) {
    final state = _selection.currentState;
    if (state == null || _holdStart == null) return;
    if (state.start == null)
      state.begin(state.local(_holdStart!), moveOnly: true);
    state.move(d.globalPosition);
  }

  Widget _editingOverlay(Color color) {
    final offset = _regionRect.topLeft;
    return Positioned.fill(
      child: WidgetSelection(
        key: _selection,
        region: _regionRect,
        rect: draft!.shift(offset),
        hitRects: _frames.values.toList(),
        neighbors: occupied(page, except: selected).map((r) => r.shift(offset)),
        snap: snap,
        columns: _columns,
        middle: _middle,
        autoScroll: widget.allowAutoScroll,
        lockAspect: current!.locked,
        color: color,
        onSelect: (point) {
          if (pending) return null;
          final hit = _hit(point);
          if (hit == null || hit.handle == selected) return null;
          edit(hit);
          return _frames[hit.handle];
        },
        onTapItem: (point) {
          if (pending) return;
          final hit = _hit(point);
          if (hit == null) return;
          if (hit.handle != selected && _contains(selected!, hit.handle))
            edit(hit);
          if (hit.group != null &&
              hit.handle == selected &&
              _pages(hit.handle).isEmpty &&
              centerGrip(_frames[hit.handle]!).contains(point)) {
            choose(container: hit.handle);
          }
        },
        onDragPoint: _watch,
        onChanged: (r) => setState(() {
          draft = r.shift(-_regionRect.topLeft);
          if (_growing)
            _editingHeight = math.max(_editingHeight, r.bottom + 100);
        }),
        onEnd: () {
          _resetEdge();
          setState(() {
            if (editing) _scaleChildren(selected!, preview!.size, draft!.size);
            preview = draft;
          });
        },
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    assert(_area.isFinite && _area.shortestSide >= 48);
    final scale = math.min(
      widget.area.width / _area.width,
      widget.growVertically
          ? double.infinity
          : widget.area.height / _area.height,
    );
    if (editing && widget.displayWidth == null) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _measureWidth());
    }
    final active = current;
    final layout = _computeDisplay();
    final bottom = layout.entries
        .where((e) => _owner(e.key).isEmpty)
        .fold<double>(0, (v, e) => math.max(v, e.value.rect.bottom));
    final height = widget.growVertically
        ? (editing ? math.max(_editingHeight, bottom) : bottom)
        : _area.height;
    final size = Size(_area.width, height);
    _regionRect = _frames[_scope] ?? (Offset.zero & size);
    final width = widget.displayWidth == null && _measuredWidth != null
        ? _measuredWidth!
        : (widget.displayWidth ?? widget.area.width) *
              (_area.width * scale / widget.area.width);
    _columns = CanvasGeometry.columnsFor(
      width * _regionRect.width / _area.width,
      MediaQuery.sizeOf(context).width,
    );
    _middle =
        (editing && _growing
            ? math.max(_area.height, math.max(_bottom, preview!.bottom))
            : _regionRect.height) /
        2;
    final theme = Theme.of(context).colorScheme;
    final portal = OverlayPortal(
      controller: _overlay,
      overlayChildBuilder: (c) =>
          active == null || !widget.visible || !TickerMode.valuesOf(c).enabled
          ? const SizedBox.shrink()
          : _toolbar(active),
      child: SizedBox(
        width: widget.area.width,
        height: widget.growVertically ? null : widget.area.height,
        child: FittedBox(
          fit: BoxFit.contain,
          alignment: Alignment.topCenter,
          child: SizedBox(
            width: _area.width,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (error != null)
                  TextButton(onPressed: refresh, child: Text('$error ↻')),
                if (_loaded && items.isEmpty && widget.showEmpty)
                  SizedBox.fromSize(
                    size: _area,
                    child: Center(
                      child: TextButton.icon(
                        onPressed: pending ? null : choose,
                        icon: const Icon(Icons.add),
                        label: Text(_strings(context).add),
                      ),
                    ),
                  ),
                if (items.isNotEmpty)
                  GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    onLongPressStart: _hold,
                    onLongPressMoveUpdate: _continueHold,
                    onLongPressEnd: (_) {
                      if (_holdStart != null) _selection.currentState?.end();
                      _holdStart = null;
                    },
                    child: SizedBox(
                      key: _surfaceKey,
                      width: _area.width,
                      height: height,
                      child: Stack(
                        fit: StackFit.expand,
                        children: [
                          _region('', size, layout),
                          if (active != null) _editingOverlay(theme.primary),
                          if (_shade != null)
                            Positioned.fromRect(
                              rect: _shade!,
                              child: IgnorePointer(
                                child: TweenAnimationBuilder<double>(
                                  key: ValueKey(_hover),
                                  tween: Tween(begin: 0, end: 1),
                                  duration: const Duration(milliseconds: 550),
                                  builder: (_, v, _) => DecoratedBox(
                                    decoration: BoxDecoration(
                                      color: theme.primary.withValues(
                                        alpha: .12 + v * .28,
                                      ),
                                      border: Border.all(
                                        color: theme.primary,
                                        width: 1 + v * 2,
                                      ),
                                      boxShadow: [
                                        BoxShadow(
                                          color: theme.primary.withValues(
                                            alpha: v * .28,
                                          ),
                                          blurRadius: 10,
                                        ),
                                      ],
                                    ),
                                  ),
                                ),
                              ),
                            ),
                        ],
                      ),
                    ),
                  ),
              ],
            ),
          ),
        ),
      ),
    );
    return _CanvasVisibility(visible: widget.visible, child: portal);
  }

  final _readingIndex = <String, int>{};

  void _onContent(String id, Rect? content) {
    if (!mounted || !slots.containsKey(id)) return;
    if (selected == id && _detecting.remove(id)) {
      if (content == null) {
        setState(() => error = _strings(context).noEdges);
        return;
      }
      final bounds = visibleWidgetRect(draft!, content);
      setState(() {
        _optical[id] = _Optical(content, content.size);
        draft = preview = bounds;
        error = null;
      });
    } else if (content != null &&
        _optical[id] != null &&
        _optical[id]!.content != content) {
      // Keep the visible anchor and size fixed when RemoteViews reflows.
      setState(() => _optical[id] = _Optical(content, _optical[id]!.initial));
    }
  }

  Widget _surface(_Item item, Rect slot) {
    final editingItem = item.handle == selected;
    final rect = editingItem ? draft! : slot;
    final key = _liveKeys.putIfAbsent(item.handle, () => GlobalKey());
    final local = item.local;
    if (local != null) {
      final measure =
          (widget.growVertically || _owner(item.handle).isNotEmpty) &&
          local.expandable &&
          !editing;
      Widget child = SizedBox(
        width: local.size.width,
        height: local.expandable ? null : local.size.height,
        child: Builder(
          key: key,
          builder: (c) =>
              local.builder(c, _readingIndex[item.handle] ?? 0, editing),
        ),
      );
      if (measure) {
        child = _Measure(
          changed: (height) {
            if (!mounted || editing || _heights[item.handle] == height) return;
            setState(() => _heights[item.handle] = height);
          },
          child: child,
        );
      }
      return Positioned.fromRect(
        key: ValueKey(item.handle),
        rect: rect,
        child: ClipRect(
          child: FittedBox(
            alignment: Alignment.topLeft,
            fit: local.lockAspect
                ? (measure ? BoxFit.fitWidth : BoxFit.contain)
                : BoxFit.fill,
            child: child,
          ),
        ),
      );
    }
    final native = item.native!;
    final optical = _optical[item.handle];
    final frame = optical == null
        ? rect
        : widgetTextureRect(rect, optical.content);
    final extent = editingItem ? preview!.size : rect.size;
    final size = widgetHostSize(
      native,
      optical == null
          ? extent
          : Size(
              extent.width / optical.initial.width,
              extent.height / optical.initial.height,
            ),
    );
    return Positioned.fromRect(
      key: ValueKey(item.handle),
      rect: frame,
      child: !native.ready
          ? OutlinedButton(
              onPressed: () => action(item, 'bind'),
              child: Text(_strings(context).bind),
            )
          : FittedBox(
              fit: BoxFit.fill,
              child: SystemWidgetView(
                key: key,
                placement: native,
                hostSize: size,
                onContentBounds:
                    optical != null ||
                        (editingItem && _detecting.contains(item.handle))
                    ? (r) => _onContent(item.handle, r)
                    : null,
              ),
            ),
    );
  }
}
