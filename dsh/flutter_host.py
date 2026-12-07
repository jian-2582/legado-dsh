"""Apply host integration to generated Flutter sources without editing the upstream tree."""
import re
from pathlib import Path


def replace_once(source, before, after):
    if source.count(before) != 1:
        raise ValueError("Pinned Flutter launcher state changed; review the host adaptation")
    return source.replace(before, after, 1)


def adapt_launcher_state(source):
    source = replace_once(source,
        "import 'package:flutter/services.dart';",
        "import 'package:flutter/services.dart';\nimport 'package:flutter/widgets.dart';")
    source = replace_once(source, "  final AppIcon current;", "  final AppIcon? current;")
    source = replace_once(source,
        """  Future<AppIconState> build() async =>
      await ref.read(launcherIconChannelProvider).state() ?? const AppIconState(current: AppIcon.mist);""",
        """  Future<AppIconState> build() async {
    final lifecycle = AppLifecycleListener(onResume: _refreshOnResume);
    ref.onDispose(lifecycle.dispose);
    return await ref.read(launcherIconChannelProvider).state() ?? const AppIconState(current: AppIcon.mist);
  }

  // Reading settings can change the shared icon while Flutter is in the background.
  void _refreshOnResume() {
    final channel = ref.read(launcherIconChannelProvider);
    late final Future<void> refresh;
    refresh = _queue.then((_) async {
      final actual = await channel.state();
      // A later choice owns the optimistic preview and will settle it itself.
      if (ref.mounted && identical(_queue, refresh) && actual != null) {
        state = AsyncData(actual);
      }
    });
    _queue = refresh;
  }""")
    source = replace_once(source,
        "      if (current == null) return null;",
        "      if (current == null && raw?['hostIcon'] != true) return null;")
    source = replace_once(source,
        """      var now = await channel.set(icon);
      // Didn't happen: show what the launcher really has.
      now ??= (await channel.state())?.current;""",
        """      final selected = await channel.set(icon);
      // A reading icon has no selection among DSH's four options.
      final actual = selected == null ? await channel.state() : null;
      final now = selected ?? actual?.current;""")
    source = replace_once(source,
        "      if (ref.mounted && now != null) {",
        "      if (ref.mounted && (now != null || actual != null)) {")
    source = replace_once(source,
        "          state = AsyncData(shown.copyWith(current: now));",
        "          state = AsyncData(AppIconState(current: now, mask: shown.mask));")
    return source


def apply(module: Path):
    path = module / "lib/state/app_icon_state.dart"
    path.write_text(adapt_launcher_state(path.read_text(encoding="utf-8")), encoding="utf-8")


def apply_test_support(module: Path):
    """Apply host-only fixes to generated upstream widget-test sources."""
    path = module / "test/support/bundle_widgets.dart"
    if not path.exists():
        return False
    source = path.read_text(encoding="utf-8")
    before = "void bundledWidgets(String path, void Function() body) => bundled(path, body, fresh: _freshBinding);"
    after = """void bundledWidgets(String path, void Function() body) {
  // A file's main() can clear HttpOverrides while registering its tests.
  // Capture the binding's override first, so each file can restore it later.
  TestWidgetsFlutterBinding.ensureInitialized();
  HttpOverrides.global = _http ??= _WidgetTestHttp(HttpOverrides.current!);
  bundled(path, body, fresh: _freshBinding);
}"""
    if source.count(before) != 1:
        raise ValueError("Pinned Flutter widget bundle support changed; review the host adaptation")
    path.write_text(source.replace(before, after, 1), encoding="utf-8")

    # These companion tests hold SQLite transactions while exercising recovery.
    # Linux permits unlinking an open database; Windows keeps the directory
    # locked until async owner disposal completes. Adapt only the generated copy.
    visit_test = module / "test/companion/companion_agent_visit_test.dart"
    if visit_test.exists():
        visit_source = visit_test.read_text(encoding="utf-8")
        cleanup = re.compile(
            r"(?m)^(?P<indent>[ \t]*)addTearDown\(\(\) => "
            r"(?P<folder>[A-Za-z_]\w*)\.delete(?:Sync)?\(recursive: true\)\);$")
        matches = list(cleanup.finditer(visit_source))
        if not matches:
            raise ValueError("Pinned companion visit cleanup changed; review the host adaptation")
        helper = """
Future<void> _deleteHostTestDirectory(Directory directory) async {
  final wait = Stopwatch()..start();
  while (directory.existsSync()) {
    try {
      await directory.delete(recursive: true);
    } on FileSystemException {
      if (wait.elapsed >= const Duration(seconds: 5)) rethrow;
      await Future<void>.delayed(const Duration(milliseconds: 25));
    }
  }
}

"""
        marker = "void main() {"
        if visit_source.count(marker) != 1:
            raise ValueError("Pinned companion visit entrypoint changed; review the host adaptation")
        visit_source = visit_source.replace(marker, helper + marker, 1)

        def retry_visit_cleanup(match):
            return (f"{match.group('indent')}addTearDown(() => "
                    f"_deleteHostTestDirectory({match.group('folder')}));")

        visit_test.write_text(cleanup.sub(retry_visit_cleanup, visit_source), encoding="utf-8")

    # sqlite3 keeps Windows file handles open until async owner disposal finishes.
    # Linux permits unlinking an open file, which made this upstream test's eager
    # synchronous cleanup appear to work while leaving a race on Windows.
    transport_test = module / "test/companion/companion_host_memory_transport_test.dart"
    if transport_test.exists():
        test_source = transport_test.read_text(encoding="utf-8")
        cleanup = re.compile(
            r"(?m)^(?P<indent>[ \t]*)addTearDown\(\(\) => "
            r"folder\.deleteSync\(recursive: true\)\);$")

        def retry_cleanup(match):
            indent = match.group("indent")
            return "\n".join((
                f"{indent}addTearDown(() async {{",
                f"{indent}  final wait = Stopwatch()..start();",
                f"{indent}  while (folder.existsSync()) {{",
                f"{indent}    try {{",
                f"{indent}      folder.deleteSync(recursive: true);",
                f"{indent}    }} on FileSystemException {{",
                f"{indent}      if (wait.elapsed >= const Duration(seconds: 5)) rethrow;",
                f"{indent}      await Future<void>.delayed(const Duration(milliseconds: 25));",
                f"{indent}    }}",
                f"{indent}  }}",
                f"{indent}}});",
            ))

        matches = list(cleanup.finditer(test_source))
        if not matches:
            raise ValueError("Pinned memory transport cleanup changed; review the host adaptation")
        transport_test.write_text(cleanup.sub(retry_cleanup, test_source), encoding="utf-8")
    return True
