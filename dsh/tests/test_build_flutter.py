"""Test preparation must never silently reuse a prior upstream revision's sources."""
import importlib.util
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


with patch.dict(sys.modules, {name: load(name) for name in ("flutter_host", "flutter_test_paths")}):
    build = load("build_flutter")


class FlutterTestPreparationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.source = self.root / "third_party/dsh-go/app"
        self.module = self.root / "build/dsh-flutter-module"
        self.host = self.root / "dsh/flutter_tests"
        for folder in (self.source / "test", self.module / "test/host", self.host,
                       self.source.parent / "packages"):
            folder.mkdir(parents=True, exist_ok=True)
        (self.host / "current_test.dart").write_text("// host regression", encoding="utf-8")
        (self.module / "test/obsolete_test.dart").write_text("// old revision", encoding="utf-8")
        (self.module / "test/host/retired_test.dart").write_text("// retired host", encoding="utf-8")
        for name, value in (("ROOT", self.root), ("SOURCE", self.source), ("MODULE", self.module)):
            applied = patch.object(build, name, value)
            applied.start()
            self.addCleanup(applied.stop)

    def generated_files(self):
        return sorted(p.relative_to(self.module / "test").as_posix()
                      for p in (self.module / "test").rglob("*") if p.is_file())

    def test_default_preparation_removes_stale_upstream_and_host_tests(self):
        original = self.source / "test/current_test.dart"
        original.write_text("// upstream regression", encoding="utf-8")
        build.prepare_test_sources(False)
        self.assertEqual(["host/current_test.dart"], self.generated_files())
        self.assertEqual("// upstream regression", original.read_text(encoding="utf-8"))

    def test_including_tests_copies_current_sources_and_rebases_fixtures(self):
        original = self.source / "test/current_test.dart"
        text = "final fixture = File('../packages/client/test/fixture.json');"
        original.write_text(text, encoding="utf-8")
        build.prepare_test_sources(True)
        self.assertEqual(["current_test.dart", "host/current_test.dart"], self.generated_files())
        self.assertEqual(text, original.read_text(encoding="utf-8"))
        self.assertIn("../../third_party/dsh-go/packages/client/test/fixture.json",
                      (self.module / "test/current_test.dart").read_text(encoding="utf-8"))

    def test_default_preparation_after_full_tests_cannot_keep_the_old_pin(self):
        (self.source / "test/previous_pin_test.dart").write_text("// previous pin", encoding="utf-8")
        build.prepare_test_sources(True)
        self.assertTrue((self.module / "test/previous_pin_test.dart").exists())
        build.prepare_test_sources(False)
        self.assertEqual(["host/current_test.dart"], self.generated_files())

    def test_removed_upstream_test_disappears_on_next_preparation(self):
        old = self.source / "test/removed_test.dart"
        old.write_text("// old", encoding="utf-8")
        build.prepare_test_sources(True)
        old.unlink()
        (self.source / "test/replacement_test.dart").write_text("// new", encoding="utf-8")
        build.prepare_test_sources(True)
        self.assertEqual(["host/current_test.dart", "replacement_test.dart"], self.generated_files())

    def test_generated_cleanup_cannot_delete_outside_the_module(self):
        keep = self.root / "user-data"
        keep.mkdir()
        marker = keep / "keep.txt"
        marker.write_text("unchanged", encoding="utf-8")
        with self.assertRaises(ValueError):
            build.clear_generated_directory(keep)
        self.assertEqual("unchanged", marker.read_text(encoding="utf-8"))


    def test_native_resource_checks_do_not_create_an_editable_flutter_host(self):
        resources = self.source / "android/app/src/main/res"
        resources.mkdir(parents=True)
        original = self.source / "test/launcher_test.dart"
        text = "const resDir = 'android/app/src/main/res';"
        original.write_text(text, encoding="utf-8")
        build.prepare_test_sources(True)
        generated = (self.module / "test/launcher_test.dart").read_text(encoding="utf-8")
        self.assertIn("../../third_party/dsh-go/app/android/app/src/main/res", generated)
        self.assertFalse((self.module / "android").exists())
        self.assertEqual(text, original.read_text(encoding="utf-8"))


