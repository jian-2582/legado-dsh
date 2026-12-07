#!/usr/bin/env python3
"""Regenerate the text adaptation patch against the pinned DSH Android sources."""
import argparse
import difflib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TEXT = {".kt", ".xml", ".mjs", ".md", ".txt"}


def sources(root, upstream=False):
    result = {}
    for path in root.rglob("*"):
        if not path.is_file() or path.suffix not in TEXT:
            continue
        relative = path.relative_to(root)
        if relative.parts[:2] == ("assets", "runtime"):
            continue
        if upstream and relative.parts[0] == "kotlin":
            relative = Path("java", *relative.parts[1:])
        result[relative.as_posix()] = path
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    before = sources(ROOT / "third_party/dsh-go/app/android/app/src/main", upstream=True)
    after = sources(ROOT / "dsh/src/main")
    output = []
    for name in sorted(before.keys() | after.keys()):
        old = before[name].read_text(encoding="utf-8").splitlines(True) if name in before else []
        new = after[name].read_text(encoding="utf-8").splitlines(True) if name in after else []
        diff = difflib.unified_diff(old, new,
                                   fromfile="a/" + name if name in before else "/dev/null",
                                   tofile="b/" + name if name in after else "/dev/null")
        for line in diff:
            output.append(line if line.endswith("\n") else line + "\n\\ No newline at end of file\n")
    content = "".join(output)
    target = ROOT / "dsh/patches/legado-native.patch"
    if args.check:
        if not target.exists() or target.read_text(encoding="utf-8") != content:
            raise SystemExit("Native adaptation patch is stale; run python dsh/update_native_patch.py")
    else:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8", newline="\n")
    print("Native adaptation patch is current")


if __name__ == "__main__":
    main()
