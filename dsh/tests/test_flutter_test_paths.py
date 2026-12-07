"""Generated module tests must retain their original helpers and data dependencies."""
import importlib.util
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location(
    "flutter_test_paths", Path(__file__).resolve().parents[1] / "flutter_test_paths.py")
paths = importlib.util.module_from_spec(spec)
spec.loader.exec_module(paths)


class FlutterTestPathsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.source = self.root / "third_party/dsh-go/app"
        self.module = self.root / "build/dsh-flutter-module"
        self.original = self.source / "test/bots/sample_test.dart"
        self.generated = self.module / "test/bots/sample_test.dart"
        for folder in (self.original.parent, self.generated.parent,
                       self.source.parent / "packages", self.source.parent / "tooling"):
            folder.mkdir(parents=True, exist_ok=True)

    def adapt(self, text):
        return paths.rebase_test_paths(text, self.original, self.generated,
                                       self.source, self.module)

    def test_sibling_package_fixture_keeps_interpolated_filename(self):
        text = "final wire = File('../packages/dsh_client/test/fixtures/$filename');"
        self.assertEqual(
            "final wire = File('../../third_party/dsh-go/packages/dsh_client/test/fixtures/$filename');",
            self.adapt(text))

    def test_repository_directory_and_file_reads_are_rebased(self):
        (self.source.parent / "THIRD_PARTY_NOTICES.md").write_text("notice")
        self.assertEqual(
            "Directory(r'../../third_party/dsh-go/tooling/fixtures'); File(\"../../third_party/dsh-go/THIRD_PARTY_NOTICES.md\");",
            self.adapt("Directory(r'../tooling/fixtures'); File(\"../THIRD_PARTY_NOTICES.md\");"))

    def test_real_fixtures_are_rebased_through_helpers_and_path_constants(self):
        fixture = self.source.parent / "packages/client/test/fixtures/event.jsonl"
        fixture.parent.mkdir(parents=True)
        fixture.write_text("{}", encoding="utf-8")
        for original, expected in (
            ("_load('../packages/client/test/fixtures/event.jsonl')",
             "_load('../../third_party/dsh-go/packages/client/test/fixtures/event.jsonl')"),
            ("const root = '../packages/client/test/fixtures';",
             "const root = '../../third_party/dsh-go/packages/client/test/fixtures';"),
        ):
            with self.subTest(original=original):
                self.assertEqual(expected, self.adapt(original))

    def test_missing_and_outside_repository_fixture_samples_stay_intact(self):
        outside = self.source.parent.parent / "outside/fixtures/file.json"
        outside.parent.mkdir(parents=True)
        outside.write_text("{}", encoding="utf-8")
        for text in ("_load('../packages/client/test/fixtures/missing.json')",
                     "const path = '../../outside/fixtures/file.json';"):
            self.assertEqual(text, self.adapt(text))

    def test_external_import_export_and_part_resolve_to_original_dependencies(self):
        for keyword in ("import", "export", "part"):
            text = f"{keyword} '../../../packages/dsh_client/test/support/fake_dsh.dart';"
            adapted = self.adapt(text)
            path = adapted.split("'")[1]
            self.assertEqual((self.original.parent / text.split("'")[1]).resolve(),
                             (self.generated.parent / path).resolve())

    def test_copied_test_and_lib_imports_are_preserved(self):
        for text in ("import '../shell/support.dart';", "import '../../lib/state.dart';",
                     "import 'package:dsh_client/dsh_client.dart';"):
            self.assertEqual(text, self.adapt(text))

    def test_app_tool_import_uses_the_fixed_upstream_source(self):
        text = "import '../../tool/import_graph.dart';"
        path = self.adapt(text).split("'")[1]
        self.assertEqual((self.source / "tool/import_graph.dart").resolve(),
                         (self.generated.parent / path).resolve())

    def test_security_paths_and_non_io_strings_are_unchanged(self):
        for text in ("File('../evil.png');", "Directory('../../outside');",
                     "expect('../packages/secret', isNotEmpty);",
                     "final examples = ['../evil.png', 'character/../../evil.png'];"):
            self.assertEqual(text, self.adapt(text))

    def test_relocation_changes_only_generated_copies(self):
        original = "final wire = File('../packages/dsh_client/test/fixtures/$name');"
        self.original.write_text(original, encoding="utf-8")
        self.generated.write_text(original, encoding="utf-8")
        paths.relocate_tests(self.source, self.module)
        self.assertEqual(original, self.original.read_text(encoding="utf-8"))
        self.assertEqual(self.adapt(original), self.generated.read_text(encoding="utf-8"))

    def test_embedded_programs_and_comments_are_not_rewritten(self):
        specimen = "import '../../../packages/fake.dart';\nFile('../packages/secret');"
        for quote in ("'" * 3, '\"' * 3):
            text = "final specimen = " + quote + specimen + quote + ";"
            self.assertEqual(text, self.adapt(text))
        for text in ("// File('../packages/secret');\n", "/* File('../packages/secret'); */",
                     "/* outer /* nested */ File('../packages/secret'); */",
                     '\"File(\'../packages/secret\');\"'):
            self.assertEqual(text, self.adapt(text))

    def test_interpolation_with_nested_literals_does_not_expose_embedded_code(self):
        text = "final example = \"${items.map((x) => 'File(\\\"../packages/secret\\\")')}\";"
        self.assertEqual(text, self.adapt(text))

    def test_fixture_path_with_interpolated_operation_is_preserved(self):
        text = "File('../packages/test/late_${operation}_wire.json');"
        self.assertEqual("File('../../third_party/dsh-go/packages/test/late_${operation}_wire.json');",
                         self.adapt(text))


    def test_native_resource_constants_and_reads_use_pinned_upstream(self):
        resource = self.source / "android/app/src/main/res"
        resource.mkdir(parents=True)
        (resource / "colors.xml").write_text("<resources/>", encoding="utf-8")
        (self.source / "ohos").mkdir()
        for original, expected in (
            ("const resDir = 'android/app/src/main/res';",
             "const resDir = '../../third_party/dsh-go/app/android/app/src/main/res';"),
            ("File('android/app/src/main/res/colors.xml');",
             "File('../../third_party/dsh-go/app/android/app/src/main/res/colors.xml');"),
            ("const _project = 'ohos';",
             "const _project = '../../third_party/dsh-go/app/ohos';"),
        ):
            with self.subTest(original=original):
                self.assertEqual(expected, self.adapt(original))

    def test_platform_identifiers_missing_paths_and_traversal_samples_stay_intact(self):
        (self.source / "ohos").mkdir()
        (self.source / "android").mkdir()
        for text in ("expect(platform, 'ohos');", "const platform = 'android';",
                     "File('android/missing.xml');", "File('android/../../../outside');",
                     "// const _project = 'ohos';"):
            self.assertEqual(text, self.adapt(text))