class FlutterBundleHttpPreparationTest(unittest.TestCase):
    setUp = FlutterTestPreparationTest.setUp
    generated_files = FlutterTestPreparationTest.generated_files

    def install_bundle_support(self):
        support = self.source / "test/support/bundle_widgets.dart"
        support.parent.mkdir(parents=True)
        original = (DSH.parent / "third_party/dsh-go/app/test/support/bundle_widgets.dart").read_text(encoding="utf-8")
        support.write_text(original, encoding="utf-8")
        regressions = self.root / "dsh/flutter_upstream_tests"
        regressions.mkdir(parents=True)
        (regressions / "bundle_http_override_test.dart").write_text("// HTTP isolation regression", encoding="utf-8")
        return support, original

    def test_bundle_support_is_adapted_only_in_the_generated_copy(self):
        support, original = self.install_bundle_support()
        build.prepare_test_sources(True)
        generated = (self.module / "test/support/bundle_widgets.dart").read_text(encoding="utf-8")
        wrapper = generated[generated.index("void bundledWidgets"):generated.index("HttpOverrides? _http;")]
        self.assertLess(wrapper.index("HttpOverrides.global ="), wrapper.index("bundled(path, body"))
        self.assertEqual(original, support.read_text(encoding="utf-8"))
        self.assertTrue((self.module / "test/host_upstream/bundle_http_override_test.dart").is_file())
        build.prepare_test_sources(True)
        self.assertEqual(generated, (self.module / "test/support/bundle_widgets.dart").read_text(encoding="utf-8"))

    def test_windows_sqlite_cleanup_waits_only_in_the_generated_test_copy(self):
        self.install_bundle_support()
        test_source = self.source / "test/companion/companion_host_memory_transport_test.dart"
        test_source.parent.mkdir(parents=True)
        original = "      addTearDown(() => folder.deleteSync(recursive: true));\n"
        test_source.write_text(original, encoding="utf-8")

        build.prepare_test_sources(True)

        generated = (self.module / "test/companion/companion_host_memory_transport_test.dart").read_text(encoding="utf-8")
        self.assertIn("wait.elapsed >= const Duration(seconds: 5)", generated)
        self.assertIn("Future<void>.delayed(const Duration(milliseconds: 25))", generated)
        self.assertEqual(original, test_source.read_text(encoding="utf-8"))

    def test_windows_companion_visit_cleanup_waits_only_in_generated_copy(self):
        self.install_bundle_support()
        visit = self.source / "test/companion/companion_agent_visit_test.dart"
        visit.parent.mkdir(parents=True, exist_ok=True)
        original = """import 'dart:io';
void main() {
  addTearDown(() => dir.deleteSync(recursive: true));
  addTearDown(() => directory.delete(recursive: true));
}
"""
        visit.write_text(original, encoding="utf-8")

        build.prepare_test_sources(True)

        generated = (self.module / "test/companion/companion_agent_visit_test.dart").read_text(encoding="utf-8")
        self.assertIn("Future<void> _deleteHostTestDirectory(Directory directory) async", generated)
        self.assertIn("_deleteHostTestDirectory(dir)", generated)
        self.assertIn("_deleteHostTestDirectory(directory)", generated)
        self.assertIn("await directory.delete(recursive: true);", generated)
        self.assertNotIn("addTearDown(() => dir.deleteSync", generated)
        self.assertNotIn("addTearDown(() => directory.delete(recursive: true)", generated)
        self.assertEqual(original, visit.read_text(encoding="utf-8"))
        build.prepare_test_sources(True)
        self.assertEqual(generated, (self.module / "test/companion/companion_agent_visit_test.dart").read_text(encoding="utf-8"))

    def test_drifted_upstream_bundle_support_requires_review(self):
        support, _ = self.install_bundle_support()
        support.write_text("void bundledWidgets() {}", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "widget bundle support changed"):
            build.prepare_test_sources(True)

    def test_default_preparation_clears_optional_upstream_host_regressions(self):
        self.install_bundle_support()
        build.prepare_test_sources(True)
        build.prepare_test_sources(False)
        self.assertEqual(["host/current_test.dart"], self.generated_files())
