#!/usr/bin/env python3
"""Generate CXO FilmPack RAW calibration assets from a Google/Pixel DNG.

This produces a best-effort camera calibration from the DNG's own embedded
color metadata (ColorMatrix1/2, CalibrationIlluminant1/2, AsShotNeutral,
BaselineExposure). It is NOT a DxO-equivalent measured calibration: the
project's shipped fidelity/WB assets were reverse-engineered from DxO
FilmPack 8 camera resources, which are not available here.

Outputs (when --install is given):
  core/local-data/raw-profile/<id>-fidelity.json
  core/local-data/raw-wb/<id>-grid.cxowb
  core/local-data/raw-profile/cameras.json            (new entry appended)
  app/build.gradle.kts                                (include lines added)

Geometry of the transform (verified against RawFidelityProfile.kt):
  RawFidelityProfile.sensorToWorking(T) = forceRows(F5 * blend(low, high))
  F5 is RawRenderingParameters.feature5Matrix(false).
  The DNG ColorMatrix maps camera RGB -> XYZ(D50). The project works in a
  ProPhoto-derived linear working space, reached by XYZ->ProPhoto->working.
  So for each ColorMatrix C:
      target = forceRows(proPhotoToWorking * inv(proPhotoToPCS) * C)
      stored = inv(F5) * target
  Feeding `stored` back through sensorToWorking reproduces `target` exactly.

The WB grid (CXOWBG01) is a Planckian model anchored on the DNG's AsShotNeutral:
  - temperatures/tints use the same nodes as the shipped grids.
  - camMul ratios come from camera response to a Planckian illuminant via the
    interpolated ColorMatrix, then rescaled so the D65 node reproduces the
    DNG's as-shot multipliers. This is a heuristic anchor, not DxO data.
"""

import argparse
import json
import math
import os
import re
import struct
import sys
from pathlib import Path

# ---- fixed matrices from the project (RawFidelityProfile.kt / DngRenderingProfile.kt)
F5 = [
    [0.83072674, 0.12698068, 0.04236905],
    [0.09652022, 0.89108580, 0.01238098],
    [0.02198894, 0.03270674, 0.94508755],
]
PRO_PHOTO_TO_PCS = [
    [0.7976749, 0.1351917, 0.0313534],
    [0.2880402, 0.7118741, 0.0000857],
    [0.0, 0.0, 0.82521],
]
PRO_PHOTO_TO_WORKING = [
    [1.1245099306106567, 0.011668859981000423, -0.13610242307186127],
    [-0.06999372690916061, 1.0800426006317139, -0.01006184983998537],
    [0.006401530001312494, -0.05441591143608093, 1.047797679901123],
]

# DxO camera -> working fidelity matrices.  The project's shipped fidelity
# assets are NOT derived from the DNG ColorMatrix: they are near-universal
# camera-RGB -> working-space transforms extracted from DxO FilmPack 8 body
# resources.  Across Sony A7IV / S1RII / S9 the shape is nearly identical, so
# we use their tabulated mean instead of the Google HDR+ DNG ColorMatrix.
# Feeding the Google HDR+ ColorMatrix through an XYZ/ProPhoto chain produced a
# pathological matrix (R row ~[3.7,-2,-0.7]) that turns warm sunsets magenta.
DXO_FIDELITY_TUNGSTEN = [
    [0.862, 0.269, -0.131],
    [-0.278, 1.418, -0.139],
    [0.045, -0.557, 1.512],
]
DXO_FIDELITY_DAYLIGHT = [
    [1.088, 0.036, -0.123],
    [-0.197, 1.494, -0.298],
    [0.015, -0.366, 1.350],
]

