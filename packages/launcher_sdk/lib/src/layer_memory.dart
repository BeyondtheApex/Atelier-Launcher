import 'dart:ffi';
import 'dart:typed_data';

final _native = DynamicLibrary.open("liblauncher_layer.so");
final _now = _native.lookupFunction<Int64 Function(), int Function()>(
  'launcher_now_ns',
  isLeaf: true,
);
final _write = _native
    .lookupFunction<
      Int64 Function(Int64, Pointer<Uint8>, Int32, Int64),
      int Function(int, Pointer<Uint8>, int, int)
    >('launcher_write', isLeaf: true);
final _read = _native
    .lookupFunction<
      Int32 Function(Int64, Pointer<Uint8>, Int32, Int64, Int64),
      int Function(int, Pointer<Uint8>, int, int, int)
    >('launcher_read', isLeaf: true);

// One bounded staging area per isolate. The calls below are synchronous leaf
// calls and never re-enter Dart or retain a pointer.
final class _Scratch implements Finalizable {
  static final _system = DynamicLibrary.process();
  static final _free = NativeFinalizer(_system.lookup('free'));
  final Pointer<Uint8> pointer = _system
      .lookupFunction<
        Pointer<Uint8> Function(IntPtr),
        Pointer<Uint8> Function(int)
      >('malloc')(4128);
  late final Uint8List view;
  _Scratch() {
    if (pointer == nullptr) throw OutOfMemoryError();
    _free.attach(this, pointer.cast(), externalSize: 4128);
    view = pointer.asTypedList(4128);
  }
}

final _scratch = _Scratch();
int nowNs() => _now();
int write(int id, Uint8List bytes, int source) {
  _scratch.view.setRange(0, bytes.length, bytes);
  return _write(id, _scratch.pointer, bytes.length, source);
}

int read(int id, Uint8List bytes, int after, int cutoff) {
  if (bytes.length > 4128) throw RangeError.value(bytes.length);
  final status = _read(id, _scratch.pointer, bytes.length, after, cutoff);
  if (status == 1) bytes.setRange(0, bytes.length, _scratch.view);
  return status;
}
