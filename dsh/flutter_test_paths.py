"""Keep vendored Flutter test dependencies valid in the generated add-to-app module."""
import os
from pathlib import Path
import re


def relative_path(target, directory):
    return Path(os.path.relpath(target, directory)).as_posix()


def dart_literals(text):
    """Yield outer string literals while ignoring comments and interpolation bodies."""
    def comment_end(index):
        if text.startswith("//", index):
            end = text.find("\n", index + 2)
            return len(text) if end < 0 else end
        if text.startswith("/*", index):
            depth, index = 1, index + 2
            while index < len(text) and depth:
                if text.startswith("/*", index):
                    depth += 1
                    index += 2
                elif text.startswith("*/", index):
                    depth -= 1
                    index += 2
                else:
                    index += 1
            return index
        return None

    def literal_at(index):
        raw = text[index] == "r" and index + 1 < len(text) and text[index + 1] in "'\""
        quote_at = index + int(raw)
        if text[quote_at] not in "'\"":
            return None
        quote = text[quote_at] * (3 if text.startswith(text[quote_at] * 3, quote_at) else 1)
        body = quote_at + len(quote)
        cursor = body
        while cursor < len(text):
            if text.startswith(quote, cursor):
                return cursor + len(quote), body, cursor
            if not raw and text[cursor] == "\\":
                cursor += 2
            elif not raw and text.startswith("${", cursor):
                cursor = interpolation_end(cursor + 2)
            else:
                cursor += 1
        raise ValueError("Unterminated Dart string in generated test source")

    def interpolation_end(index):
        depth = 1
        while index < len(text):
            comment = comment_end(index)
            literal = None if comment is not None else literal_at(index)
            if comment is not None:
                index = comment
            elif literal is not None:
                index = literal[0]
            else:
                if text[index] == "{":
                    depth += 1
                elif text[index] == "}":
                    depth -= 1
                    if not depth:
                        return index + 1
                index += 1
        raise ValueError("Unterminated Dart interpolation in generated test source")

    index = 0
    while index < len(text):
        comment = comment_end(index)
        literal = None if comment is not None else literal_at(index)
        if comment is not None:
            index = comment
        elif literal is not None:
            end, body, close = literal
            yield index, end, body, close
            index = end
        else:
            index += 1


def rebase_test_paths(text, source_file, destination_file, source_app, module):
    """Rebase external imports and real repository fixture paths in generated tests."""
    source_app = source_app.resolve()
    module = module.resolve()
    edits = []
    for start, end, body, close in dart_literals(text):
        path = text[body:close]
        prefix = text[:start]
        native_path = path.startswith(("android/", "ohos/"))
        # The Harmony launcher fixture stores its native root in this constant.
        native_root = path == "ohos" and re.search(r"\bconst\s+_project\s*=\s*$", prefix)
        if native_path or native_root:
            target = (source_app / path).resolve()
            if target.is_relative_to(source_app) and target.exists():
                edits.append((body, close, relative_path(target, module)))
            continue
        if not path.startswith("../"):
            continue
        if re.search(r"(?m)^\s*(?:import|export|part)\s+$", prefix):
            target = (source_file.parent / path).resolve()
            if any(target.is_relative_to(source_app / name) for name in ("test", "lib")):
                continue
            updated = relative_path(target, destination_file.parent)
        elif re.search(r"\b(?:File|Directory)\s*\(\s*$", prefix):
            top = path[3:].split("/", 1)[0]
            if top in (".", "..") or not (source_app.parent / top).exists():
                continue
            updated = relative_path(source_app.parent, module) + "/" + path[3:]
        elif "fixtures" in Path(path).parts:
            # Fixtures also reach File through helpers or shared path constants.
            # Require an existing repository fixture so traversal/error samples stay intact.
            target = (source_app / path).resolve()
            if not target.is_relative_to(source_app.parent) or not target.exists():
                continue
            updated = relative_path(target, module)
        else:
            continue
        edits.append((body, close, updated))
    for start, end, updated in reversed(edits):
        text = text[:start] + updated + text[end:]
    return text


def relocate_tests(source_app, module):
    """Adapt generated copies only; the fixed upstream checkout stays byte-for-byte intact."""
    for source_file in (source_app / "test").rglob("*.dart"):
        destination = module / "test" / source_file.relative_to(source_app / "test")
        original = source_file.read_text(encoding="utf-8")
        updated = rebase_test_paths(original, source_file, destination, source_app, module)
        if updated != original:
            destination.write_text(updated, encoding="utf-8")