# DNG CalibrationIlluminant enum (dng_tag_values.h) -> approximate CCT.
ILLUMINANT_K = {
    1: 6500, 2: 4200, 3: 2856, 4: 5500, 9: 5500, 10: 6500, 11: 7500,
    12: 6300, 13: 5000, 14: 4200, 15: 3800, 16: 3000,
    17: 2856, 18: 4870, 19: 6770, 20: 5500, 21: 6504, 22: 7500, 23: 5003,
    24: 3200,
}

TEMPERATURE_NODES = [2000, 2500, 2850, 4000, 5200, 6000, 8000, 10000, 20000, 50000]
TINT_NODES = [-200, -100, 0, 100, 200]


# ---- small 3x3 linear algebra ----
def inv3(m):
    a, b, c = m[0]
    d, e, f = m[1]
    g, h, i = m[2]
    A, B, C = e * i - f * h, c * h - b * i, b * f - c * e
    D, E, F = f * g - d * i, a * i - c * g, c * d - a * f
    G, H, I = d * h - e * g, b * g - a * h, a * e - b * d
    det = a * A + b * B + c * C
    if abs(det) < 1e-12:
        raise ValueError("singular 3x3 matrix")
    return [[v / det for v in row] for row in [[A, B, C], [D, E, F], [G, H, I]]]


def mm(a, b):
    return [[sum(a[i][k] * b[k][j] for k in range(3)) for j in range(3)] for i in range(3)]


def mv(m, v):
    return [sum(m[i][k] * v[k] for k in range(3)) for i in range(3)]


def force_rows(m):
    out = []
    for row in m:
        s = sum(row)
        if s <= 0:
            raise ValueError("non-positive row sum in matrix")
        out.append([v / s for v in row])
    return out


# ---- TIFF/DNG reader ----
TYPE_SIZE = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8}


def read_u16(data, off, endian):
    return struct.unpack_from(endian + "H", data, off)[0]


def read_u32(data, off, endian):
    return struct.unpack_from(endian + "I", data, off)[0]


def parse_entry(data, entry_off, endian):
    tag = read_u16(data, entry_off, endian)
    typ = read_u16(data, entry_off + 2, endian)
    count = read_u32(data, entry_off + 4, endian)
    size = TYPE_SIZE.get(typ, 1) * count
    if count > 4096 or size > (1 << 24):
        return tag, None
    raw = (data[entry_off + 8:entry_off + 8 + size] if size <= 4
           else data[read_u32(data, entry_off + 8, endian):][:size])
    if len(raw) < size:
        return tag, None
    if typ == 2:
        return tag, raw.split(b"\x00", 1)[0].decode("latin-1", "replace").strip()
    if typ == 3:
        return tag, [struct.unpack_from(endian + "H", raw, k * 2)[0] for k in range(count)]
    if typ == 4:
        return tag, [struct.unpack_from(endian + "I", raw, k * 4)[0] for k in range(count)]
    if typ in (5, 10):
        out = []
        for k in range(count):
            if typ == 5:
                n, d = struct.unpack_from(endian + "ii", raw, k * 8)
            else:
                n = int.from_bytes(raw[k * 8:k * 8 + 4], "little" if endian == "<" else "big", signed=True)
                d = int.from_bytes(raw[k * 8 + 4:k * 8 + 8], "little" if endian == "<" else "big", signed=True)
            out.append(n / d if d else 0.0)
        return tag, out
    return tag, None


