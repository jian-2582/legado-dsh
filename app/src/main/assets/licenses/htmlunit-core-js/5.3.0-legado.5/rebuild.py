"""Rebuild legado.5 by compiling the checked-in scope patches against legado.4."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
BASE = HERE.parent / "5.3.0-legado.4/htmlunit-core-js-5.3.0-legado.4.jar"
OUTPUT = HERE / "htmlunit-core-js-5.3.0-legado.5.jar"
SOURCES = sorted((HERE / "src").rglob("*.java"))
BASE_SHA256 = "d720f34285515025e4ccc80a5b92aed42cb26c03a7715ca53583d2c74ae51df7"

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--javac", default=str(Path(os.environ.get("JAVA_HOME", "")) / "bin/javac.exe") if os.name == "nt" else "javac")
args = parser.parse_args()
if hashlib.sha256(BASE.read_bytes()).hexdigest() != BASE_SHA256:
    raise SystemExit("Unexpected legado.4 base JAR checksum")
with tempfile.TemporaryDirectory(prefix="legado-rhino-") as tmp:
    subprocess.run([args.javac, "--release", "17", "-g", "-encoding", "UTF-8", "-proc:none",
                    "-cp", str(BASE), "-d", tmp, *map(str, SOURCES)], check=True)
    compiled = {p.relative_to(tmp).as_posix(): p.read_bytes() for p in Path(tmp).rglob("*.class")}
    with zipfile.ZipFile(BASE) as original, zipfile.ZipFile(OUTPUT, "w") as patched:
        if not compiled.keys() <= set(original.namelist()):
            raise SystemExit("Unexpected generated class names")
        for entry in original.infolist():
            data = original.read(entry.filename)
            if entry.filename in compiled:
                data = compiled[entry.filename]
            elif entry.filename == "META-INF/MANIFEST.MF":
                data = data.replace(b"Implementation-Version: 5.3.0-legado.4", b"Implementation-Version: 5.3.0-legado.5")
            patched.writestr(entry, data)
print("SHA-256:", hashlib.sha256(OUTPUT.read_bytes()).hexdigest())
