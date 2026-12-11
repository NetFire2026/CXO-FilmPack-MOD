#!/usr/bin/env python3
"""Read and write the CXORNP01 RAW film provider catalogs.

`local-data/raw-negative-providers`, `raw-static-providers` and `raw-special-providers`
each ship one binary catalog. Adding or retuning a film used to mean patching bytes by
hand, so every film change also dragged a hand-tuned tone lift behind it. This tool makes
the layer data driven: dump a catalog to JSON, edit or add one entry, write it back.

The byte layout follows the product reader in
`core/src/main/kotlin/dev/cxo/filmpack/core/RawNegativeProviderCatalog.kt`:

  "CXORNP01" | int32 version(3)
  int32 profileCount
    per profile: int32 id, float32 low, float32 high, float32 m1[9], float32 m2[9]
  int32 filmCount
    per film: string id, int32 profileId, float32 offset, flag typeBw, flag runtimeBw,
              flag requiresColorStage, float32 scales[3], int32 curveCount(1|3),
              string curve[count], float32 m1[9], float32 m2[9]

  string  = int32 byteLength + UTF-8 bytes
  flag    = int32 0 or 1
  floats  = little endian

Usage:
  python tools/raw-provider-catalog.py dump   local-data/raw-static-providers/catalog.cxornp -o films.json
  python tools/raw-provider-catalog.py build  films.json -o catalog.cxornp
  python tools/raw-provider-catalog.py verify local-data/raw-*-providers/catalog.cxornp
"""

from __future__ import annotations

import argparse
import json
import struct
import sys
from pathlib import Path

MAGIC = b"CXORNP01"
MAX_PROFILES = 32
MAX_FILMS = 512


class Reader:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.at = 0

    def raw(self, count: int) -> bytes:
        end = self.at + count
        if end > len(self.data):
            raise ValueError(f"truncated catalog at {self.at}")
        chunk = self.data[self.at:end]
        self.at = end
        return chunk

    def i32(self) -> int:
        return struct.unpack("<i", self.raw(4))[0]

    def f32(self) -> float:
        value = struct.unpack("<f", self.raw(4))[0]
        if value != value or value in (float("inf"), float("-inf")):
            raise ValueError(f"non-finite float at {self.at - 4}")
        return value

    def string(self) -> str:
        length = self.i32()
        if not 1 <= length <= 256:
            raise ValueError(f"bad string length {length}")
        return self.raw(length).decode("utf-8")

    def flag(self) -> bool:
        value = self.i32()
        if value not in (0, 1):
            raise ValueError(f"bad flag {value}")
        return bool(value)

    def matrix(self) -> list[float]:
        return [self.f32() for _ in range(9)]


def parse(path: Path) -> dict:
    reader = Reader(path.read_bytes())
    if reader.raw(8) != MAGIC:
        raise ValueError(f"{path}: not a {MAGIC.decode()} catalog")
    version = reader.i32()
    if version != 3:
        raise ValueError(f"{path}: unsupported version {version}")
    profiles = []
    profile_count = reader.i32()
    if not 1 <= profile_count <= MAX_PROFILES:
        raise ValueError(f"{path}: profile count {profile_count}")
    for _ in range(profile_count):
        profiles.append({
            "id": reader.i32(),
            "low": reader.f32(),
            "high": reader.f32(),
            "m1": reader.matrix(),
            "m2": reader.matrix(),
        })
    by_id = {profile["id"] for profile in profiles}
    films = []
    film_count = reader.i32()
    if not 1 <= film_count <= MAX_FILMS:
        raise ValueError(f"{path}: film count {film_count}")
    for _ in range(film_count):
        film_id = reader.string()
        profile = reader.i32()
        if profile not in by_id:
            raise ValueError(f"{path}: film {film_id} points at unknown profile {profile}")
        offset = reader.f32()
        type_bw = reader.flag()
        runtime_bw = reader.flag()
        requires_color_stage = reader.flag()
        scales = [reader.f32() for _ in range(3)]
        curve_count = reader.i32()
        if curve_count not in (1, 3):
            raise ValueError(f"{path}: film {film_id} has {curve_count} curves")
        curves = [reader.string() for _ in range(curve_count)]
        for name in curves:
            if not name.endswith(".bin"):
                raise ValueError(f"{path}: film {film_id} curve {name} is not a .bin")
        films.append({
            "id": film_id,
            "profile": profile,
            "offset": offset,
            "typeBw": type_bw,
            "runtimeBw": runtime_bw,
            "requiresColorStage": requires_color_stage,
            "scales": scales,
            "curves": curves,
            "m1": reader.matrix(),
            "m2": reader.matrix(),
        })
    if reader.at != len(reader.data):
        raise ValueError(f"{path}: {len(reader.data) - reader.at} trailing bytes")
    return {"magic": MAGIC.decode(), "version": version, "profiles": profiles, "films": films}


