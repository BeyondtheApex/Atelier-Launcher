part of '../launcher_widget_canvas.dart';

Future<SystemWidgetProvider?> pickSystemWidget(
  BuildContext context, {
  String? component,
}) async => await _pick(context, component: component) as SystemWidgetProvider?;

Future<Object?> _pick(
  BuildContext context, {
  String? component,
  List<CanvasWidget> local = const [],
  Set<String> used = const {},
  bool system = true,
  bool groups = false,
}) {
  final providers = system
      ? LauncherWidgets.providers()
      : Future.value(<SystemWidgetProvider>[]);
  return _sheet<Object>(
    context,
    _strings(context).add,
    (c) => _Picker(local, used, system, component, providers, groups),
    tall: true,
  );
}

class _Picker extends StatefulWidget {
  const _Picker(
    this.local,
    this.used,
    this.system,
    this.component,
    this.providers,
    this.groups,
  );
  final List<CanvasWidget> local;
  final Set<String> used;
  final bool system, groups;
  final String? component;
  final Future<List<SystemWidgetProvider>> providers;
  @override
  State<_Picker> createState() => _PickerState();
}

class _PickerState extends State<_Picker> {
  String query = '';
  int filter = 0;
  bool match(String value) => value.toLowerCase().contains(query);
  @override
  Widget build(BuildContext context) {
    final t = _strings(context);
    final colors = Theme.of(context).colorScheme;
    final tabs = [t.all, t.local, t.system];
    return Column(
      children: [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 18),
          child: TextField(
            textInputAction: TextInputAction.search,
            decoration: InputDecoration(
              prefixIcon: const Icon(Icons.search, size: 20),
              hintText: t.search,
              filled: true,
              fillColor: colors.surfaceContainerLow,
              isDense: true,
              border: InputBorder.none,
            ),
            onChanged: (v) => setState(() => query = v.trim().toLowerCase()),
          ),
        ),
        if (widget.local.isNotEmpty && widget.system)
          Padding(
            padding: const EdgeInsets.fromLTRB(18, 8, 18, 0),
            child: Row(
              children: [
                for (final (i, label) in tabs.indexed)
                  Expanded(
                    child: InkWell(
                      onTap: () => setState(() => filter = i),
                      child: Container(
                        alignment: Alignment.center,
                        height: 40,
                        decoration: BoxDecoration(
                          border: Border(
                            bottom: BorderSide(
                              width: i == filter ? 2 : .5,
                              color: i == filter
                                  ? colors.primary
                                  : colors.outlineVariant,
                            ),
                          ),
                        ),
                        child: Text(
                          label,
                          style: TextStyle(
                            color: i == filter
                                ? colors.primary
                                : colors.onSurfaceVariant,
                            fontWeight: i == filter ? FontWeight.bold : null,
                          ),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
          ),
        Expanded(
          child: FutureBuilder(
            future: widget.providers,
            builder: (c, s) {
              final entries = <Object>[
                if (widget.groups && filter != 2 && match(t.group))
                  ContainerOverflow.expand,
                if (filter != 2)
                  for (final w in widget.local)
                    if (match(w.label) || match(w.id)) w,
                if (filter != 1)
                  for (final n in s.data ?? const <SystemWidgetProvider>[])
                    if ((widget.component == null ||
                            n.component == widget.component) &&
                        (match(n.label) || match(n.component)))
                      n,
              ];
              if (entries.isEmpty &&
                  (s.connectionState == ConnectionState.done || filter == 1))
                return Center(
                  child: Text(
                    s.hasError && filter != 1 ? s.error.toString() : t.empty,
                  ),
                );
              return ListView.builder(
                key: ValueKey((filter, query)),
                padding: const EdgeInsets.symmetric(vertical: 6),
                keyboardDismissBehavior:
                    ScrollViewKeyboardDismissBehavior.onDrag,
                itemCount:
                    entries.length +
                    (filter != 1 &&
                            (s.hasError ||
                                s.connectionState != ConnectionState.done)
                        ? 1
                        : 0),
                itemBuilder: (c, index) {
                  if (index == entries.length)
                    return s.hasError
                        ? Text(s.error.toString())
                        : const LinearProgressIndicator();
                  final entry = entries[index];
                  if (entry is ContainerOverflow)
                    return ListTile(
                      leading: Icon(Icons.select_all, color: colors.primary),
                      title: Text(t.group),
                      subtitle: Text(t.groupDesc),
                      dense: true,
                      trailing: const Icon(Icons.add_box_outlined),
                      onTap: () => Navigator.pop(context, entry),
                    );
                  final w = entry is CanvasWidget ? entry : null;
                  final n = entry is SystemWidgetProvider ? entry : null;
                  final used = widget.used.contains(w?.handle);
                  final dims =
                      w?.size ??
                      Size(
                        n!.defaultWidth.toDouble(),
                        n.defaultHeight.toDouble(),
                      );
                  final fixed =
                      w?.lockAspect ??
                      (!n!.horizontallyResizable && !n.verticallyResizable);
                  final app = n?.component.split('/').first;
                  return ListTile(
                    dense: true,
                    visualDensity: VisualDensity.compact,
                    minVerticalPadding: 9,
                    horizontalTitleGap: 12,
                    minLeadingWidth: 24,
                    leading: w != null
                        ? Icon(w.icon, size: 23, color: colors.primary)
                        : SizedBox.square(
                            dimension: 32,
                            child: Center(
                              child: AspectRatio(
                                aspectRatio: dims.aspectRatio.clamp(.35, 3.0),
                                child: DecoratedBox(
                                  decoration: BoxDecoration(
                                    color: colors.primary.withValues(
                                      alpha: .09,
                                    ),
                                    border: Border.all(
                                      color: colors.primary.withValues(
                                        alpha: .72,
                                      ),
                                    ),
                                    borderRadius: BorderRadius.circular(3),
                                  ),
                                ),
                              ),
                            ),
                          ),
                    title: Text(
                      w?.label ?? n!.label,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 16),
                    ),
                    subtitle: Text(
                      used ? t.added : app ?? t.local,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 12),
                    ),
                    trailing: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.end,
                      children: [
                        Text(
                          _dimensions(dims),
                          style: TextStyle(color: colors.primary, fontSize: 13),
                        ),
                        Text(
                          used
                              ? t.edit
                              : fixed
                              ? t.fixed
                              : t.flexible,
                          style: TextStyle(
                            color: colors.onSurfaceVariant,
                            fontSize: 11,
                          ),
                        ),
                      ],
                    ),
                    onTap: () => Navigator.pop(context, entry),
                  );
                },
              );
            },
          ),
        ),
      ],
    );
  }
}
