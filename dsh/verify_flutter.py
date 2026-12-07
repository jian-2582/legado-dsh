#!/usr/bin/env python3
"""Check that a host APK contains the pinned local Flutter AAR's AOT code and assets."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def digest(archive, name):
    with archive.open(name) as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify(apk):
    pin = json.loads((ROOT / "dsh/upstream.json").read_text(encoding="utf-8"))
    version = pin["flutterMavenVersion"]
    aar = ROOT.joinpath("third_party/dsh-go/app/build/host/outputs/repo",
        *pin["flutterAndroidPackage"].split("."), "flutter_release", version,
        f"flutter_release-{version}.aar")
    if not aar.is_file():
        raise FileNotFoundError(f"Build the pinned Flutter AAR first: {aar}")
    with zipfile.ZipFile(aar) as source, zipfile.ZipFile(apk) as target:
        for label, archive in (("Pinned Flutter AAR", source), ("Host APK", target)):
            duplicates = sorted(name for name, count in Counter(archive.namelist()).items()
                                if count > 1)
            if duplicates:
                raise ValueError(f"{label} contains duplicate ZIP entries: {', '.join(duplicates)}")
        source_aot = {name.split("/")[1]: name for name in source.namelist()
                      if name.startswith("jni/") and name.endswith("/libapp.so")}
        if set(source_aot) != {"arm64-v8a"}:
            raise ValueError("Pinned Flutter AAR must contain exactly the configured arm64 AOT code")
        target_aot = {name.split("/")[1] for name in target.namelist()
                      if name.startswith("lib/") and name.endswith("/libapp.so")}
        if target_aot != set(source_aot):
            raise ValueError("Host APK Flutter AOT ABIs differ from the pinned AAR")
        expected = digest(source, source_aot["arm64-v8a"])
        if digest(target, "lib/arm64-v8a/libapp.so") != expected:
            raise ValueError("Host APK contains different Flutter AOT code from the pinned AAR")
        engine = "lib/arm64-v8a/libflutter.so"
        if engine not in target.namelist() or target.getinfo(engine).file_size == 0:
            raise ValueError("Host APK is missing the arm64 Flutter engine")
        assets = {name for name in source.namelist()
                  if name.startswith("assets/flutter_assets/") and not name.endswith("/")}
        if not assets:
            raise ValueError("Pinned Flutter AAR contains no Flutter assets")
        target_assets = {name for name in target.namelist()
                         if name.startswith("assets/flutter_assets/") and not name.endswith("/")}
        if assets != target_assets:
            missing = sorted(assets - target_assets)
            unexpected = sorted(target_assets - assets)
            raise ValueError(f"Host Flutter asset set differs: missing={missing}, unexpected={unexpected}")
        for name in sorted(assets):
            if digest(source, name) != digest(target, name):
                raise ValueError(f"Host Flutter asset differs from the pinned AAR: {name}")
        native_abis = {name.split("/")[1] for name in target.namelist()
                       if name.startswith("lib/") and name.endswith(".so")}
    return dict(sourceRevision=pin["revision"], flutterMavenVersion=version,
                assets=len(assets), libappSha256=expected, flutterAbis=sorted(source_aot),
                otherNativeAbis=sorted(native_abis - set(source_aot)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    args = parser.parse_args()
    print(json.dumps(verify(args.apk), indent=2))


if __name__ == "__main__":
    main()