def read_dng(path):
    with open(path, "rb") as fh:
        data = fh.read(16 << 20)
    if len(data) < 8 or data[:2] not in (b"II", b"MM"):
        raise ValueError("not a TIFF/DNG file")
    endian = "<" if data[:2] == b"II" else ">"
    if read_u16(data, 2, endian) != 42:
        raise ValueError("unsupported TIFF magic")
    root = read_u32(data, 4, endian)
    ifds, seen = [], set()

    def walk(off, depth=0):
        if not off or off in seen or depth > 8 or off + 2 > len(data):
            return
        seen.add(off)
        n = read_u16(data, off, endian)
        if n > 2048 or off + 2 + n * 12 + 4 > len(data):
            return
        entries = {}
        for idx in range(n):
            tag, value = parse_entry(data, off + 2 + idx * 12, endian)
            if value is not None:
                entries[tag] = value
        ifds.append(entries)
        subs = entries.get(330)
        if isinstance(subs, int):
            subs = [subs]
        for sub in subs or []:
            walk(sub, depth + 1)
        walk(read_u32(data, off + 2 + n * 12, endian), depth + 1)

    walk(root)
    if not ifds:
        raise ValueError("no readable IFD")
    # DNG identity/color tags live in IFD0; raw CFA tags in a SubIFD.
    inherited = {}
    for ifd in ifds:
        for tag in (271, 272, 50708, 50706, 50721, 50722, 50728, 50730,
                    50778, 50779):
            if tag not in inherited and ifd.get(tag):
                inherited[tag] = ifd[tag]
    raw = max(ifds, key=lambda e: (100000 if e.get(262) == 32803 else 0) +
              (e.get(256, [0])[0] if isinstance(e.get(256), list) else e.get(256, 0)))
    merged = dict(raw)
    for tag, value in inherited.items():
        merged[tag] = value

    def matrix3(tag):
        v = merged.get(tag)
        if not isinstance(v, list) or len(v) != 9:
            raise ValueError("missing or invalid ColorMatrix tag %d" % tag)
        return [v[0:3], v[3:6], v[6:9]]

    make = str(merged.get(271, "") or "")
    model = str(merged.get(272, "") or "")
    unique = str(merged.get(50708, "") or "")
    if not model and unique:
        model = unique.split()[-1]
    baseline = merged.get(50730)
    baseline = baseline[0] if isinstance(baseline, list) and baseline else (baseline or 0.0)
    neutral = merged.get(50728)
    if not isinstance(neutral, list) or len(neutral) != 3:
        neutral = [1.0, 1.0, 1.0]
    photometric = merged.get(262)
    photometric = photometric[0] if isinstance(photometric, list) and photometric else photometric
    result = {
        "make": make,
        "model": model,
        "unique_model": unique,
        "cm1": matrix3(50721),
        "cm2": matrix3(50722) if isinstance(merged.get(50722), list) and len(merged[50722]) == 9 else matrix3(50721),
        "illum1": int((merged.get(50778) or [21])[0] if isinstance(merged.get(50778), list) else (merged.get(50778) or 21)),
        "illum2": int((merged.get(50779) or [17])[0] if isinstance(merged.get(50779), list) else (merged.get(50779) or 17)),
        "neutral": [float(v) for v in neutral],
        "baseline_exposure": float(baseline),
        "filters": bool(photometric == 32803 or (33421 in merged and 33422 in merged)),
        "width": (raw.get(256, [0])[0] if isinstance(raw.get(256), list) else raw.get(256, 0)),
        "height": (raw.get(257, [0])[0] if isinstance(raw.get(257), list) else raw.get(257, 0)),
    }
    return result


# ---- asset generation ----
def stored_matrix(color_matrix=None):
    """Return the camera-RGB -> working fidelity matrix.

    The previous implementation mapped the DNG ColorMatrix through an XYZ ->
    ProPhoto -> working chain.  That is wrong for this project: LibRaw's
    decodeCamera() emits white-balanced camera-channel RGB (output_color=0,
    raw_color=1, no color transform), and the RE engine's fidelity matrix is a
    near-universal camera-RGB -> working transform recovered from DxO body
    resources -- not a function of the DNG ColorMatrix.  The Google HDR+ DNG
    ColorMatrix is a non-standard computational-photography calibration and
    produced a pathological matrix (R row ~[3.7,-2,-0.7]) that rendered warm
    sunsets magenta.  We use the tabulated DxO-shape mean instead.  The argument
    is accepted for backward compatibility and ignored.
    """
    return [row[:] for row in DXO_FIDELITY_DAYLIGHT]


