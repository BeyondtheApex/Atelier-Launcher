import 'dart:async';

/// A foreground list is valid only after checking the current Android users.
/// A null profile query is the explicit legacy path for host-filtered rows.
final class ProfileCatalog<T> {
  ProfileCatalog({
    required this.load,
    required this.profiles,
    required this.profileOf,
    required this.isCurrent,
    required this.publish,
    required this.onError,
  });

  final Future<List<T>> Function() load;
  final Future<List<Map>?> Function() profiles;
  final int Function(T) profileOf;
  final bool Function(T) isCurrent;
  final void Function(List<T>, List<(String, int)>) publish;
  final void Function(Object, StackTrace) onError;
  List<T> _current = [];
  bool _hidden = false, _dirty = false, _loading = false, _closed = false;
  StreamSubscription<void>? _changes;
  bool get suspended => _hidden;
  bool get stale => _closed || _hidden || _dirty;

  void start(Stream<void> changes) {
    if (_closed || _changes != null)
      throw StateError('Catalog already bound or closed');
    _changes = changes.listen(
      (_) {
        if (!_closed &&
            !_hidden &&
            _current.any((entry) => !isCurrent(entry))) {
          _restrict();
        }
        unawaited(refresh());
      },
      onError: (Object error, StackTrace stack) {
        if (_closed) return;
        _restrict();
        unawaited(refresh());
        onError(error, stack);
      },
    );
    unawaited(refresh());
  }

  void _restrict() {
    _current = _current.where(isCurrent).toList();
    publish(_current, const []);
  }

  void hide() {
    if (_closed || _hidden) return;
    _hidden = _dirty = true;
    _restrict();
  }

  void resume() {
    _hidden = false;
    unawaited(refresh());
  }

  Future<void> refresh() async {
    if (_closed) return;
    _dirty = true;
    if (_loading || _hidden) return;
    _loading = true;
    try {
      while (_dirty && !_hidden && !_closed) {
        _dirty = false;
        try {
          final entries = await load();
          if (stale) continue;
          final rows = await profiles();
          if (stale) continue;
          final allowed = rows == null
              ? null
              : {
                  for (final row in rows)
                    if (row['unlocked'] == true && row['quiet'] != true)
                      row['profile'] as int,
                };
          final quiet = [
            for (final row in rows ?? const <Map>[])
              if (row['quiet'] == true && row['kind'] != 'private')
                (row['kind'] as String? ?? 'other', row['profile'] as int),
          ];
          _current = allowed == null
              ? entries
              : entries.where((e) => allowed.contains(profileOf(e))).toList();
          publish(_current, quiet);
        } catch (error, stack) {
          if (stale) continue;
          _current = [];
          publish(_current, const []);
          onError(error, stack);
        }
      }
    } finally {
      _loading = false;
    }
  }

  void dispose() {
    _closed = true;
    _changes?.cancel();
    _current = [];
  }
}
