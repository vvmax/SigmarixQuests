"""Exercise the Java 8 updater against both input variants without starting Minecraft."""

import argparse
import subprocess
import tempfile
import zipfile
from pathlib import Path

from build import ORIGINALS


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--original-dir", type=Path, required=True)
    parser.add_argument("--build-dir", type=Path, required=True)
    parser.add_argument("--installer", type=Path, required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()

    def run(jar, paths, expected):
        result = subprocess.run([args.java, "-Djava.awt.headless=true", "-jar", str(jar), *paths],
                                capture_output=True, timeout=30)
        require(result.returncode == expected, (result.args, result.returncode, result.stderr))

    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        with zipfile.ZipFile(args.installer) as jar, zipfile.ZipFile(root / "bad.jar", "w") as bad:
            for name in jar.namelist():
                data = bytearray(jar.read(name))
                if name.endswith(".delta"):
                    data[44] ^= 1  # valid stream but wrong output digest
                bad.writestr(name, data)
        run(args.installer, [], 2)
        for variant, (name, _) in ORIGINALS.items():
            copy = root / (variant + "-переименован.jar")
            old = (args.original_dir / name).read_bytes()
            copy.write_bytes(old)
            folder = root / ("готовая сборка " + variant)
            target = folder / name
            run(args.installer, [copy, root], 1)
            require(not (root / name).exists(), "Destination must be separate")
            run(root / "bad.jar", [copy, folder], 1)
            require(not folder.exists(), "Created output after digest mismatch")
            run(args.installer, [copy, folder], 0)
            require(target.read_bytes() == (args.build_dir / name).read_bytes(), "Wrong output")
            require(copy.read_bytes() == old, "Source overwritten")
            run(args.installer, [target, root / "second"], 1)
            target.write_bytes(b"keep")
            run(args.installer, [copy, folder], 1)
            require(target.read_bytes() == b"keep", "Existing output overwritten")
            copy.write_bytes(old[:-1] + bytes([old[-1] ^ 1]))
            run(args.installer, [copy, root / "second"], 1)
            require(not (root / "second").exists(), "Output for an unsupported JAR")
            require(list(folder.iterdir()) == [target], "Temporary files left behind")
            print("PASS", variant, "output, source, paths, repeat, existing file and bad digests")


if __name__ == "__main__":
    main()