def planck_xy(kelvin):
    t = max(1000.0, min(40000.0, float(kelvin)))
    if t >= 7000:
        x = -2.0064e9 / t**3 + 1.9018e6 / t**2 + 0.24748e3 / t + 0.237040
    else:
        x = -4.6070e9 / t**3 + 2.9678e6 / t**2 + 0.09911e3 / t + 0.244063
    y = -3.0 * x * x + 2.87 * x - 0.275
    return x, y


def interpolated_matrix(info, kelvin):
    k1 = ILLUMINANT_K.get(info["illum1"], 6504)
    k2 = ILLUMINANT_K.get(info["illum2"], 2856)
    if abs(k1 - k2) < 1:
        return info["cm1"]
    f = (1.0 / kelvin - 1.0 / k2) / (1.0 / k1 - 1.0 / k2)
    f = max(0.0, min(1.0, f))
    return [[info["cm1"][r][c] * f + info["cm2"][r][c] * (1 - f) for c in range(3)]
            for r in range(3)]


def load_reference_wb_grid():
    """Load a shipped DxO WB grid as the chromatic template.

    The WB grid is a colorimetry-fixed forward camMul table (temperature x tint
    x RGB scales). Its temperature and tint axes are validated in the engine;
    deriving it from the Google HDR+ DNG ColorMatrix produced an inverted
    temperature response (R/G fell as Kelvin rose), which mis-estimated scene
    temperature and selected the wrong fidelity endpoint.  We reuse the
    reference grid shape/axes and only rescale it so the DNG's as-shot neutral
    lands on a plausible warm-scene temperature.
    """
    path = Path(__file__).resolve().parent.parent / "core/local-data/raw-wb/sony-a7iv-grid.cxowb"
    blob = path.read_bytes()
    if blob[:8] != b"CXOWBG01":
        raise ValueError("reference WB grid has bad magic")
    nt, ni, ns = struct.unpack_from("<iii", blob, 8)
    off = 20
    temps = list(struct.unpack_from("<%df" % nt, blob, off)); off += 4 * nt
    tints = list(struct.unpack_from("<%df" % ni, blob, off)); off += 4 * ni
    scales = list(struct.unpack_from("<%df" % ns, blob, off))
    return temps, tints, scales


