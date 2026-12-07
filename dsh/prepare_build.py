#!/usr/bin/env python3
"""Prepare the pinned Flutter Maven repository and verified Android runtime for a host build.

Requires Python 3.11+, curl, npm, JDK 21, Android SDK and the pinned Flutter SDK.
Generated archives are not source files. Run this before Gradle in clean checkouts.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from types import SimpleNamespace

import repack_runtime
import verify_runtime

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def run(*arguments):
    subprocess.run([sys.executable, *map(str, arguments)], cwd=ROOT, check=True)


def runtime_is_present(pin):
    assets = ROOT / "dsh/src/main/assets/runtime"
    manifest_path = assets / "manifest.json"
    if not manifest_path.is_file():
        return False
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    try:
        verify_runtime.verify_provenance(manifest, pin)
    except ValueError:
        return False
    return ((assets / manifest["rootfs"]).is_file()
            and all((ROOT / "dsh/src/main/jniLibs" / manifest["abi"] / name).is_file()
                    for name in manifest["jniLibs"]))


def verify(assets, jni):
    verify_runtime.verify(SimpleNamespace(apk=None, assets=assets, jni=jni))


def install_runtime(staged):
    assets, jni = staged / "assets/runtime", staged / "jniLibs"
    # Validate the complete staged payload before touching a working installation.
    verify(assets, jni)
    files = []
    for source_root, target_root in ((assets, ROOT / "dsh/src/main/assets/runtime"),
                                     (jni, ROOT / "dsh/src/main/jniLibs")):
        for source in sorted(source_root.rglob("*")):
            if source.is_file():
                target = target_root / source.relative_to(source_root)
                target.resolve().relative_to(ROOT.resolve())
                files.append((source, target))
    # Stage and verify every changed file before publishing any of them. Keep the
    # previous payload until the whole operation passes readback, manifest last.
    files.sort(key=lambda pair: pair[1] == ROOT / "dsh/src/main/assets/runtime/manifest.json")
    temporary_root = ROOT / "build"
    temporary_root.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="dsh-install-", dir=temporary_root))
    published = []
    retain_recovery = False
    try:
        prepared = []
        for index, (source, target) in enumerate(files):
            expected = digest(source)
            if target.is_file() and digest(target) == expected:
                continue
            temporary = work / f"new-{index}"
            with temporary.open("wb") as output, source.open("rb") as incoming:
                shutil.copyfileobj(incoming, output)
            if digest(temporary) != expected:
                raise ValueError("Runtime copy differs from validated staging: " + str(source))
            backup = None
            if target.exists():
                backup = work / f"old-{index}"
                previous = digest(target)
                shutil.copyfile(target, backup)
                if digest(backup) != previous:
                    raise ValueError("Runtime backup differs from installed file: " + str(target))
            prepared.append((temporary, target, expected, backup))
        for temporary, target, expected, backup in prepared:
            target.parent.mkdir(parents=True, exist_ok=True)
            # Record before replace so failures after an OS write also roll back.
            published.append((target, backup))
            os.replace(temporary, target)
            if digest(target) != expected:
                raise ValueError("Runtime readback differs from staging: " + str(target))
    except BaseException as error:
        rollback_errors = []
        for target, backup in reversed(published):
            try:
                if backup is None:
                    target.unlink(missing_ok=True)
                else:
                    os.replace(backup, target)
            except OSError as rollback_error:
                rollback_errors.append(str(target) + ": " + str(rollback_error))
        if rollback_errors:
            retain_recovery = True
            raise RuntimeError("Runtime rollback incomplete; recovery files retained in "
                               + str(work) + ": " + "; ".join(rollback_errors)) from error
        raise
    finally:
        if not retain_recovery:
            shutil.rmtree(work)
    print("Installed verified runtime payload", flush=True)


def prepare_runtime(args, pin):
    if not args.force_runtime and runtime_is_present(pin):
        verify(ROOT / "dsh/src/main/assets/runtime", ROOT / "dsh/src/main/jniLibs")
        print("Existing runtime matches pinned source", flush=True)
        return
    base = pin["runtimeBase"]
    apk = args.runtime_apk
    if apk is None:
        release = base["release"]
        filename = f"dsh-go-{release.removeprefix('v')}-arm64.apk"
        apk = ROOT / "build/dsh-downloads" / filename
        url = (pin["repository"].removesuffix(".git")
               + f"/releases/download/{release}/{filename}")
        repack_runtime.fetch(url, apk, base["apkSha256"])
    if digest(apk) != base["apkSha256"]:
        raise ValueError("Runtime base APK differs from upstream.json: " + str(apk))
    build = ROOT / "build"
    build.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="dsh-prepare-", dir=build))
    try:
        if args.engine_prefix is None:
            inputs = work / "inputs"
            run(ROOT / "dsh/prepare_runtime.py", "--out", inputs)
            engine, bridge = inputs / "engine", inputs / "bridge"
        else:
            engine, bridge = args.engine_prefix, args.bridge_prefix
        staged = work / "runtime"
        run(ROOT / "dsh/repack_runtime.py", "--apk", apk, "--engine-prefix", engine,
            "--bridge-prefix", bridge, "--out", staged)
        install_runtime(staged)
    except Exception:
        print("Failed preparation retained for inspection: " + str(work), file=sys.stderr)
        raise
    else:
        work.resolve().relative_to(build.resolve())
        shutil.rmtree(work)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--flutter-sdk", type=Path)
    parser.add_argument("--runtime-apk", type=Path,
                        help="Local official baseline APK; otherwise download the pinned release")
    parser.add_argument("--runtime-only", action="store_true")
    parser.add_argument("--force-runtime", action="store_true",
                        help="Rebuild even when a complete runtime for this revision is installed")
    parser.add_argument("--engine-prefix", type=Path)
    parser.add_argument("--bridge-prefix", type=Path)
    args = parser.parse_args()
    if (args.engine_prefix is None) != (args.bridge_prefix is None):
        parser.error("--engine-prefix and --bridge-prefix must be supplied together")
    for name in ("runtime_apk", "engine_prefix", "bridge_prefix"):
        value = getattr(args, name)
        if value is not None:
            setattr(args, name, value.resolve())
    pin = json.loads((ROOT / "dsh/upstream.json").read_text(encoding="utf-8"))
    if not args.runtime_only:
        arguments = [ROOT / "dsh/build_flutter.py"]
        if args.flutter_sdk is not None:
            arguments += ["--flutter-sdk", args.flutter_sdk.resolve()]
        run(*arguments)
    prepare_runtime(args, pin)


if __name__ == "__main__":
    main()
