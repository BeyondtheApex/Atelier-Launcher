"""Extract the offline pub CLI from the same Linux SDK as the on-device frontend."""
import argparse
from copy import copy
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile
from hashlib import sha256

ENGINE = "4d35714800b9266b6693a58e1225ecd7e9e45ed7"
MEMBERS = {"dart-sdk/bin/snapshots/dartdev_aot.dart.snapshot": "dartdev.snapshot",
           "dart-sdk/LICENSE": "LICENSE", "LICENSE.dart_sdk_archive.md": "NOTICES.md",
           "dart-sdk/version": "version"}

def package(source: Path, destination: Path):
    with ZipFile(source) as sdk:
        if sdk.read("dart-sdk/version").decode().strip() != "3.14.0":
            raise ValueError("Expected the Flutter 3.50.1 Dart SDK")
        if sdk.read("dart-sdk/revision").decode().strip() != "fa8c1270c374c1346931583a17c3b7f278d3822d":
            raise ValueError("Unexpected SDK revision")
        with ZipFile(destination, "w", ZIP_DEFLATED) as bundle:
            for name, output in MEMBERS.items():
                info = copy(sdk.getinfo(name))
                info.filename = output
                data = sdk.read(name)
                if output == "dartdev.snapshot" and sha256(data).hexdigest() != "806f717ded871f2f050963f39b7501ad90a9ce914fe1815aabd93d3230966e16":
                    raise ValueError("Unexpected Linux x64 CLI snapshot")
                bundle.writestr(info, data, compress_type=ZIP_DEFLATED)
                print(output, sha256(data).hexdigest())

if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("sdk", type=Path, help=f"dart-sdk-linux-x64.zip from flutter/{ENGINE}")
    cli.add_argument("output", type=Path)
    args = cli.parse_args()
    package(args.sdk, args.output)