def emit(spec: dict) -> bytes:
    out = bytearray()
    out += MAGIC
    out += struct.pack("<i", int(spec.get("version", 3)))
    profiles = spec["profiles"]
    out += struct.pack("<i", len(profiles))
    for profile in profiles:
        out += struct.pack("<i", int(profile["id"]))
        out += struct.pack("<ff", float(profile["low"]), float(profile["high"]))
        out += struct.pack("<9f", *[float(v) for v in profile["m1"]])
        out += struct.pack("<9f", *[float(v) for v in profile["m2"]])
    films = spec["films"]
    out += struct.pack("<i", len(films))
    known = {int(p["id"]) for p in profiles}
    for film in films:
        encoded = film["id"].encode("utf-8")
        out += struct.pack("<i", len(encoded)) + encoded
        if int(film["profile"]) not in known:
            raise ValueError(f"film {film['id']} points at unknown profile")
        out += struct.pack("<i", int(film["profile"]))
        out += struct.pack("<f", float(film["offset"]))
        for key in ("typeBw", "runtimeBw", "requiresColorStage"):
            out += struct.pack("<i", 1 if film[key] else 0)
        out += struct.pack("<3f", *[float(v) for v in film["scales"]])
        curves = film["curves"]
        if len(curves) not in (1, 3):
            raise ValueError(f"film {film['id']} needs 1 or 3 curves")
        out += struct.pack("<i", len(curves))
        for name in curves:
            data = name.encode("utf-8")
            out += struct.pack("<i", len(data)) + data
        out += struct.pack("<9f", *[float(v) for v in film["m1"]])
        out += struct.pack("<9f", *[float(v) for v in film["m2"]])
    return bytes(out)


def dump_command(args) -> int:
    spec = parse(args.catalog)
    text = json.dumps(spec, indent=2, ensure_ascii=False) + "\n"
    if args.output:
        args.output.write_text(text, encoding="utf-8")
        print(f"{args.catalog.name}: {len(spec['profiles'])} profiles, {len(spec['films'])} films -> {args.output}")
    else:
        print(text, end="")
    return 0


def build_command(args) -> int:
    spec = json.loads(args.spec.read_text(encoding="utf-8"))
    data = emit(spec)
    args.output.write_bytes(data)
    print(f"{len(spec['profiles'])} profiles, {len(spec['films'])} films -> {args.output} ({len(data)} bytes)")
    return 0


def verify_command(args) -> int:
    failures = 0
    for path in args.catalogs:
        original = path.read_bytes()
        spec = parse(path)
        rebuilt = emit(spec)
        if rebuilt != original:
            size_note = f"{len(original)} vs {len(rebuilt)} bytes" if len(original) != len(rebuilt) else "same size"
            first = next((i for i, (a, b) in enumerate(zip(original, rebuilt)) if a != b), min(len(original), len(rebuilt)))
            print(f"FAIL {path}: round trip differs ({size_note}, first mismatch at {first})")
            failures += 1
        else:
            print(f"ok   {path}: {len(spec['profiles'])} profiles, {len(spec['films'])} films, {len(original)} bytes identical")
    return 0 if failures == 0 else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)

    dump = sub.add_parser("dump", help="catalog -> JSON")
    dump.add_argument("catalog", type=Path)
    dump.add_argument("-o", "--output", type=Path)
    dump.set_defaults(handler=dump_command)

    build = sub.add_parser("build", help="JSON -> catalog")
    build.add_argument("spec", type=Path)
    build.add_argument("-o", "--output", type=Path, required=True)
    build.set_defaults(handler=build_command)

    verify = sub.add_parser("verify", help="dump and rebuild, then compare bytes")
    verify.add_argument("catalogs", type=Path, nargs="+")
    verify.set_defaults(handler=verify_command)

    args = parser.parse_args()
    return args.handler(args)


if __name__ == "__main__":
    raise SystemExit(main())
