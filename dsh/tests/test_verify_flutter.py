"""Exercise final-package checks with intentionally stale and ambiguous archives."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

SPEC = importlib.util.spec_from_file_location(
    "verify_flutter", Path(__file__).resolve().parents[1] / "verify_flutter.py")
verify_flutter = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(verify_flutter)


class VerifyFlutterTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.pin = dict(revision="a" * 40, flutterMavenVersion="1-test",
                        flutterAndroidPackage="io.legado.dsh.flutter")
        (self.root / "dsh").mkdir()
        (self.root / "dsh/upstream.json").write_text(json.dumps(self.pin), encoding="utf-8")
        self.aar = self.root / ("third_party/dsh-go/app/build/host/outputs/repo/"
            "io/legado/dsh/flutter/flutter_release/1-test/flutter_release-1-test.aar")
        self.aar.parent.mkdir(parents=True)
        self.apk = self.root / "host.apk"
        self.assets = {"assets/flutter_assets/AssetManifest.bin": b"manifest",
                       "assets/flutter_assets/assets/logo.png": b"logo"}
        self.source = {"jni/arm64-v8a/libapp.so": b"AOT", **self.assets}
        self.target = {"lib/arm64-v8a/libapp.so": b"AOT",
                       "lib/arm64-v8a/libflutter.so": b"engine", **self.assets}
        root_patch = patch.object(verify_flutter, "ROOT", self.root)
        root_patch.start()
        self.addCleanup(root_patch.stop)

    def verify(self):
        for path, entries in ((self.aar, self.source), (self.apk, self.target)):
            with zipfile.ZipFile(path, "w") as archive:
                for name, data in entries.items():
                    archive.writestr(name, data)
        return verify_flutter.verify(self.apk)

    def test_valid_package_reports_real_abi_coverage(self):
        self.target["lib/x86_64/libpdf.so"] = b"pdf"
        self.target["assets/unrelated.txt"] = b"host asset"
        result = self.verify()
        self.assertEqual(2, result["assets"])
        self.assertEqual(["arm64-v8a"], result["flutterAbis"])
        self.assertEqual(["x86_64"], result["otherNativeAbis"])

    def test_changed_aot_is_rejected(self):
        self.target["lib/arm64-v8a/libapp.so"] = b"old AOT"
        with self.assertRaisesRegex(ValueError, "different Flutter AOT"):
            self.verify()

    def test_missing_or_extra_aot_is_rejected(self):
        for extra in (False, True):
            with self.subTest(extra=extra):
                self.target.pop("lib/x86_64/libapp.so", None)
                self.target["lib/arm64-v8a/libapp.so"] = b"AOT"
                if extra:
                    self.target["lib/x86_64/libapp.so"] = b"unrelated AOT"
                else:
                    self.target.pop("lib/arm64-v8a/libapp.so")
                with self.assertRaisesRegex(ValueError, "AOT ABIs differ"):
                    self.verify()

    def test_missing_or_empty_engine_is_rejected(self):
        for engine in (None, b""):
            with self.subTest(engine=engine):
                self.target.pop("lib/arm64-v8a/libflutter.so", None)
                if engine is not None:
                    self.target["lib/arm64-v8a/libflutter.so"] = engine
                with self.assertRaisesRegex(ValueError, "missing the arm64 Flutter engine"):
                    self.verify()

    def test_missing_or_stale_extra_assets_are_rejected(self):
        for extra in (False, True):
            with self.subTest(extra=extra):
                self.target = {"lib/arm64-v8a/libapp.so": b"AOT",
                               "lib/arm64-v8a/libflutter.so": b"engine", **self.assets}
                if extra:
                    self.target["assets/flutter_assets/stale.dart"] = b"old"
                else:
                    self.target.pop(next(iter(self.assets)))
                with self.assertRaisesRegex(ValueError, "asset set differs"):
                    self.verify()

    def test_changed_asset_is_rejected(self):
        self.target[next(iter(self.assets))] = b"old"
        with self.assertRaisesRegex(ValueError, "asset differs"):
            self.verify()

    def test_empty_source_assets_are_rejected(self):
        self.source = {"jni/arm64-v8a/libapp.so": b"AOT"}
        with self.assertRaisesRegex(ValueError, "no Flutter assets"):
            self.verify()

    def test_wrong_source_abi_is_rejected(self):
        self.source["jni/x86_64/libapp.so"] = b"unexpected"
        with self.assertRaisesRegex(ValueError, "exactly the configured arm64"):
            self.verify()

    def test_duplicate_entries_are_rejected_in_both_archives(self):
        for source in (False, True):
            with self.subTest(source=source):
                self.verify()
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    with zipfile.ZipFile(self.aar if source else self.apk, "a") as archive:
                        archive.writestr(next(iter(self.assets)), b"duplicate")
                with self.assertRaisesRegex(ValueError, "duplicate ZIP entries"):
                    verify_flutter.verify(self.apk)


if __name__ == "__main__":
    unittest.main()
