part of '../launcher_widget_canvas.dart';

String _dimensions(Size size) =>
    '${size.width.round()} × ${size.height.round()}';

Future<T?> _sheet<T>(
  BuildContext context,
  String title,
  WidgetBuilder body, {
  bool tall = false,
}) {
  final colors = Theme.of(context).colorScheme;
  return showModalBottomSheet<T>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    backgroundColor: colors.surface,
    shape: const RoundedRectangleBorder(),
    constraints: const BoxConstraints(maxWidth: 560),
    builder: (c) => Padding(
      padding: EdgeInsets.only(bottom: MediaQuery.viewInsetsOf(c).bottom),
      child: SafeArea(
        top: false,
        child: MediaQuery.withClampedTextScaling(
          maxScaleFactor: 1.25,
          child: FractionallySizedBox(
            heightFactor: tall ? .88 : null,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(20, 8, 8, 4),
                  child: Row(
                    children: [
                      Expanded(
                        child: Text(
                          title,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: TextStyle(fontSize: 22, color: colors.primary),
                        ),
                      ),
                      IconButton(
                        tooltip: MaterialLocalizations.of(c).closeButtonLabel,
                        icon: const Icon(Icons.close),
                        onPressed: () => Navigator.pop(c),
                      ),
                    ],
                  ),
                ),
                Flexible(child: body(c)),
              ],
            ),
          ),
        ),
      ),
    ),
  );
}

