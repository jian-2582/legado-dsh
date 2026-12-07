#!/usr/bin/env python3
"""Check reading/DSH Gson field names in the final APK, including minified builds.

R8 may omit unchanged fields from mapping.txt. Inspect actual standard DEX class
and instance-field tables instead. This is a wire-schema gate, not an APK loader.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import struct
import zipfile

EXPECTED = {
    "io.legado.app.web.dsh.DshWebReadingContext$Context": (
        "bookUrl", "name", "author", "chapterIndex", "chapterTitle", "position",
        "content", "origin", "catalogCount"),
    "io.legado.app.web.dsh.DshWebReadingContext$Command": (
        "id", "type", "action", "index", "position", "minute", "rate", "payload", "maxWidth"),
    "io.legado.app.web.dsh.DshWebReadingContext$CommandResult": ("id", "success", "message", "value"),
    "io.legado.app.web.dsh.DshWebReadingContext$Update": ("sessionId", "context", "results"),
    "io.legado.app.web.dsh.DshWebReadingContext$SyncResult": ("accepted", "commands", "needsContent"),
    "io.legado.app.web.mcp.McpExpandTools$TocBackup": (
        "time", "chapters", "totalChapterNum", "durChapterIndex", "durChapterPos", "firstChapterText"),
}
DEX_NAME = re.compile(r"classes(?:[1-9][0-9]*)?\.dex\Z")


class DexFields:
    def __init__(self, data):
        self.data = data
        self.strings = {}
        if len(data) < 112 or data[:8] not in (
                b"dex\n035\0", b"dex\n037\0", b"dex\n038\0", b"dex\n039\0", b"dex\n040\0"):
            raise ValueError("Expected standard DEX version 035 or 037-040")
        if self.uint(32) != len(data) or self.uint(36) != 112 or self.uint(40) != 0x12345678:
            raise ValueError("Invalid DEX size, header, or byte order")
        for size_at, offset_at, width in ((56, 60, 4), (64, 68, 4), (80, 84, 8), (96, 100, 32)):
            count, offset = self.uint(size_at), self.uint(offset_at)
            if count and offset < 112:
                raise ValueError("DEX table overlaps header")
            self.span(offset, count * width)

    def span(self, offset, size):
        if offset < 0 or size < 0 or offset > len(self.data) - size:
            raise ValueError("Truncated DEX data")

    def uint(self, offset):
        self.span(offset, 4)
        return struct.unpack_from("<I", self.data, offset)[0]

    def uleb(self, offset):
        value = 0
        for index in range(5):
            self.span(offset, 1)
            byte = self.data[offset]
            offset += 1
            if index == 4 and byte > 15:
                raise ValueError("Invalid DEX ULEB128")
            value |= (byte & 127) << (7 * index)
            if byte < 128:
                return value, offset
        raise ValueError("Invalid DEX ULEB128")

    def string(self, index):
        if index >= self.uint(56):
            raise ValueError("Invalid DEX string index")
        if index not in self.strings:
            offset = self.uint(self.uint(60) + 4 * index)
            _, offset = self.uleb(offset)
            end = self.data.find(b"\0", offset)
            if end < 0:
                raise ValueError("Unterminated DEX string")
            self.strings[index] = self.data[offset:end]
        return self.strings[index]

    def type_name(self, index):
        if index >= self.uint(64):
            raise ValueError("Invalid DEX type index")
        return self.string(self.uint(self.uint(68) + 4 * index))

    def wanted_fields(self, descriptors):
        for index in range(self.uint(96)):
            at = self.uint(100) + 32 * index
            owner = self.uint(at)
            descriptor = self.type_name(owner)
            if descriptor not in descriptors:
                continue
            offset = self.uint(at + 24)
            if not offset:
                yield descriptor, []
                continue
            counts = []
            for _ in range(4):
                count, offset = self.uleb(offset)
                counts.append(count)
            fields = []
            for kind, count in enumerate(counts[:2]):
                field_index = 0
                for _ in range(count):
                    diff, offset = self.uleb(offset)
                    field_index += diff
                    _, offset = self.uleb(offset)
                    if field_index >= self.uint(80):
                        raise ValueError("Invalid DEX field index")
                    at = self.uint(84) + 8 * field_index
                    if struct.unpack_from("<H", self.data, at)[0] != owner:
                        raise ValueError("DEX field belongs to another class")
                    if kind == 1:
                        fields.append(self.string(self.uint(at + 4)).decode("ascii", errors="backslashreplace"))
            yield descriptor, fields


def verify(apk):
    descriptors = {("L" + name.replace(".", "/") + ";").encode("ascii"): name for name in EXPECTED}
    found = {}
    with zipfile.ZipFile(apk) as archive:
        duplicates = sorted(name for name, count in Counter(archive.namelist()).items() if count > 1)
        if duplicates:
            raise ValueError("APK contains duplicate ZIP entries: " + ", ".join(duplicates))
        for entry in archive.namelist():
            if not DEX_NAME.fullmatch(entry):
                continue
            dex = DexFields(archive.read(entry))
            for descriptor, fields in dex.wanted_fields(descriptors):
                name = descriptors[descriptor]
                if name in found:
                    raise ValueError("Duplicate wire class: " + name)
                found[name] = {"dex": entry, "fields": sorted(fields)}
    for name, fields in EXPECTED.items():
        if name not in found:
            raise ValueError("Missing or renamed wire class: " + name)
        actual = found[name]["fields"]
        if actual != sorted(fields):
            raise ValueError(f"Wire fields differ for {name}: expected={sorted(fields)}, actual={actual}")
    return {"apk": str(apk), "classes": len(found), "fields": sum(len(fields) for fields in EXPECTED.values()),
            "schemas": found}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path)
    print(json.dumps(verify(parser.parse_args().apk), indent=2))


if __name__ == "__main__":
    main()
