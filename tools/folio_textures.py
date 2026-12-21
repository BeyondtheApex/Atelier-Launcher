"""Build premultiplied ASTC 4x4 textures from Folio WebP sources.

Run from the workspace root with Pillow and astc-encoder-py 0.1.12.
Generated blocks are for sampling in Flutter GPU, never as render targets.
"""
import argparse
from pathlib import Path
from PIL import Image, ImageChops, ImageStat
from astc_encoder import (ASTCConfig, ASTCContext, ASTCImage, ASTCProfile,
                          ASTCSwizzle, ASTCType, ASTCQualityPreset)


def encode(source, target, context):
    with Image.open(source) as file:
        pixels = file.convert('RGBA').convert('RGBa')
    width, height = pixels.size
    if width % 4 or height % 4 or width > 4096 or height > 4096:
        raise ValueError(source)
    image = ASTCImage(ASTCType.U8, width, height, data=pixels.tobytes())
    order = ASTCSwizzle.from_str('RGBA')
    blocks = context.compress(image, order)
    if len(blocks) != width * height:
        raise ValueError('Unexpected ASTC payload')
    decoded = ASTCImage(ASTCType.U8, width, height)
    context.decompress(blocks, decoded, order)
    restored = Image.frombytes('RGBA', pixels.size, decoded.data)
    original = Image.frombytes('RGBA', pixels.size, pixels.tobytes())
    error = ImageStat.Stat(ImageChops.difference(original, restored)).rms
    print(source.name, len(blocks), 'RMS', [round(v, 2) for v in error], flush=True)
    header = bytes.fromhex('13aba15c040401') + b''.join(
        size.to_bytes(3, 'little') for size in (width, height, 1))
    target.write_bytes(header + blocks)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--threads', type=int, default=4)
    args = parser.parse_args()
    out = Path('default-project/assets/folio')
    out.mkdir(parents=True, exist_ok=True)
    config = ASTCConfig(ASTCProfile.LDR, 4, 4, quality=ASTCQualityPreset.MEDIUM)
    context = ASTCContext(config, threads=args.threads)
    for role in ('ibuki', 'botan'):
        for i in range(6):
            stem = f'{role}-{i}'
            encode(out / (stem + '.webp'), out / (stem + '.astc'), context)


if __name__ == '__main__':
    main()