extension _CanvasPanels on SystemWidgetCanvasState {
  Future<bool> _confirmRemoval(_Item item) async {
    final t = _strings(context);
    return await showDialog<bool>(
          context: context,
          builder: (c) => AlertDialog(
            shape: const RoundedRectangleBorder(),
            content: Text(t.confirm(item.label)),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(c),
                child: Text(t.cancel),
              ),
              TextButton(
                onPressed: () => Navigator.pop(c, true),
                child: Text(t.remove),
              ),
            ],
          ),
        ) ??
        false;
  }

  Future<void> _manage() async {
    if (pending || _picking) return;
    if (items.isEmpty) return choose();
    final t = _strings(context);
    final result = await _sheet<String>(
      context,
      t.manage,
      (c) => _tree(c),
      tall: true,
    );
    if (!mounted || result == null) return;
    if (result.isEmpty) return choose(container: '');
    final target = items.where((i) => i.handle == result).firstOrNull;
    if (target != null) {
      edit(target);
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _revealSelection();
      });
    }
  }

  Future<void> _options(_Item item) async {
    final t = _strings(context);
    final enabled =
        _optical.containsKey(item.handle) || _detecting.contains(item.handle);
    final peers = _siblings;
    final op = await _sheet<String>(context, item.label, (c) {
      Widget row(String id, IconData icon, String name, {bool? checked}) =>
          ListTile(
            dense: true,
            leading: Icon(icon, size: 21),
            title: Text(
              name,
              style: TextStyle(
                fontSize: 15,
                color: id == 'remove' ? Theme.of(c).colorScheme.error : null,
              ),
            ),
            trailing: checked == null
                ? null
                : Icon(
                    checked ? Icons.check_box : Icons.check_box_outline_blank,
                  ),
            onTap: () => Navigator.pop(c, id),
          );
      return ListView(
        shrinkWrap: true,
        children: [
          row('manage', Icons.layers_outlined, t.manage),
          if (item.group != null) ...[
            row('add', Icons.add_box_outlined, t.addInside),
            for (final mode in ContainerOverflow.values)
              row(
                'overflow:${mode.name}',
                switch (mode) {
                  ContainerOverflow.expand => Icons.unfold_more,
                  ContainerOverflow.clip => Icons.crop,
                  ContainerOverflow.scale => Icons.fit_screen,
                },
                switch (mode) {
                  ContainerOverflow.expand => t.grow,
                  ContainerOverflow.clip => t.crop,
                  ContainerOverflow.scale => t.fit,
                },
                checked: _modes[item.handle] == mode,
              ),
          ],
          row('snap', Icons.grid_4x4, t.snap, checked: snap),
          if (item.native?.ready == true)
            row(
              'optical',
              Icons.center_focus_strong,
              t.optical,
              checked: enabled,
            ),
          const Divider(height: 1),
          if (peers.first != item) row('up', Icons.flip_to_back, t.backward),
          if (peers.last != item || _scope.isNotEmpty)
            row(
              'down',
              Icons.flip_to_front,
              peers.last == item ? t.lift : t.forward,
            ),
          if (occupied(page, except: selected).isNotEmpty)
            row('new', Icons.note_add_outlined, t.newPage),
          for (final (i, p) in pages.indexed)
            if (p != page)
              row('page:$p', Icons.arrow_forward, t.movePage(i + 1)),
          if (item.native?.configurable == true)
            row('configure', Icons.tune, t.configure),
          if (item.native?.ready == false) row('bind', Icons.link, t.bind),
          const Divider(height: 1),
          if (item.group != null &&
              (_parents.containsValue(item.handle) ||
                  _oldParents.containsValue(item.handle)))
            Padding(padding: const EdgeInsets.all(18), child: Text(t.notEmpty))
          else
            row('remove', Icons.delete_outline, t.remove),
        ],
      );
    });
    if (!mounted || op == null || selected != item.handle) return;
    if (op == 'add') return choose();
    if (op == 'manage') return manage();
    await action(item, op);
  }

  Future<void> _align(_Item item) async {
    final t = _strings(context);
    final refs = {
      '': (t.container, Size(_available.width, _middle * 2)),
      for (final other in items)
        if (other != item &&
            _owner(other.handle) == _scope &&
            _layout[other.handle]?.page == page)
          other.handle: (other.label, _layout[other.handle]!.rect.size),
    };
    var target = '';
    final op = await _sheet<String>(
      context,
      t.align,
      (c) => StatefulBuilder(
        builder: (context, update) {
          Widget button(String id, IconData icon, String name) => Expanded(
            child: TextButton(
              onPressed: () => Navigator.pop(c, 'align:$id:$target'),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Icon(icon, size: 22),
                  const SizedBox(height: 4),
                  Text(name, textAlign: TextAlign.center),
                ],
              ),
            ),
          );
          final ref = refs[target]!.$2;
          return SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 14),
            child: Column(
              children: [
                DropdownButton<String>(
                  value: target,
                  isExpanded: true,
                  items: [
                    for (final e in refs.entries)
                      DropdownMenuItem(
                        value: e.key,
                        child: Row(
                          children: [
                            Icon(
                              e.key.isEmpty
                                  ? Icons.crop_free
                                  : Icons.widgets_outlined,
                              size: 18,
                            ),
                            const SizedBox(width: 10),
                            Expanded(
                              child: Text(
                                e.value.$1,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                            Text(
                              _dimensions(e.value.$2),
                              style: const TextStyle(fontSize: 13),
                            ),
                          ],
                        ),
                      ),
                  ],
                  onChanged: (v) {
                    if (v != null) update(() => target = v);
                  },
                ),
                Row(
                  children: [
                    button('left', Icons.align_horizontal_left, t.left),
                    button('center', Icons.align_horizontal_center, t.center),
                    button('right', Icons.align_horizontal_right, t.right),
                  ],
                ),
                Row(
                  children: [
                    button('top', Icons.align_vertical_top, t.top),
                    button('middle', Icons.align_vertical_center, t.middle),
                    button('bottom', Icons.align_vertical_bottom, t.bottom),
                  ],
                ),
                const Divider(height: 12),
                Row(
                  children: [
                    button('width', Icons.swap_horiz, t.width),
                    button('height', Icons.swap_vert, t.height),
                    if (!item.locked ||
                        (ref.aspectRatio - draft!.size.aspectRatio).abs() <
                            .001)
                      button('size', Icons.aspect_ratio, t.size),
                  ],
                ),
                if (_growing && target.isNotEmpty)
                  Row(
                    children: [
                      button('above', Icons.vertical_align_top, t.above),
                      button('below', Icons.vertical_align_bottom, t.below),
                    ],
                  ),
                if (item.locked)
                  Text(t.locked, style: const TextStyle(fontSize: 12)),
              ],
            ),
          );
        },
      ),
    );
    if (mounted && op != null && selected == item.handle)
      await action(item, op);
  }

  Widget _toolbar(_Item item) {
    final t = _strings(context);
    final colors = Theme.of(context).colorScheme;
    final detecting = _detecting.contains(item.handle);
    String cells(double n) => (n / (_available.width / _columns))
        .toStringAsFixed(1)
        .replaceFirst(RegExp(r'\.0$'), '');
    final dims = _dimensions(draft!.size);
    final grid = '${cells(draft!.width)} × ${cells(draft!.height)}';
    final compact = MediaQuery.sizeOf(context).width < 340;
    Widget button(String label, IconData icon, VoidCallback fn) => IconButton(
      constraints: compact
          ? const BoxConstraints.tightFor(width: 38, height: 44)
          : null,
      padding: compact ? EdgeInsets.zero : null,
      tooltip: label,
      visualDensity: VisualDensity.compact,
      icon: Icon(icon, size: 21),
      color: colors.primary,
      onPressed: pending ? null : fn,
    );
    return Positioned(
      top: 0,
      left: 0,
      right: 0,
      child: SafeArea(
        child: Center(
          child: Material(
            color: colors.surface,
            elevation: 3,
            surfaceTintColor: Colors.transparent,
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 490),
              child: Row(
                children: [
                  button(t.cancel, Icons.close, cancel),
                  Expanded(
                    child: Tooltip(
                      message: t.manage,
                      child: InkWell(
                        onTap: manage,
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text(
                              item.label,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                color: colors.primary,
                                fontSize: 14,
                                fontWeight: FontWeight.w600,
                              ),
                            ),
                            FittedBox(
                              fit: BoxFit.scaleDown,
                              child: Text(
                                detecting
                                    ? t.detect
                                    : '${t.pageLabel(pages.indexOf(page) + 1)} · $dims${snap ? '  ·  ▦ $grid' : ''}',
                                style: const TextStyle(fontSize: 12),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                  ),
                  button(t.rules, Icons.info_outline, _rules),
                  button(
                    item.group == null ? t.add : t.addInside,
                    Icons.add,
                    choose,
                  ),
                  button(
                    t.align,
                    Icons.align_horizontal_center,
                    () => _align(item),
                  ),
                  button(t.tools, Icons.more_horiz, () => _options(item)),
                  button(t.save, Icons.check, save),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
