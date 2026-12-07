"""Reject stale runtime inputs even when the archive matches its own manifest."""
import copy
import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest
from types import SimpleNamespace
import warnings
import zipfile
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location(
    "verify_runtime_provenance", Path(__file__).resolve().parents[1] / "verify_runtime.py")
runtime = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runtime)


class RuntimeProvenanceTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        (root / "dsh").mkdir()
        (root / "runtime").mkdir()
        recipe = b"pinned recipe\n"
        (root / "dsh/repack_runtime.py").write_bytes(recipe)
        (root / "runtime/build-runtime.sh").write_text(
            'PROOT_VERSION="5.1.2"\n  [proot_5.1.2_aarch64.deb]=' + "c" * 64 + "\n",
            encoding="utf-8")
        self.pin = dict(revision="a" * 40, runtimeBase=dict(apkSha256="b" * 64))
        self.manifest = dict(abi="arm64-v8a", prootVersion="5.1.2", build=dict(
            upstreamRevision="a" * 40, repackagedFromApkSha256="b" * 64,
            repackRecipeSha256=hashlib.sha256(recipe).hexdigest(), prootDebSha256="c" * 64))
        for name, value in (("ROOT", root), ("RUNTIME", root / "runtime")):
            applied = patch.object(runtime, name, value)
            applied.start()
            self.addCleanup(applied.stop)

    def test_exact_pins_are_accepted(self):
        runtime.verify_provenance(self.manifest, self.pin)

    def test_each_stale_build_input_is_rejected(self):
        for field in ("upstreamRevision", "repackagedFromApkSha256",
                      "repackRecipeSha256", "prootDebSha256"):
            with self.subTest(field=field):
                manifest = copy.deepcopy(self.manifest)
                manifest["build"][field] = "0" * 64
                with self.assertRaises(ValueError):
                    runtime.verify_provenance(manifest, self.pin)

    def test_missing_build_provenance_is_rejected(self):
        self.manifest.pop("build")
        with self.assertRaisesRegex(ValueError, "pinned upstream revision"):
            runtime.verify_provenance(self.manifest, self.pin)

    def test_old_proot_version_is_rejected(self):
        self.manifest["prootVersion"] = "5.1.1"
        with self.assertRaisesRegex(ValueError, "PRoot version"):
            runtime.verify_provenance(self.manifest, self.pin)

    def test_unpinned_architecture_is_rejected(self):
        self.manifest["abi"] = "armeabi-v7a"
        with self.assertRaisesRegex(ValueError, "PRoot package"):
            runtime.verify_provenance(self.manifest, self.pin)


class RuntimeApkArchiveTest(unittest.TestCase):
    def test_duplicate_apk_members_are_rejected_before_selecting_payload(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "dsh").mkdir()
            (root / "dsh/upstream.json").write_text("{}", encoding="utf-8")
            (root / "runtime/lib").mkdir(parents=True)
            (root / "runtime/patches").mkdir()
            (root / "runtime/patches/pins.json").write_text("{}", encoding="utf-8")
            (root / "runtime/lib/rtbuild.py").write_text(
                "def select_dsh_patches(*args): return [], None\n", encoding="utf-8")
            for name in ("assets/runtime/manifest.json", "assets/runtime/rootfs-arm64-v8a.tar.xz",
                         "lib/arm64-v8a/libproot.so", "classes.dex"):
                with self.subTest(member=name):
                    apk = root / "duplicate.apk"
                    with warnings.catch_warnings():
                        warnings.simplefilter("ignore", UserWarning)
                        with zipfile.ZipFile(apk, "w") as archive:
                            archive.writestr(name, b"first")
                            archive.writestr(name, b"second")
                    with patch.object(runtime, "ROOT", root), patch.object(runtime, "RUNTIME", root / "runtime"):
                        with self.assertRaisesRegex(ValueError, "Duplicate APK ZIP entries"):
                            runtime.verify(SimpleNamespace(apk=apk))


if __name__ == "__main__":
    unittest.main()
