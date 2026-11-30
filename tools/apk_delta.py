#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exact signed APK deltas. Copy raw ZIP member bytes without recompressing the APK."""
import argparse
import gzip
import hashlib
import json
import struct
import time
import zipfile
from pathlib import Path

MAGIC = b"GRCAPK1\n"
CHUNK = 256 * 1024
HEADER = struct.Struct(">8s32s32sQQ")
COPY, LITERAL, END = b"C", b"L", b"E"


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").digest()


def transfer(source, destination, size):
    while size:
        data = source.read(min(size, CHUNK))
        if not data:
            raise ValueError("truncated input")
        destination.write(data)
        size -= len(data)


def entries(path, stream):
    """Locate payloads through the central directory and each local header."""
    with zipfile.ZipFile(path) as archive:
        result = {}
        for info in archive.infolist():
            if not info.compress_size:
                continue
            stream.seek(info.header_offset)
            header = stream.read(30)
            if len(header) != 30 or header[:4] != b"PK\x03\x04":
                raise ValueError("invalid ZIP local header")
            name_size, extra_size = struct.unpack_from("<HH", header, 26)
            result[info.filename] = (info.header_offset + 30 + name_size + extra_size,
                                     info.compress_size)
        return result


def blocks(stream, offset, length):
    stream.seek(offset)
    while length:
        data = stream.read(min(CHUNK, length))
        if not data:
            raise ValueError("invalid ZIP payload range")
        yield offset, len(data), hashlib.sha256(data).digest()
        length -= len(data)
        offset += len(data)


def generate(old, new, delta):
    old_size, new_size = old.stat().st_size, new.stat().st_size
    base_hash, target_hash = digest(old), digest(new)
    with old.open("rb") as base, new.open("rb") as target:
        old_entries, new_entries = entries(old, base), entries(new, target)
        index = {}
        for offset, length in old_entries.values():
            for pos, count, hashed in blocks(base, offset, length):
                index.setdefault((count, hashed), pos)
        ranges = []
        for offset, length in sorted(new_entries.values()):
            for pos, count, hashed in blocks(target, offset, length):
                match = index.get((count, hashed))
                if match is None:
                    continue
                if ranges:
                    last, prior, size = ranges[-1]
                    if last + size == pos and prior + size == match:
                        ranges[-1] = last, prior, size + count
                        continue
                ranges.append((pos, match, count))
        with delta.open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as patch:
            patch.write(HEADER.pack(MAGIC, base_hash, target_hash, old_size, new_size))
            def literal(offset, length):
                if length:
                    patch.write(LITERAL + struct.pack(">Q", length))
                    target.seek(offset)
                    transfer(target, patch, length)
            cursor = 0
            for offset, prior, size in ranges:
                literal(cursor, offset - cursor)
                patch.write(COPY + struct.pack(">QQ", prior, size))
                cursor = offset + size
            literal(cursor, new_size - cursor)
            patch.write(END)
    return {"baseSha256": base_hash.hex(), "targetSha256": target_hash.hex(),
            "oldBytes": old_size, "newBytes": new_size, "patchBytes": delta.stat().st_size,
            "reusedBytes": sum(n for _, _, n in ranges),
            "largestEntries": [{"entry": name, "compressedBytes": length}
                               for name, (_, length) in sorted(new_entries.items(),
                                   key=lambda item: -item[1][1])[:8]]}


def apply(old, delta, output):
    if output.resolve() in (old.resolve(), delta.resolve()) or output.exists():
        raise ValueError("output must be a new path")
    with old.open("rb") as base, gzip.open(delta, "rb") as patch:
        magic, base_hash, target_hash, old_size, new_size = HEADER.unpack(patch.read(HEADER.size))
        if magic != MAGIC or old_size != old.stat().st_size or digest(old) != base_hash:
            raise ValueError("wrong base APK")
        position = 0
        try:
            with output.open("xb") as target:
                while position < new_size:
                    op = patch.read(1)
                    offset = struct.unpack(">Q", patch.read(8))[0] if op == COPY else 0
                    if op not in (COPY, LITERAL):
                        raise ValueError("invalid command")
                    size = struct.unpack(">Q", patch.read(8))[0]
                    if not 0 < size <= new_size - position or (op == COPY and size > old_size - offset):
                        raise ValueError("invalid command range")
                    if op == COPY:
                        base.seek(offset)
                    transfer(base if op == COPY else patch, target, size)
                    position += size
                if patch.read(2) != END:
                    raise ValueError("invalid patch end")
            if digest(output) != target_hash:
                raise ValueError("wrong target hash")
        except BaseException:
            output.unlink(missing_ok=True)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("generate", "apply", "benchmark"))
    parser.add_argument("old", type=Path)
    parser.add_argument("next", type=Path)
    parser.add_argument("out", type=Path)
    parser.add_argument("--keep-restored", action="store_true")
    args = parser.parse_args()
    if args.command == "apply":
        apply(args.old, args.next, args.out)
        return
    start = time.monotonic()
    report = generate(args.old, args.next, args.out)
    report["generationSeconds"] = round(time.monotonic() - start, 3)
    report["savedPercent"] = round(100 * (1 - report["patchBytes"] / report["newBytes"]), 3)
    if args.command == "benchmark":
        restored = args.out.with_suffix(".restored.apk")
        start = time.monotonic()
        apply(args.old, args.out, restored)
        report["restorationSeconds"] = round(time.monotonic() - start, 3)
        report["exactMatch"] = digest(restored).hex() == report["targetSha256"]
        if not args.keep_restored:
            restored.unlink()
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
