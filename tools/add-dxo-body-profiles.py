#!/usr/bin/env python3
"""Turn archived DxO `.dxoCB` payloads into CXO body calibration entries.

The archive under `FilmPack/CameraModules/CameraBody/` holds decrypted
gzip+JSON payloads of the shipping camera modules. Each one carries the same
numeric material the hand-written `s1rii-fidelity.json` was built from, so a
module converts straight into the two files the app reads:

    profiles/body-<id>-fidelity.json    camera -> working-space matrices
    white-balance/body-<id>.cxowb       temperature x tint scale grid

Model aliases are taken from `CameraBodyTables.dxoJ` -> `MakerModelMap`, which
stores the EXIF `Model` strings LibRaw normalises to. That table -- not
`CameraBodyReadableNames` -- is the correct source: readable names carry UI
suffixes ("iPhone 16 Pro / 16 Pro Max - Main Camera") that no camera ever writes
into EXIF, while MakerModelMap holds "DC-S1RM2", "Z5_2C", "V-LUX (Typ 114)".

Default is a read-only audit. `--apply` writes files and updates the catalog.

    python tools/add-dxo-body-profiles.py
    python tools/add-dxo-body-profiles.py --apply
"""

from __future__ import annotations

import argparse
import hashlib
import json
import struct
import sys
from pathlib import Path

WB_MAGIC = b"CXOWBG01"
# The loader accepts any grid in 2..128 x 2..128 as long as ns == nt*ni*3.
# Most bodies ship 10x5, but OM System bodies use 9x5, so the shape is per-body.
WB_AXIS_MIN, WB_AXIS_MAX = 2, 128


def f32(value: float) -> float:
    """Round-trip through float32 so emitted JSON matches what the app parses."""
    return struct.unpack("<f", struct.pack("<f", value))[0]


def json_bytes(document: dict) -> bytes:
    """Same serialisation the shipped profiles use: sorted keys, 2-space indent."""
    return (json.dumps(document, sort_keys=True, indent=2, ensure_ascii=False) + "\n").encode()


def load_aliases(tables_path: Path) -> dict[int, list[str]]:
    """bodyId -> EXIF model strings, from MakerModelMap."""
    tables = json.loads(tables_path.read_text(encoding="utf-8"))
    aliases: dict[int, list[str]] = {}
    for spec in tables["MakerModelMap"].values():
        for model, body_id in spec.get("bodyTable", {}).items():
            bucket = aliases.setdefault(body_id, [])
            if model not in bucket:
                bucket.append(model)
    return aliases


def load_body_types(tables_path: Path) -> dict[str, int]:
    tables = json.loads(tables_path.read_text(encoding="utf-8"))
    return tables["BodyTypes"]


def build_fidelity(module: dict, module_name: str, source_sha: str) -> dict:
    """Map one decrypted .dxoCB payload onto the CXORAWPROFILE1 field set."""
    wb = module["whiteBalance"]
    temp_low, temp_high = f32(wb["tempLow"]), f32(wb["tempHigh"])
    return {
        "schema": "CXORAWPROFILE1",
        "bodyId": module["cameraIdentifiers"]["bodyId"],
        "camera": module["cameraIdentifiers"]["bodyType"],
        "source": f"{module_name}.dxoCB.crypted-throws.decoded.json",
        "sourceProfileSha256": source_sha,
        "tempLow": temp_low,
        "tempHigh": temp_high,
        # Kept for field parity with the shipped profiles. The loader reads
        # tempLow/tempHigh; these two restate the same window as origin+span.
        "interpolationOrigin": temp_low,
        "interpolationDivisor": f32(temp_high - temp_low),
        "exposureBiasEv": f32(module["evbias2fidelity"]),
        "fidelityTungsten": [[f32(v) for v in row] for row in module["colorData"]["fidelityTungsten"]],
        "fidelityDaylight": [[f32(v) for v in row] for row in module["colorData"]["fidelityDaylight"]],
    }


