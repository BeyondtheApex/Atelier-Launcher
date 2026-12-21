part of '../launcher_widget_canvas.dart';

/// Keep this host at a stable place in the launcher's tree. A hidden panel
/// prepares after the first frame, stays mounted and yields to memory pressure.
class LauncherPanelHost extends StatefulWidget {
  const LauncherPanelHost({
    super.key,
    required this.visible,
    required this.child,
  });

  final bool visible;
  final Widget child;

  @override
  State<LauncherPanelHost> createState() => _LauncherPanelHostState();
}

class _LauncherPanelHostState extends State<LauncherPanelHost>
    with WidgetsBindingObserver {
  bool _ready = false;
  bool _trimmed = false;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _ready = widget.visible;
    if (!_ready) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted && !_ready && !_trimmed) setState(() => _ready = true);
      });
    }
  }

  @override
  void didUpdateWidget(LauncherPanelHost oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.visible) _ready = true;
  }

  @override
  void didHaveMemoryPressure() {
    if (widget.visible) return;
    _trimmed = true;
    if (_ready) setState(() => _ready = false);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => _ready
      ? _CanvasVisibility(visible: widget.visible, child: widget.child)
      : const SizedBox.shrink();
}

class _CanvasVisibility extends StatelessWidget {
  const _CanvasVisibility({
    super.key,
    required this.visible,
    required this.child,
  });

  final bool visible;
  final Widget child;

  @override
  Widget build(BuildContext context) => Offstage(
    offstage: !visible,
    child: ExcludeFocus(
      excluding: !visible,
      child: TickerMode(enabled: visible, child: child),
    ),
  );
}

/// Detach a card's data listener when its panel or page stops ticking.
/// Read the current snapshot once on resume, without queuing hidden events.
class PanelListenableBuilder extends StatelessWidget {
  const PanelListenableBuilder({
    super.key,
    required this.listenable,
    required this.builder,
  });
  final Listenable listenable;
  final TransitionBuilder builder;

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: TickerMode.valuesOf(context).enabled
        ? listenable
        : const AlwaysStoppedAnimation<double>(0),
    builder: builder,
  );
}

// Native and local cards must survive eviction from PageView's layout cache.
class _CanvasPage extends StatefulWidget {
  const _CanvasPage({required this.child});
  final Widget child;

  @override
  State<_CanvasPage> createState() => _CanvasPageState();
}

class _CanvasPageState extends State<_CanvasPage>
    with AutomaticKeepAliveClientMixin {
  @override
  bool get wantKeepAlive => true;

  @override
  Widget build(BuildContext context) {
    super.build(context);
    return widget.child;
  }
}
