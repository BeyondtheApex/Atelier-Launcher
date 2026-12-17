import 'dart:typed_data';

int nowNs() => throw UnsupportedError('Android layer clock');
int write(int id, Uint8List bytes, int source) =>
    throw UnsupportedError('Android layer buffer');
int read(int id, Uint8List bytes, int after, int cutoff) =>
    throw UnsupportedError('Android layer buffer');
