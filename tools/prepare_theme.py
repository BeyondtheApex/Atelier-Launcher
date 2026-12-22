"""Expose the default theme submodule at Flutter's standard project paths."""
import os
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
THEME = ROOT / 'default-project'
DIRECTORIES = ('lib', 'assets')
FILES = ('pubspec.yaml', 'pubspec.lock', 'launcher.json', 'l10n.yaml')


def prepare():
    for name in DIRECTORIES + FILES:
        source = THEME / name
        if not (source.is_dir() if name in DIRECTORIES else source.is_file()):
            raise SystemExit(f'Missing {source}. Initialize the default-project submodule first.')
        target = ROOT / name
        if os.path.lexists(target) and not os.path.samefile(source, target):
            raise SystemExit(f'Unmanaged path: {target}. Move it aside before preparing the theme.')

    for name in DIRECTORIES:
        source, target = THEME / name, ROOT / name
        if target.exists():
            continue
        if os.name == 'nt':
            subprocess.run(['cmd.exe', '/d', '/c', 'mklink', '/J', str(target), str(source)], check=True)
        else:
            target.symlink_to(source.relative_to(ROOT), target_is_directory=True)
    for name in FILES:
        source, target = THEME / name, ROOT / name
        if not target.exists():
            if os.name == 'nt':
                os.link(source, target)
            else:
                target.symlink_to(source.relative_to(ROOT))
    print('Flutter project ready:', THEME)


if __name__ == '__main__':
    prepare()
