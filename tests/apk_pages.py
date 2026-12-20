"""Validate 16 KiB alignment in a built Android APK without extracting native code."""
import argparse
import struct
import zipfile
from pathlib import Path

PAGE = 16384


def check_elf(blob):
    if blob[:6] != b"\x7fELF\x02\x01":
        raise ValueError("expected little-endian ELF64")
    offset, = struct.unpack_from("<Q", blob, 32)
    stride, count = struct.unpack_from("<HH", blob, 54)
    loads = 0
    for i in range(count):
        kind, _, file_pos, addr, _, _, _, align = struct.unpack_from("<IIQQQQQQ", blob, offset + i * stride)
        if kind == 1:
            loads += 1
            if align < PAGE or (addr - file_pos) % PAGE:
                raise ValueError(f"PT_LOAD {i} has alignment {align} or an incompatible offset")
    if not loads:
        raise ValueError("no loadable segments")


def check_apk(path):
    checked = 0
    with path.open("rb") as stream, zipfile.ZipFile(path) as apk:
        for lib in apk.infolist():
            if not lib.filename.startswith(("lib/arm64-v8a/", "lib/x86_64/")) or not lib.filename.endswith(".so"):
                continue
            try:
                check_elf(apk.read(lib))
                if lib.compress_type == zipfile.ZIP_STORED:
                    stream.seek(lib.header_offset + 26)
                    name, extra = struct.unpack("<HH", stream.read(4))
                    if (stream.tell() + name + extra) % PAGE:
                        raise ValueError("uncompressed ZIP entry is misaligned")
            except ValueError as exc:
                raise SystemExit(f"{lib.filename} — {exc}") from exc
            checked += 1
    if not checked:
        raise SystemExit("No 64-bit libraries found")
    print(f"PASS — {checked} native 64-bit libraries checked for 16 KiB pages")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    check_apk(parser.parse_args().apk)
