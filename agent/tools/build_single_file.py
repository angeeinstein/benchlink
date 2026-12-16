"""Build dist/benchlink-agent.pyzw: the whole agent (with websockets and tomli) in one file.

    python tools/build_single_file.py [--out dist/benchlink-agent.pyzw]

The result is a Python zip application (PEP 441). On Windows a double-click opens the window
(.pyzw runs with pythonw, so no console). From a terminal it is the normal command-line agent:

    python benchlink-agent.pyzw                     # window
    python benchlink-agent.pyzw -c agent.toml run   # command line, as python -m benchlink_agent

Only pure-Python code goes in: compiled speedups of websockets are left out (websockets falls
back to Python), so one file runs on Windows, Linux and macOS with Python 3.10 or newer.
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
import tempfile
import zipapp
from pathlib import Path

HERE = Path(__file__).resolve().parent.parent  # agent/
VENDORED = ["websockets>=13", "tomli>=1.1"]

MAIN = '''\
"""benchlink agent (single-file build). No arguments: the window; otherwise the command line."""
import sys

from benchlink_agent.main import main

sys.exit(main(sys.argv[1:] or ["gui"]))
'''


def build(out: Path) -> Path:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp) / "app"
        shutil.copytree(HERE / "benchlink_agent", root / "benchlink_agent", ignore=shutil.ignore_patterns("__pycache__", "*.pyc"))
        subprocess.run(
            [sys.executable, "-m", "pip", "install", "--quiet", "--no-compile", "--no-deps", "--target", str(root), *VENDORED],
            check=True,
        )
        for p in list(root.rglob("*")):
            # compiled extensions are platform-specific; the pure-Python fallbacks are used instead
            if p.is_file() and p.suffix in (".so", ".pyd", ".dylib", ".c", ".pyc"):
                p.unlink()
            elif p.is_dir() and p.name in ("__pycache__", "bin"):
                shutil.rmtree(p, ignore_errors=True)
        (root / "__main__.py").write_text(MAIN, encoding="utf-8")
        out.parent.mkdir(parents=True, exist_ok=True)
        # No "#!" line: on Windows the py launcher would follow "/usr/bin/env python3" and may find
        # the Microsoft Store stub python3.exe; without it the installed default Python is used
        # (pyw.exe for .pyzw, i.e. without a console window). Elsewhere: python3 benchlink-agent.pyzw
        zipapp.create_archive(root, out, interpreter=None, compressed=True)
    return out


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--out", default=str(HERE / "dist" / "benchlink-agent.pyzw"))
    out = build(Path(ap.parse_args().out))
    print(f"built {out} ({out.stat().st_size // 1024} KiB)")
