"""Package the Linux Dart CLI compiler and snapshot generator matching the shipped VM runtime."""
import argparse
from hashlib import sha256
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


MEMBERS = {
    "bin/snapshots/gen_kernel_aot.dart.snapshot": "dd52f2bddac02f63f167706d6ef4a15a74c6b0c82b5106a9a944e5051ad0d3ac",
    "bin/utils/gen_snapshot": "7e9a54fb4fcf31ebe01c8417423b245129b274339a4b86fcac1945b8cddcef0f",
    "lib/_internal/vm_platform_product.dill": "fc28994e55781bf8acfca582020058cf12a517b4feecdef5c4aa84f39a2b347e",
}


def package(source, target):
    with ZipFile(source) as sdk, ZipFile(target, "w") as bundle:
        for path, expected in MEMBERS.items():
            data = sdk.read("dart-sdk/" + path)
            if sha256(data).hexdigest() != expected:
                raise ValueError(f"SDK mismatch for {path}")
            info = ZipInfo("dart-cli/" + Path(path).name)
            info.external_attr = 0o644 << 16
            bundle.writestr(info, data, compress_type=ZIP_DEFLATED)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sdk", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    package(args.sdk, args.target)
