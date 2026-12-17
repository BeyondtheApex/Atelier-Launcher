"""Collect license texts and upstream provenance for the two compiler runtimes."""

import argparse
import gzip
import hashlib
import io
import json
import tarfile
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


def packages(index):
    records = gzip.decompress(index.read_bytes()).decode().split("\n\n")
    fields = (dict(line.split(": ", 1) for line in record.splitlines()
                   if ": " in line and not line.startswith(" ")) for record in records)
    return {row["Package"]: row for row in fields if "Package" in row}


def data_tar(path, checksum=None):
    archive = path.read_bytes()
    if checksum and hashlib.sha256(archive).hexdigest() != checksum:
        raise ValueError(f"Package checksum mismatch: {path}")
    if not archive.startswith(b"!<arch>\n"):
        raise ValueError(f"Invalid Debian package: {path}")
    offset = 8
    while offset + 60 <= len(archive):
        header = archive[offset:offset + 60]
        size = int(header[48:58].strip())
        offset += 60
        if header[:16].startswith(b"data.tar"):
            return tarfile.open(fileobj=io.BytesIO(archive[offset:offset + size]))
        offset += size + size % 2
    raise ValueError(f"Missing data archive: {path}")


def collect_notices(tar, directory, common, files):
    paths = []
    for member in tar:
        if Path(member.name).parent.name != directory:
            continue
        name = Path(member.name).name
        if name.split(".")[0].upper() not in {"COPYING", "COPYRIGHT", "LICENSE", "LICENCE"}:
            continue
        if member.issym():
            target = Path(member.linkname).name
            path = "common/" + target
            content = common[target]
        elif member.isfile():
            path = f"{directory}/{name}"
            content = tar.extractfile(member).read()
        else:
            continue
        # Share identical texts between architectures while preserving version-specific notices.
        if path in files and files[path] != content:
            path += "." + hashlib.sha256(content).hexdigest()[:12]
        files[path] = content
        paths.append(path)
    if not paths:
        raise ValueError(f"No license notices for {directory}")
    return paths


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for argument in ("arm-artifacts", "x64-artifacts", "termux-licenses", "qemu-common", "output"):
        cli.add_argument(argument.replace("-", "_"), type=Path)
    args = cli.parse_args()
    arm_index = packages(args.arm_artifacts / "Packages.gz")
    with data_tar(args.termux_licenses, arm_index["termux-licenses"]["SHA256"]) as tar:
        common = {Path(m.name).name: tar.extractfile(m).read() for m in tar if m.isfile() and "/LICENSES/" in m.name}
    files = {}
    sources = []
    toolchain = Path(__file__).resolve().parent
    lock = json.loads((toolchain / "qemu-x64.lock.json").read_text(encoding="utf-8"))
    for abi, artifacts in [("arm64-v8a", args.arm_artifacts), ("x86_64", args.x64_artifacts)]:
        index = packages(artifacts / "Packages.gz")
        for row in lock:
            package = row["package"]
            metadata = index[package]
            checksum = metadata["SHA256"]
            if abi == "x86_64" and checksum != row["sha256"]:
                raise ValueError(f"x86_64 input lock changed for {package}")
            with data_tar(artifacts / "termux-libs" / (package + ".deb"), checksum) as tar:
                if package == "libdw":
                    # Both binary packages are built from elfutils; notices ship with libelf.
                    with data_tar(artifacts / "termux-libs/libelf.deb", index["libelf"]["SHA256"]) as parent:
                        notices = collect_notices(parent, "libelf", common, files)
                elif package == "qemu-user-x86-64":
                    with data_tar(args.qemu_common, arm_index["qemu-common"]["SHA256"]) as parent:
                        notices = collect_notices(parent, "qemu-system-x86-64-headless", common, files)
                else:
                    notices = collect_notices(tar, package, common, files)
            sources.append(dict(abi=abi, package=package, version=metadata["Version"],
                                url="https://packages.termux.dev/apt/termux-main/" + metadata["Filename"],
                                sha256=checksum, libraries=sorted(row["files"].values()), notices=notices))
    with data_tar(args.arm_artifacts / "glibc-amd64.deb") as tar:
        files["glibc/copyright"] = tar.extractfile("./usr/share/doc/libc6/copyright").read()
    with ZipFile(toolchain / "android-x64-gen_snapshot.zip") as snapshot:
        files["flutter/LICENSE.gen_snapshot.md"] = snapshot.read("LICENSE.gen_snapshot.md")
    with ZipFile(toolchain / "offline-pub.zip") as dart:
        for name in ("LICENSE", "NOTICES.md"):
            files["dart/" + name] = dart.read(name)
    files["packages.json"] = json.dumps(sources, indent=2).encode() + b"\n"
    with ZipFile(args.output, "w") as out:
        for path, content in sorted(files.items()):
            out.writestr(ZipInfo(path), content, compress_type=ZIP_DEFLATED)


if __name__ == "__main__":
    main()
