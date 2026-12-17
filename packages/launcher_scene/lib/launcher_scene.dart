import 'package:material_ui/material_ui.dart';
import 'package:flutter/gestures.dart' show DragStartBehavior;

/// Supply the host's stable profile + component identity and launch callback.
/// Artwork and visible text can change independently of this binding.
class SceneApp {
  const SceneApp(this.id, this.label, this.launch, {this.aliases = const []});
  final String id, label;
  final VoidCallback launch;
  final List<String> aliases;
}

class DrawerSpec {
  const DrawerSpec({
    this.columns = 1,
    this.searchHint = '搜索应用',
    this.empty = '没有匹配的应用',
    this.tile,
  });
  final int columns;
  final String searchHint, empty;
  final Widget Function(BuildContext, SceneApp)? tile;

  factory DrawerSpec.fromJson(Map<String, dynamic> json) {
    final count = json['columns'] as int? ?? 1;
    if (count < 1) throw const FormatException('columns must be positive');
    return DrawerSpec(
      columns: count,
      searchHint: json['searchHint'] as String? ?? '搜索应用',
      empty: json['empty'] as String? ?? '没有匹配的应用',
    );
  }
}

class SceneActions {
  const SceneActions._(this.openDrawer, this.search, this.launch);
  final VoidCallback openDrawer, search;
  final void Function(String role) launch;
}

/// The home builder owns all composition. A wallpaper engine can subscribe to
/// the same progress via onReveal, or paint behind the transparent home.
class SceneShell extends StatefulWidget {
  const SceneShell({
    super.key,
    required this.apps,
    required this.bindings,
    required this.home,
    this.background,
    this.drawer = const DrawerSpec(),
    this.onReveal,
    this.find,
  });
  final List<SceneApp> apps;
  final Map<String, String> bindings;
  final Widget Function(BuildContext, SceneActions) home;
  final Widget? background;
  final DrawerSpec drawer;
  final ValueChanged<double>? onReveal;
  final List<SceneApp> Function(String)? find;

  @override
  State<SceneShell> createState() => _SceneShellState();
}

class _SceneShellState extends State<SceneShell>
    with SingleTickerProviderStateMixin {
  final query = TextEditingController();
  final focus = FocusNode();
  late final reveal = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 215),
  )..addListener(_progress);
  late final actions = SceneActions._(
    () => open(false),
    () => open(true),
    launch,
  );
  bool active = false;
  double drag = 0;

  void _progress() => widget.onReveal?.call(reveal.value);

  void launch(String role) {
    final id = widget.bindings[role];
    for (final app in widget.apps) {
      if (app.id == id) {
        app.launch();
        return;
      }
    }
    open(true);
  }

  void open(bool search) {
    setState(() => active = true);
    reveal.animateTo(1, curve: Curves.easeOutCubic);
    if (search)
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && active) focus.requestFocus();
      });
  }

  void close() {
    focus.unfocus();
    query.clear();
    setState(() => active = false);
    reveal.animateBack(0, curve: Curves.easeOutCubic);
  }

  void finish(double velocity, double height) {
    final speed = velocity * drag.sign / height;
    final momentum = ((speed.abs() - .45) * .15).clamp(0.0, .20) * speed.sign;
    if (drag.abs() / height + momentum >= .25) {
      open(drag > 0);
    } else {
      close();
    }
  }

  @override
  void dispose() {
    reveal.dispose();
    query.dispose();
    focus.dispose();
    super.dispose();
  }

  Widget drawer(BuildContext context) {
    final spec = widget.drawer;
    return Material(
      color: Theme.of(context).colorScheme.surface,
      child: SafeArea(
        child: Column(
          children: [
            Row(
              children: [
                TextButton(
                  onPressed: close,
                  child: Text(
                    MaterialLocalizations.of(context).backButtonTooltip,
                  ),
                ),
                Expanded(
                  child: TextField(
                    controller: query,
                    focusNode: focus,
                    decoration: InputDecoration(hintText: spec.searchHint),
                  ),
                ),
                const SizedBox(width: 16),
              ],
            ),
            Expanded(
              child: ValueListenableBuilder(
                valueListenable: query,
                builder: (context, value, _) {
                  final term = value.text.trim().toLowerCase();
                  final apps =
                      widget.find?.call(term) ??
                      widget.apps
                          .where(
                            (app) => [
                              app.label,
                              ...app.aliases,
                            ].any((s) => s.toLowerCase().contains(term)),
                          )
                          .toList();
                  if (apps.isEmpty) return Center(child: Text(spec.empty));
                  return LayoutBuilder(
                    builder: (context, box) {
                      final count = spec.columns.clamp(
                        1,
                        (box.maxWidth / 64).floor().clamp(1, 100),
                      );
                      final extent =
                          MediaQuery.textScalerOf(context).scale(16) * 2 + 32;
                      return GridView.builder(
                        key: ValueKey(term),
                        gridDelegate: SliverGridDelegateWithFixedCrossAxisCount(
                          crossAxisCount: count,
                          mainAxisExtent: extent,
                        ),
                        itemCount: apps.length,
                        itemBuilder: (context, index) {
                          final app = apps[index];
                          return InkWell(
                            key: ValueKey(app.id),
                            onTap: () {
                              close();
                              app.launch();
                            },
                            child: Padding(
                              padding: const EdgeInsets.symmetric(
                                horizontal: 12,
                              ),
                              child: Align(
                                alignment: count == 1
                                    ? Alignment.centerLeft
                                    : Alignment.center,
                                child:
                                    spec.tile?.call(context, app) ??
                                    Text(
                                      app.label,
                                      maxLines: 2,
                                      overflow: TextOverflow.ellipsis,
                                    ),
                              ),
                            ),
                          );
                        },
                      );
                    },
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: !active,
    onPopInvokedWithResult: (didPop, result) {
      if (!didPop && active) close();
    },
    child: LayoutBuilder(
      builder: (context, box) {
        final h = box.maxHeight;
        return Stack(
          fit: StackFit.expand,
          children: [
            if (widget.background != null)
              IgnorePointer(child: widget.background!),
            ExcludeFocus(
              excluding: active,
              child: ExcludeSemantics(
                excluding: active,
                child: IgnorePointer(
                  ignoring: active,
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    dragStartBehavior: DragStartBehavior.down,
                    onVerticalDragStart: (_) {
                      reveal.stop();
                      drag = 0;
                    },
                    onVerticalDragUpdate: (e) {
                      if (h <= 0) return;
                      drag += e.delta.dy;
                      reveal.value = (drag.abs() / (h * .36)).clamp(0.0, 1.0);
                    },
                    onVerticalDragEnd: (e) {
                      if (h > 0) finish(e.primaryVelocity ?? 0, h);
                    },
                    onVerticalDragCancel: close,
                    child: widget.home(context, actions),
                  ),
                ),
              ),
            ),
            AnimatedBuilder(
              animation: reveal,
              child: drawer(context),
              builder: (context, child) => Offstage(
                offstage: reveal.isDismissed && !active,
                child: IgnorePointer(
                  ignoring: !active,
                  child: ExcludeFocus(
                    excluding: !active,
                    child: FadeTransition(opacity: reveal, child: child),
                  ),
                ),
              ),
            ),
          ],
        );
      },
    ),
  );
}
