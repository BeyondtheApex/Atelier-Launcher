import 'dart:typed_data' show Endian;
import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:flutter_gpu/gpu.dart' as gpu;

/// Loads a premultiplied, linear ASTC 4x4 LDR asset for ordinary Canvas draws.
/// Returns null on unsupported renderers. Bad assets throw, so the caller can
/// fall back per file. The owner must dispose the returned image.
Future<ui.Image?> loadAstcImage(String asset, {AssetBundle? bundle}) async {
  const format = gpu.PixelFormat.astc4x4LDR;
  final gpu.GpuContext context;
  try {
    context = gpu.gpuContext;
    if (!context.supportsTextureFormat(format)) return null;
  } on Exception {
    return null;
  }
  final bytes = await (bundle ?? rootBundle).load(asset);
  final (width, height) = astcSize(bytes);
  final texture = context.createTexture(
    gpu.StorageMode.devicePrivate,
    width,
    height,
    format: format,
    enableRenderTargetUsage: false,
  );
  texture.overwrite(ByteData.sublistView(bytes, 16));
  return texture.asImage();
}

/// Checks the 16-byte header and the complete block payload before GPU upload.
(int, int) astcSize(ByteData data) {
  int size(int offset) =>
      data.getUint16(offset, Endian.little) | (data.getUint8(offset + 2) << 16);
  if (data.lengthInBytes < 16 ||
      data.getUint32(0, Endian.little) != 0x5ca1ab13 ||
      data.getUint16(4, Endian.little) != 0x0404 ||
      data.getUint8(6) != 1 ||
      size(13) != 1) {
    throw const FormatException('Expected a 2D ASTC 4x4 image');
  }
  final w = size(7), h = size(10);
  if (w <= 0 ||
      h <= 0 ||
      w > 4096 ||
      h > 4096 ||
      w % 4 != 0 ||
      h % 4 != 0 ||
      data.lengthInBytes != 16 + w * h) {
    throw const FormatException('Invalid ASTC dimensions or payload');
  }
  return (w, h);
}
