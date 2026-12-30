"""Build the offline Java 8 updater from the published JARs and a checked-out build."""

import argparse
import hashlib
import io
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path

BASE = "quests1710-0.28.4-SNAPSHOT"
ORIGINALS = {
    "thin": (BASE + "-client.jar", "e4908f476a9c6a2c8f5b58166874ec77951363c728ba7d40bb5b94790af4d1c9"),
    "full": (BASE + ".jar", "bf8b6d5861e7e93b5cde41cc7003e681319dd7c268e2ed4c9f0a357d957172ce"),
}
HEADER = struct.Struct(">4sii32s32s")
INT = struct.Struct(">i")
LIMIT = 2 * 1024 * 1024


def payloads(raw):
    """Map each file to its exact compressed byte range, excluding ZIP metadata."""
    ranges = {}
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        if archive.testzip() is not None:
            raise ValueError("Invalid JAR checksum")
        for entry in sorted(archive.infolist(), key=lambda e: e.header_offset):
            if entry.is_dir():
                if entry.file_size:
                    raise ValueError("Unexpected data on directory entry")
                continue
            if entry.filename in ranges:
                raise ValueError("Duplicate JAR entry " + entry.filename)
            offset = entry.header_offset
            start = offset + 30 + sum(struct.unpack_from("<HH", raw, offset + 26))
            ranges[entry.filename] = (start, start + entry.compress_size)
    return ranges


def verify(delta, source, result):
    """Independently replay the stream before including it in the installer."""
    stream = io.BytesIO(delta)
    header = HEADER.unpack(stream.read(HEADER.size))
    expected = (b"SQ01", len(source), len(result), hashlib.sha256(source).digest(), hashlib.sha256(result).digest())
    if header != expected:
        raise ValueError("Wrong update header")
    output = bytearray()
    while True:
        count = INT.unpack(stream.read(4))[0]
        if not count:
            break
        if count > 0:
            output.extend(stream.read(count))
        else:
            start = INT.unpack(stream.read(4))[0]
            output.extend(source[start:start - count])
    if stream.read(1) or output != result:
        raise ValueError("Reconstructed JAR differs from the verified build")


def make_delta(variant, source, result):
    source_hash = hashlib.sha256(source)
    if source_hash.hexdigest() != ORIGINALS[variant][1]:
        raise ValueError("Expected the original " + ORIGINALS[variant][0])
    if not 0 < len(result) <= LIMIT:
        raise ValueError("Unexpected build size")
    original, built = payloads(source), payloads(result)
    if original.keys() - built.keys():
        raise ValueError("Build removed files")
    delta = bytearray(HEADER.pack(b"SQ01", len(source), len(result),
                                  source_hash.digest(), hashlib.sha256(result).digest()))
    cursor = 0

    def literal(chunk):
        if chunk:
            delta.extend(INT.pack(len(chunk)))
            delta.extend(chunk)

    for name, (start, end) in built.items():
        old_start, old_end = original.get(name, (0, 0))
        if name in original and source[old_start:old_end] == result[start:end]:
            if end > start:
                literal(result[cursor:start])
                delta.extend(struct.pack(">ii", start - end, old_start))
                cursor = end
        elif not (name.startswith("dev/sigmarix/quests/client/") and name.endswith(".class")
                  or variant == "thin" and name == "META-INF/sigmarix-client-only.json"):
            # Never include changed assets, common classes or server code as literals.
            raise ValueError("Unexpected change outside client code: " + name)
    literal(result[cursor:])
    delta.extend(INT.pack(0))
    verify(delta, source, result)
    return delta


def add(jar, name, data):
    info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
    info.create_system = 3
    info.external_attr = 0o100644 << 16
    jar.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--original-dir", type=Path, required=True)
    parser.add_argument("--build-dir", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--javac", default="javac", help="path to JDK 8 javac")
    args = parser.parse_args()
    output = io.BytesIO()
    with tempfile.TemporaryDirectory() as temp, zipfile.ZipFile(output, "w") as jar:
        add(jar, "META-INF/MANIFEST.MF",
            b"Manifest-Version: 1.0\r\nMain-Class: QuestClientUpdate\r\n\r\n")
        java = Path(__file__).with_name("QuestClientUpdate.java")
        subprocess.run([args.javac, "-encoding", "UTF-8", "-d", temp, str(java)], check=True)
        for file in sorted(Path(temp).glob("QuestClientUpdate*.class")):
            data = file.read_bytes()
            if int.from_bytes(data[6:8], "big") != 52:
                raise ValueError("Build with JDK 8")
            add(jar, file.name, data)
        for variant, (name, _) in ORIGINALS.items():
            source = (args.original_dir / name).read_bytes()
            result = (args.build_dir / name).read_bytes()
            patch = make_delta(variant, source, result)
            print(name, hashlib.sha256(result).hexdigest(), len(patch), "patch bytes")
            add(jar, variant + ".delta", patch)
    args.output.parent.mkdir(exist_ok=True, parents=True)
    with args.output.open("xb") as file:
        file.write(output.getvalue())


if __name__ == "__main__":
    main()
