"""Exercise the final APK wire gate with lost, renamed, and ambiguous schemas."""
import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
import warnings
import zipfile

SPEC = importlib.util.spec_from_file_location("verify_reading_wire", Path(__file__).resolve().parents[1] / "verify_reading_wire.py")
wire = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(wire)


def uleb(value):
    output = bytearray()
    while value > 127:
        output.append((value & 127) | 128)
        value >>= 7
    output.append(value)
    return output


def dex(schemas):
    """Build the string, type, field, and class-data tables consumed by the gate."""
    classes = sorted(schemas)
    strings = sorted({"L" + name.replace(".", "/") + ";" for name in classes} |
                     {field for fields in schemas.values() for field in fields})
    string_ids = {name: index for index, name in enumerate(strings)}
    descriptors = ["L" + name.replace(".", "/") + ";" for name in classes]
    fields = [(owner, field) for owner, name in enumerate(classes) for field in sorted(schemas[name])]
    so = 112
    to = so + 4 * len(strings)
    fo = to + 4 * len(classes)
    co = fo + 8 * len(fields)
    output = bytearray(co + 32 * len(classes))
    for index, value in enumerate(strings):
        struct.pack_into("<I", output, so + 4 * index, len(output))
        output.extend(uleb(len(value)) + value.encode("ascii") + b"\0")
    for owner, descriptor in enumerate(descriptors):
        struct.pack_into("<I", output, to + 4 * owner, string_ids[descriptor])
    for index, (owner, name) in enumerate(fields):
        struct.pack_into("<HHI", output, fo + 8 * index, owner, owner, string_ids[name])
    first = 0
    for owner, name in enumerate(classes):
        struct.pack_into("<8I", output, co + 32 * owner, owner, 0, 0, 0, 0, 0, len(output), 0)
        count = len(schemas[name])
        output.extend(uleb(0) + uleb(count) + uleb(0) + uleb(0))
        for index in range(count):
            output.extend(uleb(first if index == 0 else 1) + uleb(0))
        first += count
    output[:8] = b"dex\n039\0"
    struct.pack_into("<3I", output, 32, len(output), 112, 0x12345678)
    for at, count, offset in ((56, len(strings), so), (64, len(classes), to),
                              (80, len(fields), fo), (96, len(classes), co)):
        struct.pack_into("<2I", output, at, count, offset)
    return bytes(output)


class VerifyReadingWireTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.apk = Path(temporary.name) / "host.apk"
        self.schemas = {name: list(fields) for name, fields in wire.EXPECTED.items()}

    def verify(self, entries=None):
        entries = entries if entries is not None else {"classes.dex": dex(self.schemas)}
        with zipfile.ZipFile(self.apk, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
        return wire.verify(self.apk)

    def test_all_six_schemas_and_34_fields_are_checked(self):
        result = self.verify()
        self.assertEqual(6, result["classes"])
        self.assertEqual(34, result["fields"])

    def test_classes_are_found_across_multidex_files(self):
        names = list(self.schemas)
        result = self.verify({"classes.dex": dex({n: self.schemas[n] for n in names[:3]}),
                              "classes10.dex": dex({n: self.schemas[n] for n in names[3:]})})
        self.assertEqual("classes10.dex", result["schemas"][names[-1]]["dex"])

    def test_each_missing_schema_is_rejected(self):
        for name in self.schemas:
            with self.subTest(name=name):
                remaining = {n: f for n, f in self.schemas.items() if n != name}
                with self.assertRaisesRegex(ValueError, "Missing or renamed wire class"):
                    self.verify({"classes.dex": dex(remaining)})

    def test_renamed_class_is_rejected(self):
        name = next(iter(self.schemas))
        self.schemas["a.b"] = self.schemas.pop(name)
        with self.assertRaisesRegex(ValueError, "Missing or renamed wire class"):
            self.verify()

    def test_each_renamed_wire_field_is_rejected(self):
        for name, fields in self.schemas.items():
            for index, field in enumerate(fields):
                with self.subTest(name=name, field=field):
                    changed = {n: list(f) for n, f in self.schemas.items()}
                    changed[name][index] = "obfuscated"
                    with self.assertRaisesRegex(ValueError, "Wire fields differ"):
                        self.verify({"classes.dex": dex(changed)})

    def test_extra_serialized_field_requires_a_schema_update(self):
        self.schemas[next(iter(self.schemas))].append("unexpected")
        with self.assertRaisesRegex(ValueError, "Wire fields differ"):
            self.verify()

    def test_static_fields_cannot_substitute_for_serialized_instance_fields(self):
        data = bytearray(dex(self.schemas))
        class_at = struct.unpack_from("<I", data, 100)[0]
        offset = struct.unpack_from("<I", data, class_at + 24)[0]
        # Reclassify this class's fields as static without changing their names.
        self.assertEqual(0, data[offset])
        data[offset], data[offset + 1] = data[offset + 1], 0
        with self.assertRaisesRegex(ValueError, "Wire fields differ"):
            self.verify({"classes.dex": data})

    def test_duplicate_wire_class_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "Duplicate wire class"):
            self.verify({"classes.dex": dex(self.schemas), "classes2.dex": dex(self.schemas)})

    def test_duplicate_zip_entries_are_rejected(self):
        self.verify()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.apk, "a") as archive:
                archive.writestr("classes.dex", dex(self.schemas))
        with self.assertRaisesRegex(ValueError, "duplicate ZIP entries"):
            wire.verify(self.apk)

    def test_non_dex_entries_do_not_supply_wire_classes(self):
        with self.assertRaisesRegex(ValueError, "Missing or renamed wire class"):
            self.verify({"assets/classes.dex": dex(self.schemas)})

    def test_truncated_or_wrong_format_dex_is_rejected(self):
        for data in [b"dex", dex(self.schemas)[:-1], b"x" * 112]:
            with self.subTest(length=len(data)):
                with self.assertRaises(ValueError):
                    self.verify({"classes.dex": data})

    def test_out_of_bounds_class_table_is_rejected(self):
        data = bytearray(dex(self.schemas))
        struct.pack_into("<I", data, 100, len(data) - 1)
        with self.assertRaisesRegex(ValueError, "Truncated DEX"):
            self.verify({"classes.dex": data})

    def test_class_data_uleb_overflow_is_rejected(self):
        data = bytearray(dex(self.schemas))
        class_at = struct.unpack_from("<I", data, 100)[0]
        offset = struct.unpack_from("<I", data, class_at + 24)[0]
        data[offset:offset + 5] = b"\xff" * 5
        with self.assertRaisesRegex(ValueError, "ULEB128"):
            self.verify({"classes.dex": data})

    def test_table_overlapping_header_is_rejected(self):
        data = bytearray(dex(self.schemas))
        struct.pack_into("<I", data, 60, 1)
        with self.assertRaisesRegex(ValueError, "overlaps header"):
            self.verify({"classes.dex": data})


if __name__ == "__main__":
    unittest.main()