def build_wb(module: dict) -> tuple[bytes, list[int]]:
    """Emit CXOWBG01 exactly as RawCameraProfiles.load() reads it."""
    grid = module["whiteBalance"]["tempTint"]
    temperatures = [f32(t["temperature"]) for t in grid]
    tints = [f32(s["tint"]) for s in grid[0]["tintScales"]]
    scales: list[float] = []
    for temperature_row in grid:
        for tint_scale in temperature_row["tintScales"]:
            scales.extend((f32(tint_scale["scaleRed"]), f32(tint_scale["scaleGreen"]),
                           f32(tint_scale["scaleBlue"])))
    nt, ni, ns = len(temperatures), len(tints), len(scales)
    if not (WB_AXIS_MIN <= nt <= WB_AXIS_MAX and WB_AXIS_MIN <= ni <= WB_AXIS_MAX and ns == nt * ni * 3):
        raise ValueError(f"unexpected WB grid {nt}x{ni}x{ns}")
    blob = (WB_MAGIC
            + struct.pack("<iii", nt, ni, ns)
            + struct.pack(f"<{nt}f", *temperatures)
            + struct.pack(f"<{ni}f", *tints)
            + struct.pack(f"<{ns}f", *scales))
    return blob, [nt, ni, ns]


def self_test(modules: dict[str, dict], data_dir: Path) -> bool:
    """Regenerate the one module CXO already ships and diff it against the result."""
    ok = True
    reference_wb = data_dir.parent / "raw-wb" / "s1rii-grid.golden"
    reference_fid = data_dir / "s1rii-fidelity.json"
    module = modules.get("CB_PanasonicS1RII")
    if module is None:
        print("self-test: CB_PanasonicS1RII missing from archive, skipped")
        return True

    generated_wb, shape = build_wb(module)
    if reference_wb.exists():
        expected = reference_wb.read_bytes()
        same = generated_wb == expected
        print(f"self-test WB: {len(generated_wb)} bytes {shape} vs {reference_wb.name} "
              f"{len(expected)} bytes -> {'identical' if same else 'MISMATCH'}")
        ok &= same
    else:
        print(f"self-test WB: reference {reference_wb} not found, skipped")

    if reference_fid.exists():
        shipped = json.loads(reference_fid.read_text(encoding="utf-8"))
        generated = build_fidelity(module, "CB_PanasonicS1RII",
                                   hashlib.sha256(b"").hexdigest())
        worst = 0.0
        for key in ("fidelityDaylight", "fidelityTungsten"):
            for a_row, b_row in zip(generated[key], shipped[key]):
                for a, b in zip(a_row, b_row):
                    worst = max(worst, abs(a - b))
        for key in ("tempLow", "tempHigh", "exposureBiasEv"):
            worst = max(worst, abs(generated[key] - shipped[key]))
        print(f"self-test fidelity: max |delta| = {worst:.3g} vs {reference_fid.name}")
        ok &= worst < 1e-6
    else:
        print(f"self-test fidelity: reference {reference_fid} not found, skipped")
    return ok


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--archive", type=Path,
                        default=Path("../FilmPack/CameraModules"),
                        help="archive root holding CameraBody/ and CameraBodyTables.dxoJ.json")
    parser.add_argument("--data", type=Path, default=Path("local-data/raw-profile"),
                        help="product calibration directory")
    parser.add_argument("--apply", action="store_true", help="write files and update the catalog")
    parser.add_argument("--self-test", action="store_true", help="only verify the S1RII round trip")
    args = parser.parse_args()

    archive: Path = args.archive
    data_dir: Path = args.data
    body_dir = archive / "CameraBody"
    tables_path = archive / "CameraBodyTables.dxoJ.json"
    if not body_dir.is_dir() or not tables_path.exists():
        print(f"archive incomplete: need {body_dir} and {tables_path}", file=sys.stderr)
        return 2

    aliases = load_aliases(tables_path)
    body_types = load_body_types(tables_path)

    modules: dict[str, dict] = {}
    for path in sorted(body_dir.glob("*.dxoCB.json")):
        modules[path.name.replace(".dxoCB.json", "")] = json.loads(path.read_text(encoding="utf-8"))

    if args.self_test:
        return 0 if self_test(modules, data_dir) else 1

    batch_catalog_path = data_dir / "batch-generated" / "cameras.json"
    hand_catalog_path = data_dir / "cameras.json"
    batch_catalog = json.loads(batch_catalog_path.read_text(encoding="utf-8"))
    hand_catalog = json.loads(hand_catalog_path.read_text(encoding="utf-8"))

    taken_body_ids = {row["bodyId"] for row in batch_catalog["cameras"]}
    taken_body_ids |= {row["bodyId"] for row in hand_catalog["cameras"]}
    taken_models = set()
    for catalog in (batch_catalog, hand_catalog):
        for row in catalog["cameras"]:
            taken_models |= {m.strip().lower() for m in row["models"]}

    print(f"archive modules: {len(modules)}   body types: {len(body_types)}   "
          f"catalog: {len(batch_catalog['cameras'])} batch + {len(hand_catalog['cameras'])} hand")

    if not self_test(modules, data_dir):
        print("self-test failed, refusing to proceed", file=sys.stderr)
        return 1

    planned: list[dict] = []
    skipped_no_module: list[str] = []
    skipped_taken: list[str] = []
    skipped_no_alias: list[str] = []

    for body_type, body_id in sorted(body_types.items(), key=lambda kv: kv[1]):
        if body_id in taken_body_ids:
            module = next((m for m in modules.values()
                           if m["cameraIdentifiers"]["bodyId"] == body_id), None)
            skipped_taken.append(f"{body_id} {body_type}" + (" (module)" if module else ""))
            continue
        module_name = next((name for name, m in modules.items()
                            if m["cameraIdentifiers"]["bodyId"] == body_id), None)
        if module_name is None:
            skipped_no_module.append(f"{body_id} {body_type}")
            continue
        names = aliases.get(body_id, [])
        fresh = [m for m in names if m.strip().lower() not in taken_models]
        if not fresh:
            skipped_no_alias.append(f"{body_id} {body_type}")
            continue
        planned.append({
            "bodyId": body_id,
            "bodyType": body_type,
            "module": module_name,
            "models": fresh,
        })

    print(f"\nplan: {len(planned)} addable, {len(skipped_no_alias)} no usable alias, "
          f"{len(skipped_no_module)} without module, {len(skipped_taken)} already present")
    print("\n-- addable --")
    for item in planned:
        print(f"  {item['bodyId']:6d}  {item['bodyType']:26s} {item['module']:34s} {item['models']}")
    if skipped_no_alias:
        print("\n-- no EXIF alias (sub-cameras share one body name) --")
        for row in skipped_no_alias:
            print(f"  {row}")
    if skipped_taken:
        print("\n-- already covered --")
        for row in skipped_taken:
            print(f"  {row}")

    if not args.apply:
        print("\nread-only audit; rerun with --apply to write")
        return 0

    profile_dir = data_dir / "batch-generated" / "profiles"
    wb_dir = data_dir / "batch-generated" / "white-balance"
    profile_dir.mkdir(parents=True, exist_ok=True)
    wb_dir.mkdir(parents=True, exist_ok=True)

    added = 0
    for item in planned:
        module = modules[item["module"]]
        source_path = body_dir / f"{item['module']}.dxoCB.json"
        source_sha = hashlib.sha256(source_path.read_bytes()).hexdigest()
        fidelity = build_fidelity(module, item["module"], source_sha)
        profile_bytes = json_bytes(fidelity)
        wb_bytes, wb_shape = build_wb(module)

        profile_rel = f"batch-generated/profiles/body-{item['bodyId']}-fidelity.json"
        wb_rel = f"batch-generated/white-balance/body-{item['bodyId']}.cxowb"
        (data_dir / profile_rel).write_bytes(profile_bytes)
        (data_dir / wb_rel).write_bytes(wb_bytes)

        batch_catalog["cameras"].append({
            "bodyId": item["bodyId"],
            "fidelity": profile_rel,
            "id": f"body-{item['bodyId']}",
            "models": item["models"],
            "profileSha256": hashlib.sha256(profile_bytes).hexdigest(),
            "whiteBalance": wb_rel,
            "whiteBalanceSha256": hashlib.sha256(wb_bytes).hexdigest(),
            "whiteBalanceShape": wb_shape,
        })
        added += 1
        print(f"  wrote body-{item['bodyId']} ({', '.join(item['models'])})")

    batch_catalog["cameras"].sort(key=lambda row: row["bodyId"])
    batch_catalog["generatedCameraCount"] = len(batch_catalog["cameras"])
    counts = batch_catalog.get("generatedSourceCounts", {})
    counts["external_dxoCB"] = counts.get("external_dxoCB", 0) + added
    batch_catalog["generatedSourceCounts"] = counts
    supplement = batch_catalog.setdefault("supplementalProfiles", {})
    supplement["addedBodyIds"] = sorted(
        supplement.get("addedBodyIds", []) + [item["bodyId"] for item in planned])
    supplement["note"] = ("Decrypted dxoCB payloads from the FilmPack 8 archive; "
                          "aliases taken from CameraBodyTables.dxoJ MakerModelMap.")
    batch_catalog_path.write_bytes(json_bytes(batch_catalog))

    print(f"\nadded {added} bodies; catalog now {len(batch_catalog['cameras'])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
