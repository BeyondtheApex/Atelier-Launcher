"""Build a relocatable starting Kernel with the same frontend options as ResidentFrontend."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from zipfile import ZipFile


def build(sdk, archive, plugins, output):
    cache = sdk / "bin/cache"
    windows = sys.platform == "win32"
    host = ("windows" if windows else "darwin" if sys.platform == "darwin" else "linux")
    runtime = cache / "dart-sdk/bin" / ("dartaotruntime.exe" if windows else "dartaotruntime")
    # The Dart SDK's frontend and the Flutter frontend are different inputs.
    import platform
    arch = "arm64" if platform.machine().lower() in ("arm64", "aarch64") else "x64"
    frontend = cache / "artifacts/engine" / f"{host}-{arch}" / "frontend_server_aot.dart.snapshot"
    platform_sdk = cache / "artifacts/engine/common/flutter_patched_sdk"
    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as temporary:
        work = Path(temporary)
        source = work / "sources"
        with ZipFile(archive) as project:
            project.extractall(source)
        graph = (source / ".dart_tool/package_config.json").read_bytes()
        uri = "org-dartlang-preview:///"
        args = [runtime, frontend, "--sdk-root", str(platform_sdk) + "/", "--target=flutter",
                "--packages=" + uri + "sources/.dart_tool/package_config.json",
                "--filesystem-root", work, "--filesystem-scheme", "org-dartlang-preview",
                "--incremental", "--enable-asserts", "--no-print-incremental-dependencies",
                "--output-dill=" + str(work / "kernel.dill")]
        plugin_map = json.loads(plugins.read_text("utf8"))
        names = [p["name"] for p in json.loads(graph)["packages"] if p["name"] in plugin_map]
        if names:
            lines = [f"import 'package:{n}/{plugin_map[n][1]}' as {n};" for n in names]
            lines += ["@pragma('vm:entry-point') class _PluginRegistrant {",
                      "@pragma('vm:entry-point') static void register() {"]
            lines += [f"  {n}.{plugin_map[n][0]}.registerWith();" for n in names]
            lines += ["}}"]
            (work / "dart_plugin_registrant.dart").write_bytes(("\n".join(lines) + "\n").encode())
            args += ["--source", uri + "dart_plugin_registrant.dart", "--source",
                     "package:flutter/src/dart_plugin_registrant.dart",
                     "-Dflutter.dart_plugin_registrant=" + uri + "dart_plugin_registrant.dart"]
        result = subprocess.run(args, cwd=work, text=True, input="compile " + uri + "sources/lib/main.dart\n",
                                stdout=subprocess.PIPE, check=True)
        if not result.stdout.rstrip().endswith(" 0"):
            raise RuntimeError(result.stdout)
        (work / "kernel.dill").replace(output / "kernel.dill")
        (output / "graph.sha256").write_text(hashlib.sha256(graph).hexdigest(), "ascii")


if __name__ == "__main__":
    build(*(Path(p).resolve() for p in sys.argv[1:]))
