# SPDX-License-Identifier: GPL-3.0-or-later
"""Publish both Android realms through the existing private Dock catalogue."""
import fcntl
import json
import os
from pathlib import Path
import shutil
import tempfile


def atomic_file(path, data):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        try:
            out.write(data)
            out.flush()
            os.replace(out.name, path)
        finally:
            Path(out.name).unlink(missing_ok=True)


def publish_catalog(root):
    # Lock the session directory itself, including the first/last provider transition.
    lock = os.open(root, os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX)
        dest = root / "android-apps"
        rows, icons = [], set()
        present = False
        for directory, prefix in [("cloud-apps", ""), ("phone-apps", "9phone.")]:
            src = root / directory
            try:
                entries = json.loads((src / "apps.json").read_bytes())
            except FileNotFoundError:
                continue
            present = True
            dest.mkdir(mode=0o700, exist_ok=True)
            for entry in entries:
                name = entry["icon"] + ".png"
                if not (dest / name).exists():
                    try:
                        os.link(src / name, dest / name)
                    except FileNotFoundError:
                        continue
                icons.add(name)
                rows.append(dict(entry, package=prefix + entry["package"]))
        if not present:
            shutil.rmtree(dest, ignore_errors=True)
            return
        atomic_file(dest / "apps.json", json.dumps(rows, ensure_ascii=False).encode())
        for f in dest.glob("*.png"):
            if f.name not in icons:
                f.unlink()
    finally:
        os.close(lock)
