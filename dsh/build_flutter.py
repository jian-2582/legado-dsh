#!/usr/bin/env python3
"""Build the pinned DSH Flutter source as a reproducible Legado add-to-app AAR."""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

import flutter_host
import flutter_test_paths

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / "build" / "dsh-flutter-module"
SOURCE = ROOT / "third_party" / "dsh-go" / "app"


def run(command, cwd):
    subprocess.run([str(value) for value in command], cwd=cwd, check=True)


def clear_generated_directory(destination):
    # Only this generated module belongs to the preparation script.
    destination.resolve().relative_to(MODULE.resolve())
    if destination.exists():
        if destination.is_symlink():
            raise RuntimeError(f"Unexpected generated-module symlink: {destination}")
        shutil.rmtree(destination)


def sync_directory(source, destination):
    clear_generated_directory(destination)
    shutil.copytree(source, destination)


def prepare_test_sources(include_upstream):
    if include_upstream:
        sync_directory(SOURCE / "test", MODULE / "test")
        flutter_test_paths.relocate_tests(SOURCE, MODULE)
        if flutter_host.apply_test_support(MODULE):
            sync_directory(ROOT / "dsh" / "flutter_upstream_tests", MODULE / "test" / "host_upstream")
    else:
        # A normal AAR preparation must not leave tests from a previous source pin.
        clear_generated_directory(MODULE / "test")
    sync_directory(ROOT / "dsh" / "flutter_tests", MODULE / "test" / "host")


def aar_init_script(source):
    # Publish the Android AAR and sources without requiring plugin Javadoc tooling.
    return re.sub(r"(?m)^([ \t]*)withJavadocJar\(\)[ \t]*$",
                  r"\1// Publish AAR and sources; omit Javadoc.", source)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--flutter-sdk", type=Path, default=os.environ.get("FLUTTER_ROOT"))
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--include-tests", action="store_true",
                        help="Copy pinned upstream tests and fixtures into the generated module")
    args = parser.parse_args()
    if args.flutter_sdk is None:
        command = shutil.which("flutter.bat" if os.name == "nt" else "flutter")
        if not command:
            parser.error("Provide --flutter-sdk or FLUTTER_ROOT")
        args.flutter_sdk = Path(command).resolve().parents[1]
    sdk = args.flutter_sdk.resolve()
    flutter = sdk / "bin" / ("flutter.bat" if os.name == "nt" else "flutter")
    pin = json.loads((ROOT / "dsh" / "upstream.json").read_text(encoding="utf-8"))
    engine = (sdk / "bin" / "cache" / "engine.stamp").read_text().strip()
    if engine != pin["flutterEngineRevision"]:
        raise RuntimeError(f"Use Flutter {pin['flutterVersion']} with engine {pin['flutterEngineRevision']}; found {engine}")
    MODULE.parent.mkdir(parents=True, exist_ok=True)
    if not (MODULE / ".metadata").is_file():
        run([flutter, "create", "--template=module", "--project-name", "dsh_app",
             "--org", "io.github.ccch1mneyyy", "--no-pub", MODULE], ROOT)
    for name in ("lib", "assets", "shaders"):
        if (SOURCE / name).is_dir():
            sync_directory(SOURCE / name, MODULE / name)
    flutter_host.apply(MODULE)
    prepare_test_sources(args.include_tests)
    for name in ("l10n.yaml", "analysis_options.yaml"):
        shutil.copy2(SOURCE / name, MODULE / name)
    package_path = Path(os.path.relpath(SOURCE.parent / "packages", MODULE)).as_posix()
    lock = (SOURCE / "pubspec.lock").read_text(encoding="utf-8")
    lock = lock.replace("path: \"../packages/", f"path: \"{package_path}/")
    (MODULE / "pubspec.lock").write_text(lock, encoding="utf-8")
    pubspec = (SOURCE / "pubspec.yaml").read_text(encoding="utf-8")
    pubspec = pubspec.replace("path: ../packages/", f"path: {package_path}/")
    pubspec = pubspec.replace("\nflutter:\n", "\nflutter:\n  module:\n    androidX: true\n"
                              f"    androidPackage: {pin['flutterAndroidPackage']}\n"
                              "    iosBundleIdentifier: io.github.ccch1mneyyy.dshApp\n", 1)
    (MODULE / "pubspec.yaml").write_text(pubspec, encoding="utf-8")
    run([flutter, "pub", "get", "--enforce-lockfile"], MODULE)
    shutil.copy2(ROOT / "dsh" / "flutter-gradle.properties", MODULE / ".android" / "gradle.properties")
    # Use the host's pinned Gradle distribution after Flutter regenerates .android.
    shutil.copy2(ROOT / "gradle" / "wrapper" / "gradle-wrapper.properties",
                 MODULE / ".android" / "gradle" / "wrapper" / "gradle-wrapper.properties")
    init_source = sdk / "packages" / "flutter_tools" / "gradle" / "aar_init_script.gradle"
    init = MODULE / "aar_init_script.gradle"
    init.write_text(aar_init_script(init_source.read_text(encoding="utf-8")), encoding="utf-8")
    if args.prepare_only:
        return
    gradle = MODULE / ".android" / ("gradlew.bat" if os.name == "nt" else "gradlew")
    run([gradle, "-Dorg.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=768m -XX:+UseSerialGC",
         f"-I={init}", f"-Pflutter-root={sdk}", f"-Poutput-dir={SOURCE / 'build' / 'host'}",
         "-Pis-plugin=false", f"-PbuildNumber={pin['flutterMavenVersion']}",
         "-Ptarget=lib/main.dart", "-Ptarget-platform=android-arm64",
         "--console=plain", "assembleAarRelease"], MODULE / ".android")
    pom = (SOURCE / "build" / "host" / "outputs" / "repo").joinpath(
        *pin["flutterAndroidPackage"].split("."), "flutter_release", pin["flutterMavenVersion"])
    if not (pom / f"flutter_release-{pin['flutterMavenVersion']}.pom").is_file():
        raise RuntimeError(f"Flutter build did not publish the pinned artifact in {pom}")
    print(f"DSH {pin['version']} ({pin['revision']}) AAR ready: {pom}")


if __name__ == "__main__":
    main()