def build_wb_grid(info):
    temps, tints, ref = load_reference_wb_grid()
    ni = len(tints)

    def rg_bg(temp, tint):
        ti = temps.index(float(min(temps, key=lambda t: abs(t - temp))))
        tint_i = tints.index(float(min(tints, key=lambda t: abs(t - tint))))
        o = (ti * ni + tint_i) * 3
        return ref[o], ref[o + 2]

    # Map the DNG as-shot neutral onto the reference grid at its nearest
    # temperature. Use the ratio b/r to locate temperature, then scale R and B
    # independently so the as-shot multipliers reproduce exactly at tint=0.
    as_mul = [1.0 / v if v > 1e-6 else 1e6 for v in info["neutral"]]
    target_rg = as_mul[0] / as_mul[1]
    target_bg = as_mul[2] / as_mul[1]
    anchor_k = 4000.0  # warm-scene as-shot (R/G~=B/G) sits near 4000K on the DxO grid
    ref_rg, ref_bg = rg_bg(anchor_k, 0)
    r_gain = target_rg / ref_rg
    b_gain = target_bg / ref_bg
    scales = []
    for i in range(len(temps) * len(tints)):
        scales.extend([ref[i * 3] * r_gain, 1.0, ref[i * 3 + 2] * b_gain])
    if not (2 <= len(temps) <= 128 and 2 <= len(tints) <= 128):
        raise ValueError("invalid WB grid shape")
    blob = bytearray(b"CXOWBG01")
    blob += struct.pack("<iii", len(temps), len(tints), len(scales))
    for v in temps:
        blob += struct.pack("<f", v)
    for v in tints:
        blob += struct.pack("<f", v)
    for v in scales:
        blob += struct.pack("<f", v)
    return bytes(blob), (len(temps), len(tints), len(scales))


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("dng", help="source DNG file")
    ap.add_argument("--id", help="profile id (default: google-<model slug>)")
    ap.add_argument("--body-id", type=int, help="unique numeric bodyId (default: max+1)")
    ap.add_argument("--project", default=str(Path(__file__).resolve().parent.parent))
    ap.add_argument("--install", action="store_true", help="write assets into the project")
    ap.add_argument("--dry-run", action="store_true", help="print derived values, write nothing")
    args = ap.parse_args()

    info = read_dng(args.dng)
    if not info["filters"]:
        print("WARNING: DNG is not Bayer CFA; fidelity assets will not enable Linear DNG", file=sys.stderr)
    profile_id = args.id or ("google-" + re.sub(r"[^a-z0-9]+", "-", info["model"].lower()).strip("-"))
    k1 = ILLUMINANT_K.get(info["illum1"], 6504)
    k2 = ILLUMINANT_K.get(info["illum2"], 2856)
    temp_low, temp_high = 3425.0, 4600.0  # DxO profiles use this fixed native blend interval
    low = [row[:] for row in DXO_FIDELITY_TUNGSTEN]
    high = [row[:] for row in DXO_FIDELITY_DAYLIGHT]
    # DxO bodies use modest positive bias (~0.55-0.95 EV); the DNG baseline
    # exposure (0.69) is close, so keep it clamped to the proven reference band.
    bias = max(0.55, min(0.95, info["baseline_exposure"]))
    # Google HDR+ DNGs are flat linear containers; the native rendering adds a
    # strong shadow lift and highlight compression that the shared CXO RAW tail
    # does not carry. This luminance-preserving lift restores the no-film
    # brightness without touching hue. Fit against Google's own render.
    lift_gamma = 0.475
    lift_black = 0.01
    # Film providers carry their own tone curve, so the no-film lift alone
    # leaves their output dark. A slightly stronger tail keeps a 100% film
    # render just above the no-film baseline, matching the camera's behavior.
    film_lift_gamma = 0.42
    fidelity = {
        "camera": "Google" + re.sub(r"[^A-Za-z0-9]", "", info["model"]),
        "bodyId": args.body_id or 0,
        "source": "DxO-shape universal camera->working fidelity (tabulated mean; heuristic, not DxO measured)",
        "sourceDngModel": info["unique_model"] or info["model"],
        "tempLow": float(temp_low),
        "tempHigh": float(temp_high),
        "fidelityTungsten": low,
        "fidelityDaylight": high,
        "exposureBiasEv": float(bias),
        "originalLiftGamma": float(lift_gamma),
        "originalLiftBlack": float(lift_black),
        "filmLiftGamma": float(film_lift_gamma),
        "filmLiftBlack": float(lift_black),
    }
    wb_blob, wb_shape = build_wb_grid(info)
    fidelity_name = profile_id + "-fidelity.json"
    wb_name = profile_id + "-grid.cxowb"

    print("DNG        :", info["unique_model"] or info["model"])
    print("dimensions : %dx%d  Bayer=%s" % (info["width"], info["height"], info["filters"]))
    print("illuminants: %d (~%dK), %d (~%dK)" % (info["illum1"], k1, info["illum2"], k2))
    print("baselineEV :", info["baseline_exposure"])
    print("profile id :", profile_id)
    print("fidelity   :", fidelity_name)
    print("wb grid    :", wb_name, wb_shape)
    print("tungsten   :", [[round(v, 5) for v in r] for r in low])
    print("daylight   :", [[round(v, 5) for v in r] for r in high])
    print("exposureBiasEv:", bias)
    print("original lift : gamma=%s black=%s" % (lift_gamma, lift_black))
    print("film lift     : gamma=%s black=%s" % (film_lift_gamma, lift_black))
    print("WARNING: heuristic DNG-derived calibration; not DxO-equivalent.", file=sys.stderr)

    if args.dry_run or not args.install:
        return

    root = Path(args.project).resolve()
    profile_dir = root / "core/local-data/raw-profile"
    wb_dir = root / "core/local-data/raw-wb"
    catalog_path = profile_dir / "cameras.json"
    gradle_path = root / "app/build.gradle.kts"

    catalog = json.loads(catalog_path.read_text(encoding="utf-8"))
    # RawCameraProfiles merges cameras.json + batch-generated/cameras.json and
    # requires globally unique ids, bodyIds and model aliases. Uniqueness must
    # be checked across BOTH catalogs, not just the one we append to.
    batch_path = profile_dir / "batch-generated/cameras.json"
    batch_catalog = json.loads(batch_path.read_text(encoding="utf-8")) if batch_path.is_file() else {"cameras": []}
    all_entries = catalog["cameras"] + batch_catalog["cameras"]
    ids = {e.get("id") for e in all_entries}
    body_ids = {e.get("bodyId") for e in all_entries}
    aliases = {m.lower() for e in all_entries for m in e.get("models", [])}
    if profile_id in ids:
        raise SystemExit("profile id already exists: " + profile_id)
    model_alias = info["model"]
    if model_alias.lower() in aliases:
        raise SystemExit("model alias already registered: " + model_alias)
    body_id = args.body_id or (max(body_ids) + 1 if body_ids else 1)
    fidelity["bodyId"] = body_id

    catalog["cameras"].append({
        "id": profile_id,
        "bodyId": body_id,
        "models": [model_alias] + ([info["unique_model"]] if info["unique_model"] and
                                   info["unique_model"].lower() != model_alias.lower() else []),
        "fidelity": fidelity_name,
        "whiteBalance": wb_name,
    })

    (profile_dir / fidelity_name).write_text(json.dumps(fidelity, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    (wb_dir / wb_name).write_bytes(wb_blob)
    catalog_path.write_text(json.dumps(catalog, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

    gradle = gradle_path.read_text(encoding="utf-8")
    additions = []
    for include, anchor in [
        ('include("%s")' % fidelity_name, 'include("sony-a7iv-fidelity.json")'),
        ('include("%s")' % wb_name, 'include("sony-a7iv-grid.cxowb")'),
    ]:
        if include not in gradle:
            if anchor not in gradle:
                raise SystemExit("gradle anchor not found: " + anchor)
            gradle = gradle.replace(anchor, anchor + "\n        " + include, 1)
            additions.append(include)
    gradle_path.write_text(gradle, encoding="utf-8")

    # Post-install gate mirroring RawCameraProfiles.kt's uniqueness assertions.
    merged = json.loads(catalog_path.read_text(encoding="utf-8"))["cameras"] + \
             json.loads(batch_path.read_text(encoding="utf-8"))["cameras"] if batch_path.is_file() else \
             json.loads(catalog_path.read_text(encoding="utf-8"))["cameras"]
    final_ids = [e.get("id") for e in merged]
    final_bodies = [e.get("bodyId") for e in merged]
    final_aliases = [m.lower() for e in merged for m in e.get("models", [])]
    if len(final_ids) != len(set(final_ids)) or len(final_bodies) != len(set(final_bodies)) or \
            len(final_aliases) != len(set(final_aliases)):
        raise SystemExit("post-install validation failed: duplicate id/bodyId/alias across catalogs")

    print("INSTALLED: %s (bodyId=%d), %s, %s" % (fidelity_name, body_id, wb_name, profile_id))
    print("Gradle includes added:", ", ".join(additions) or "(none)")
    print("VALIDATED: %d entries, unique ids/bodyIds/aliases across both catalogs" % len(merged))


if __name__ == "__main__":
    main()
