/// Android's mode IDs belong to the current display. Persist Hz only, and
/// never select a different resolution just to change the refresh rate.
final class DisplayPreferences {
  DisplayPreferences({
    required this.activeMode,
    required this.supportedModes,
    required this.setPreferredMode,
  });

  final Future<Map> Function() activeMode;
  final Future<List<Map>> Function() supportedModes;
  final Future<void> Function(int) setPreferredMode;
  int _hz = 0;
  Map<int, int> _modes = const {};

  /// Last successfully requested rate. Zero gives control back to Android.
  int get hz => _hz;
  Map<int, int> get modes => _modes;

  static Map<int, int> matchingModes(Map current, List<Map> supported) {
    final rates = <int, int>{};
    final width = current['width'], height = current['height'];
    if (width is! int || width <= 0 || height is! int || height <= 0) {
      return rates;
    }
    for (final mode in supported) {
      if (mode['width'] != width || mode['height'] != height) continue;
      final rate = mode['refreshRate'];
      final id = mode['id'];
      if (rate is num && rate.isFinite && rate >= .5 && id is int && id > 0) {
        rates.putIfAbsent(rate.round(), () => id);
      }
    }
    return rates;
  }

  Future<void> query() async {
    final current = await activeMode();
    final choices = await supportedModes();
    _modes = Map.unmodifiable(matchingModes(current, choices));
  }

  Future<void> request(int rate) async {
    if (rate != 0) await query();
    final mode = modes[rate];
    if (rate != 0 && mode == null) throw StateError('Unavailable display mode');
    await setPreferredMode(mode ?? 0);
    _hz = rate;
  }
}
