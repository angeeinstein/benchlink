#!/usr/bin/env python3
"""The device library's version: the same everywhere, and a new one for every change.

  python firmware/tools/version_check.py                 # the four places agree, CHANGELOG has it
  python firmware/tools/version_check.py --base REF      # also: library changes since REF bump it

The version is kept in idf_component.yml (the one other projects see), library.json,
library.properties and the default agent version in Device.h; CHANGELOG.md has a section for it.
CI runs it on every pull request with the target branch as REF; tags are made from it on main.
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

LIB = Path(__file__).resolve().parent.parent / "benchlink"
REL = "firmware/benchlink"
SOURCES = {
    "idf_component.yml": r'^version:\s*"([^"]+)"',
    "library.json": r'"version":\s*"([^"]+)"',
    "library.properties": r"^version=(\S+)",
    "src/benchlink/Device.h": r'benchlink-esp32/([0-9][^"]*)"',
}
SEMVER = re.compile(r"^\d+\.\d+\.\d+$")


def versions(read) -> dict[str, str | None]:
    out = {}
    for name, rx in SOURCES.items():
        text = read(name)
        m = re.search(rx, text or "", re.MULTILINE)
        out[name] = m.group(1) if m else None
    return out


def git(*args: str) -> str:
    return subprocess.run(["git", *args], capture_output=True, text=True, check=True).stdout


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base", help="git ref to compare with (the pull request's target)")
    ap.add_argument("--print", action="store_true", help="print the version and exit")
    ns = ap.parse_args(argv)

    now = versions(lambda n: (LIB / n).read_text(encoding="utf-8"))
    found = set(now.values())
    if None in found or len(found) != 1:
        print("The library's version differs between its files (they must all be the same):", file=sys.stderr)
        for n, v in now.items():
            print(f"  {REL}/{n}: {v}", file=sys.stderr)
        return 1
    version = found.pop()
    if ns.print:
        print(version)
        return 0
    if not SEMVER.match(version):
        print(f"version {version!r} is not MAJOR.MINOR.PATCH", file=sys.stderr)
        return 1
    changelog = (LIB / "CHANGELOG.md").read_text(encoding="utf-8")
    if not re.search(rf"^## {re.escape(version)}\s*$", changelog, re.MULTILINE):
        print(f"{REL}/CHANGELOG.md has no section '## {version}': say what changed in it", file=sys.stderr)
        return 1

    if ns.base:
        # what ends up in a firmware: not the docs and not the examples
        changed = [f for f in git("diff", "--name-only", f"{ns.base}...HEAD", "--", REL).split()
                   if not f.endswith(".md") and f"{REL}/examples/" not in f]
        if changed:
            def at_base(name: str) -> str:
                try:
                    return git("show", f"{ns.base}:{REL}/{name}")
                except subprocess.CalledProcessError:
                    return ""
            before = versions(at_base)["idf_component.yml"]
            def key(v: str | None) -> tuple[int, ...]:
                return tuple(int(x) for x in v.split(".")) if v and SEMVER.match(v) else (-1,)
            released = git("tag", "-l", f"firmware-v{version}").strip()
            if released or (before and key(version) < key(before)):
                why = f"firmware-v{version} is released already" if released else f"it is lower than {before}"
                print(f"The library changed but its version {version} cannot be used: {why}. Choose a higher version.",
                      file=sys.stderr)
                return 1
            if before == version:
                print(f"The library changed ({', '.join(changed[:5])}{' ...' if len(changed) > 5 else ''}) "
                      f"but its version is still {version}.", file=sys.stderr)
                print("Raise it in idf_component.yml, library.json, library.properties and Device.h (a patch for a fix, "
                      "a minor version for a new feature or, while it is 0.x, an API change) and add it to CHANGELOG.md.",
                      file=sys.stderr)
                return 1
            print(f"library changed: {before} -> {version}")
    print(f"library version {version}: consistent")
    return 0


if __name__ == "__main__":
    sys.exit(main())
