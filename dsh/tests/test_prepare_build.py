"""Runtime preparation must preserve the working payload on validation/copy failures."""
import importlib.util
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

DSH = Path(__file__).resolve().parents[1]


def load(name):
    spec = importlib.util.spec_from_file_location(name, DSH / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


with patch.dict(sys.modules, {name: load(name) for name in ("repack_runtime", "verify_runtime")}):
    prepare = load("prepare_build")


class InstallRuntimeTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.staged = self.root / "staged"
        self.entries = {
            "assets/runtime/manifest.json": b"new manifest",
            "assets/runtime/rootfs-arm64-v8a.tar.xz": b"new archive",
            "assets/runtime/licenses/notice.txt": b"license",
            "jniLibs/arm64-v8a/libproot.so": b"new proot",
        }
        for name, value in self.entries.items():
            p = self.staged / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(value)
        self.assets = self.root / "dsh/src/main/assets/runtime"
        self.assets.mkdir(parents=True)
        (self.assets / "manifest.json").write_bytes(b"old manifest")
        (self.assets / "rootfs-arm64-v8a.tar.xz").write_bytes(b"old archive")
        for applied in (patch.object(prepare, "ROOT", self.root),
                        patch.object(prepare, "verify")):
            applied.start()
            self.addCleanup(applied.stop)

    def assert_old_payload(self):
        self.assertEqual(b"old manifest", (self.assets / "manifest.json").read_bytes())
        self.assertEqual(b"old archive", (self.assets / "rootfs-arm64-v8a.tar.xz").read_bytes())
        self.assertEqual([], list(self.root.rglob(".dsh-*.tmp")))

    def test_failed_validation_preserves_existing_payload(self):
        prepare.verify.side_effect = ValueError("bad payload")
        with self.assertRaisesRegex(ValueError, "bad payload"):
            prepare.install_runtime(self.staged)
        self.assert_old_payload()

    def test_copy_error_preserves_previous_archive_and_manifest(self):
        with patch.object(prepare.shutil, "copyfileobj", side_effect=OSError("disk full")):
            with self.assertRaisesRegex(OSError, "disk full"):
                prepare.install_runtime(self.staged)
        self.assert_old_payload()

    def test_corrupt_copy_is_rejected_before_publication(self):
        def corrupt(source, destination):
            destination.write(b"corrupt")
        with patch.object(prepare.shutil, "copyfileobj", side_effect=corrupt):
            with self.assertRaisesRegex(ValueError, "differs from validated staging"):
                prepare.install_runtime(self.staged)
        self.assert_old_payload()

    def test_late_copy_error_preserves_all_previous_files(self):
        license_file = self.assets / "licenses/notice.txt"
        license_file.parent.mkdir()
        license_file.write_bytes(b"old license")
        original = prepare.shutil.copyfileobj

        def fail_archive(source, destination):
            if Path(source.name).name.endswith(".tar.xz"):
                raise OSError("disk full after license copy")
            return original(source, destination)

        with patch.object(prepare.shutil, "copyfileobj", side_effect=fail_archive):
            with self.assertRaisesRegex(OSError, "disk full after license copy"):
                prepare.install_runtime(self.staged)
        self.assert_old_payload()
        self.assertEqual(b"old license", license_file.read_bytes())

    def test_late_replace_error_rolls_back_archive_and_new_files(self):
        original = os.replace
        manifest = self.assets / "manifest.json"

        def fail_manifest(source, destination):
            if Path(destination) == manifest and Path(source).read_bytes() == b"new manifest":
                raise PermissionError("manifest locked")
            return original(source, destination)

        with patch.object(prepare.os, "replace", side_effect=fail_manifest):
            with self.assertRaisesRegex(PermissionError, "manifest locked"):
                prepare.install_runtime(self.staged)
        self.assert_old_payload()
        self.assertFalse((self.assets / "licenses/notice.txt").exists())
        self.assertFalse((self.root / "dsh/src/main/jniLibs/arm64-v8a/libproot.so").exists())

    def test_readback_failure_restores_previously_installed_archive(self):
        original = os.replace
        archive = self.assets / "rootfs-arm64-v8a.tar.xz"

        def corrupt_archive(source, destination):
            result = original(source, destination)
            if Path(destination) == archive and Path(source).name.startswith("new-"):
                archive.write_bytes(b"corrupt readback")
            return result

        with patch.object(prepare.os, "replace", side_effect=corrupt_archive):
            with self.assertRaisesRegex(ValueError, "Runtime readback differs"):
                prepare.install_runtime(self.staged)
        self.assert_old_payload()
        self.assertFalse((self.assets / "licenses/notice.txt").exists())
        self.assertEqual([], list((self.root / "build").glob("dsh-install-*")))

    def test_interrupted_publication_rolls_back(self):
        original = os.replace
        manifest = self.assets / "manifest.json"

        def interrupt_manifest(source, destination):
            if Path(destination) == manifest and Path(source).read_bytes() == b"new manifest":
                raise KeyboardInterrupt()
            return original(source, destination)

        with patch.object(prepare.os, "replace", side_effect=interrupt_manifest):
            with self.assertRaises(KeyboardInterrupt):
                prepare.install_runtime(self.staged)
        self.assert_old_payload()
        self.assertFalse((self.assets / "licenses/notice.txt").exists())

    def test_rollback_failure_retains_recovery_files_and_original_error(self):
        original = os.replace
        manifest = self.assets / "manifest.json"
        archive = self.assets / "rootfs-arm64-v8a.tar.xz"

        def fail_publication_and_recovery(source, destination):
            if Path(destination) == manifest and Path(source).read_bytes() == b"new manifest":
                raise PermissionError("manifest locked")
            if Path(destination) == archive and Path(source).name.startswith("old-"):
                raise PermissionError("archive locked during rollback")
            return original(source, destination)

        with patch.object(prepare.os, "replace", side_effect=fail_publication_and_recovery):
            with self.assertRaisesRegex(RuntimeError, "recovery files retained") as caught:
                prepare.install_runtime(self.staged)
        self.assertIsInstance(caught.exception.__cause__, PermissionError)
        self.assertIn("manifest locked", str(caught.exception.__cause__))
        recovery = list((self.root / "build").glob("dsh-install-*"))
        self.assertEqual(1, len(recovery))
        self.assertIn(b"old archive", [p.read_bytes() for p in recovery[0].glob("old-*")])
        self.assertEqual(b"old manifest", manifest.read_bytes())

    def test_successful_install_publishes_manifest_last_and_preserves_other_files(self):
        extra = self.root / "dsh/src/main/jniLibs/arm64-v8a/libunrelated.so"
        extra.parent.mkdir(parents=True)
        extra.write_bytes(b"unrelated")
        with patch.object(prepare.os, "replace", wraps=os.replace) as replace:
            prepare.install_runtime(self.staged)
        self.assertEqual(self.assets / "manifest.json", replace.call_args_list[-1].args[1])
        self.assertTrue(all(call.args[0].parent.parent == self.root / "build"
                            for call in replace.call_args_list))
        for name, expected in self.entries.items():
            self.assertEqual(expected, (self.root / "dsh/src/main" / name).read_bytes())
        self.assertEqual(b"unrelated", extra.read_bytes())
        prepare.verify.assert_called_once_with(self.staged / "assets/runtime", self.staged / "jniLibs")


if __name__ == "__main__":
    unittest.main()
