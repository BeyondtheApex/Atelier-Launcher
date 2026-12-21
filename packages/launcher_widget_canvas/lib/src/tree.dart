part of '../launcher_widget_canvas.dart';

extension _CanvasTree on SystemWidgetCanvasState {
  Widget _tree(BuildContext context) {
    final t = _strings(context);
    final colors = Theme.of(context).colorScheme;
    final folded = <String>{};
    final focus = GlobalKey();
    // Build a compact tree in one scrollable so a deep selection can be
    // revealed even when it starts outside the visible viewport.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final target = focus.currentContext;
      if (target != null) Scrollable.ensureVisible(target, alignment: .45);
    });
    final raw = {
      ..._layout,
      if (editing) selected!: (page: page, rect: draft!),
    };
    final entries = List.of(items);
    final parents = Map.of(_parents);
    final modes = Map.of(_modes);
    final path = <String>{};
    for (var id = _scope; id.isNotEmpty; id = parents[id] ?? '') {
      path.add(id);
    }
    for (final id in modes.keys) {
      if (editing && !path.contains(id) && id != selected) folded.add(id);
    }
    return StatefulBuilder(
      builder: (c, update) {
        Widget toggle(String id) => IconButton(
          tooltip: folded.contains(id)
              ? MaterialLocalizations.of(c).showMenuTooltip
              : t.manage,
          icon: Icon(
            folded.contains(id) ? Icons.chevron_right : Icons.expand_more,
            size: 20,
          ),
          onPressed: () => update(() {
            if (!folded.remove(id)) folded.add(id);
          }),
        );
        List<Widget> branch(String parent, int depth) {
          final members = entries
              .where(
                (i) =>
                    (parents[i.handle] ?? '') == parent &&
                    raw.containsKey(i.handle),
              )
              .toList();
          final pages = members.map((i) => raw[i.handle]!.page).toSet().toList()
            ..sort();
          final pad = math.min(92.0, 18.0 * depth);
          final rows = <Widget>[];
          for (final (index, p) in pages.indexed) {
            final key = 'page:$parent:$p';
            final active = (_at[parent] ?? pages.first) == p;
            rows.add(
              Padding(
                padding: EdgeInsets.only(left: pad),
                child: ColoredBox(
                  color: colors.surfaceContainerLow,
                  child: Row(
                    children: [
                      toggle(key),
                      Text(
                        t.pageLabel(index + 1),
                        style: TextStyle(
                          fontSize: 13,
                          fontWeight: active ? FontWeight.bold : null,
                          color: colors.primary,
                        ),
                      ),
                      if (active)
                        Padding(
                          padding: const EdgeInsets.only(left: 8),
                          child: Icon(
                            Icons.circle,
                            size: 6,
                            color: colors.primary,
                          ),
                        ),
                    ],
                  ),
                ),
              ),
            );
            if (folded.contains(key)) continue;
            final list = members.where((i) => raw[i.handle]!.page == p).toList()
              ..sort((a, b) {
                final x = raw[a.handle]!.rect, y = raw[b.handle]!.rect;
                return x.top != y.top
                    ? x.top.compareTo(y.top)
                    : x.left.compareTo(y.left);
              });
            for (final item in list) {
              final id = item.handle;
              final group = item.group != null;
              final current = selected == id;
              rows.add(
                Padding(
                  key: current ? focus : null,
                  padding: EdgeInsets.only(left: pad + 8),
                  child: Material(
                    color: current ? colors.primaryContainer : colors.surface,
                    child: Row(
                      children: [
                        if (group)
                          toggle(id)
                        else
                          SizedBox(
                            width: 44,
                            child: Icon(
                              item.icon,
                              size: 19,
                              color: colors.primary,
                            ),
                          ),
                        Expanded(
                          child: InkWell(
                            key: ValueKey('tree:$id'),
                            onTap: () => Navigator.pop(context, id),
                            child: Padding(
                              padding: const EdgeInsets.symmetric(vertical: 12),
                              child: Row(
                                children: [
                                  if (group) ...[
                                    Icon(
                                      Icons.select_all,
                                      size: 18,
                                      color: colors.primary,
                                    ),
                                    const SizedBox(width: 7),
                                  ],
                                  Expanded(
                                    child: Text(
                                      item.label,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: TextStyle(
                                        fontWeight: group || current
                                            ? FontWeight.bold
                                            : null,
                                        fontSize: 15,
                                      ),
                                    ),
                                  ),
                                  Text(
                                    _dimensions(raw[id]!.rect.size),
                                    style: TextStyle(
                                      fontSize: 11,
                                      color: colors.onSurfaceVariant,
                                    ),
                                  ),
                                  Padding(
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 10,
                                    ),
                                    child: Icon(
                                      current
                                          ? Icons.check
                                          : Icons.edit_outlined,
                                      size: 16,
                                      color: colors.primary,
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ),
              );
              if (group && !folded.contains(id))
                rows.addAll(branch(id, depth + 1));
            }
          }
          return rows;
        }

        return Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(20, 0, 20, 8),
              child: Row(
                children: [
                  Icon(
                    Icons.account_tree_outlined,
                    color: colors.primary,
                    size: 18,
                  ),
                  const SizedBox(width: 10),
                  Expanded(child: Text(t.select)),
                ],
              ),
            ),
            Expanded(
              child: SingleChildScrollView(
                child: Column(children: branch('', 0)),
              ),
            ),
            const Divider(height: 1),
            ListTile(
              leading: const Icon(Icons.add),
              title: Text(t.add),
              subtitle: Text(t.root),
              onTap: () => Navigator.pop(c, ''),
            ),
          ],
        );
      },
    );
  }

  Future<void> _rules() async {
    final t = _strings(context);
    await _sheet<void>(
      context,
      t.rules,
      (c) => ListView(
        padding: const EdgeInsets.fromLTRB(20, 4, 20, 18),
        children: [
          for (final (icon, title, body) in [
            (Icons.open_with, t.gripTitle, t.gripHelp),
            (Icons.space_bar, t.spaceTitle, t.spaceHelp),
            (Icons.account_tree_outlined, t.treeTitle, t.treeHelp),
            (Icons.select_all, t.nestTitle, t.nestHelp),
            (Icons.unfold_more, t.overflowTitle, t.overflowHelp),
            (Icons.view_carousel_outlined, t.pageTitle, t.pageHelp),
            (Icons.done, t.saveTitle, t.saveHelp),
          ]) ...[
            Row(
              children: [
                Icon(icon, size: 18, color: Theme.of(c).colorScheme.primary),
                const SizedBox(width: 10),
                Expanded(
                  child: Text(
                    title,
                    style: const TextStyle(
                      fontSize: 16,
                      fontWeight: FontWeight.bold,
                    ),
                  ),
                ),
              ],
            ),
            Padding(
              padding: const EdgeInsets.fromLTRB(28, 5, 0, 16),
              child: Text(
                body,
                style: const TextStyle(fontSize: 14, height: 1.45),
              ),
            ),
          ],
        ],
      ),
      tall: true,
    );
  }
}
