#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJECT_DIR"

REPORT_DIR="$PROJECT_DIR/build/google-dng"
BASE_MODEL=""
BATCH_BUILD=0
DRY_RUN=0
SKIP_BUILD=0
EXPERIMENTAL_LINEAR=0
DNG_FILES=()

usage() {
  cat <<'EOF'
Usage: tools/build-google-dng.sh [options] [DNG_FILE ...]

Detect Google/Pixel DNG files, optionally add a camera profile entry, then build
the debug APK.

Options:
  --base-model MODEL   Use an existing calibrated body as surrogate for a Bayer
                       Google DNG. Example: --base-model ILCE-7M4
  --experimental-linear
                       Patch the DNG bridge to accept Google Linear DNG with an
                       embedded profile. Experimental and unvalidated.
  --report-dir DIR     Detection report directory (default: build/google-dng)
  --batch              Build without requiring a detected Google DNG
  --dry-run            Print changes, do not modify sources or build
  --no-build           Detect/patch only, do not run Gradle
  -h, --help           Show this help

Notes:
  - Linear DNG (filters == 0) cannot be enabled by a profile entry. The project
    currently accepts profiled Linear DNG only when make == Apple.
  - A surrogate base model builds and accepts the file, but its color is not
    calibrated for the Google body. Use real calibration assets for production.
EOF
}

die() { echo "ERROR: $*" >&2; exit 1; }
log() { echo "==> $*"; }

while (($#)); do
  case "$1" in
    --base-model)
      (($# >= 2)) || die "--base-model requires a value"
      BASE_MODEL="$2"; shift 2 ;;
    --report-dir)
      (($# >= 2)) || die "--report-dir requires a value"
      REPORT_DIR="$2"; shift 2 ;;
    --batch) BATCH_BUILD=1; shift ;;
    --experimental-linear) EXPERIMENTAL_LINEAR=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    --no-build) SKIP_BUILD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    -*) die "unknown option: $1" ;;
    *) DNG_FILES+=("$1"); shift ;;
  esac
done

mkdir -p "$REPORT_DIR"
PROBE_PY="$REPORT_DIR/dng_probe.py"
cat > "$PROBE_PY" <<'PY'
import json
import os
import struct
import sys
import traceback

TYPE_SIZE = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 6: 1, 7: 1, 8: 2, 9: 4, 10: 8, 11: 4, 12: 8}
SEEN_LIMIT = 128
ENTRY_LIMIT = 1024


def u16(data, off, e):
    return struct.unpack_from(e + "H", data, off)[0]


def u32(data, off, e):
    return struct.unpack_from(e + "I", data, off)[0]


def i32(data, off, e):
    return struct.unpack_from(e + "i", data, off)[0]


def ascii_value(raw):
    return raw.split(b"\x00", 1)[0].decode("latin-1", "replace").strip()


def parse_value(data, entry_off, e):
    tag = u16(data, entry_off, e)
    typ = u16(data, entry_off + 2, e)
    count = u32(data, entry_off + 4, e)
    size = TYPE_SIZE.get(typ, 1) * count
    if count > ENTRY_LIMIT or size > 1 << 24:
        return tag, None
    if size <= 4:
        raw = data[entry_off + 8:entry_off + 8 + size]
    else:
        off = u32(data, entry_off + 8, e)
        if off + size > len(data):
            return tag, None
        raw = data[off:off + size]
    if typ == 2:
        value = ascii_value(raw)
    elif typ == 3:
        value = [struct.unpack_from(e + "H", raw, i * 2)[0] for i in range(count)]
    elif typ == 4:
        value = [struct.unpack_from(e + "I", raw, i * 4)[0] for i in range(count)]
    elif typ in (1, 6, 7):
        value = list(raw)
    elif typ == 5:
        value = []
        for i in range(count):
            n = i32(raw, i * 8, e)
            d = i32(raw, i * 8 + 4, e)
            value.append(n / d if d else 0.0)
    elif typ == 10:
        value = []
        for i in range(count):
            n = int.from_bytes(raw[i * 8:i * 8 + 4], "little" if e == "<" else "big", signed=True)
            d = int.from_bytes(raw[i * 8 + 4:i * 8 + 8], "little" if e == "<" else "big", signed=True)
            value.append(n / d if d else 0.0)
    else:
        value = None
    if isinstance(value, list) and count == 1:
        value = value[0]
    return tag, value


def probe(path):
    with open(path, "rb") as fh:
        data = fh.read(8 << 20)
    if len(data) < 8 or data[:2] not in (b"II", b"MM"):
        raise ValueError("not a TIFF/DNG file")
    e = "<" if data[:2] == b"II" else ">"
    if u16(data, 2, e) != 42:
        raise ValueError("unsupported TIFF magic")
    root = u32(data, 4, e)
    ifds = []
    seen = set()

    def walk(off, depth=0):
        if not off or off in seen or len(seen) >= SEEN_LIMIT or depth > 8:
            return
        seen.add(off)
        if off + 2 > len(data):
            return
        n = u16(data, off, e)
        if n > ENTRY_LIMIT or off + 2 + n * 12 + 4 > len(data):
            return
        entries = {}
        for i in range(n):
            tag, value = parse_value(data, off + 2 + i * 12, e)
            if value is not None:
                entries[tag] = value
        ifds.append(entries)
        subs = entries.get(330)
        if isinstance(subs, int):
            subs = [subs]
        for sub in subs or []:
            walk(sub, depth + 1)
        nxt = u32(data, off + 2 + n * 12, e)
        walk(nxt, depth + 1)

    walk(root)
    if not ifds:
        raise ValueError("no readable IFD")

    def score(entries):
        photo = entries.get(262, 0)
        samples = entries.get(277, 0)
        w = entries.get(256, 0)
        h = entries.get(257, 0)
        if not isinstance(w, int):
            w = w[0] if isinstance(w, list) and w else 0
        if not isinstance(h, int):
            h = h[0] if isinstance(h, list) and h else 0
        s = 0
        if photo in (32803, 34892):
            s += 100000
        if samples in (1, 3):
            s += 1000
        s += min(w, 20000) * min(h, 20000) / 1000000.0
        if entries.get(254, 0) & 1:
            s -= 50000
        return s

    ifd = max(ifds, key=score)
    # DNG often stores Make/Model/DNGVersion in IFD0 while the raw CFA lives in a
    # SubIFD. Inherit identity tags from any other IFD when the chosen raw IFD
    # does not carry them.
    identity = {}
    for other in ifds:
        for tag in (271, 272, 50708, 50706):
            if tag not in identity and other.get(tag):
                identity[tag] = other[tag]
    photo = ifd.get(262, 0)
    samples = ifd.get(277, 0)
    w = ifd.get(256, 0)
    h = ifd.get(257, 0)
    for key in ("w", "h"):
        pass
    if isinstance(w, list):
        w = w[0] if w else 0
    if isinstance(h, list):
        h = h[0] if h else 0
    make = str(ifd.get(271, "") or identity.get(271, "") or "")
    model = str(ifd.get(272, "") or identity.get(272, "") or "")
    unique = str(ifd.get(50708, "") or identity.get(50708, "") or "")
    dng_raw = ifd.get(50706, []) or identity.get(50706, [])
    if isinstance(dng_raw, int):
        dng_raw = [dng_raw]
    dng_version = ".".join(str(x) for x in dng_raw) if dng_raw else ""
    cfa = photo == 32803 or (33421 in ifd and 33422 in ifd)
    if cfa:
        kind = "bayer"
    elif photo == 34892:
        kind = "linear"
    else:
        kind = "unknown"
    combined = " ".join((make, model, unique)).lower()
    google = "google" in combined or "pixel" in combined or "nexus" in combined
    if not make and unique.lower().startswith("google"):
        make = "Google"
        if not model:
            model = unique[7:].strip()
    elif not model and unique:
        model = unique
    compression = {
        1: "uncompressed", 7: "lossless-jpeg", 8: "deflate", 9: "vc5",
        34892: "lossy-jpeg", 52546: "jpeg-xl"
    }.get(ifd.get(259, 0), str(ifd.get(259, 0)))
    photometric = {32803: "cfa", 34892: "linear-raw"}.get(photo, str(photo))
    return {
        "file": path,
        "make": make,
        "model": model,
        "unique_model": unique,
        "dng_version": dng_version,
        "photometric": photometric,
        "samples_per_pixel": samples,
        "compression": compression,
        "width": w,
        "height": h,
        "cfa": cfa,
        "kind": kind,
        "google": google,
        "unsupported_hint": compression in ("vc5", "jpeg-xl", "lossy-jpeg"),
    }


for arg in sys.argv[1:]:
    try:
        print(json.dumps(probe(arg), ensure_ascii=False))
    except Exception as exc:
        if os.environ.get("CXO_DNG_DEBUG"):
            traceback.print_exc()
        print(json.dumps({"file": arg, "error": str(exc), "google": False}, ensure_ascii=False))
PY

if ((${#DNG_FILES[@]} == 0)) && ((BATCH_BUILD == 0)); then
  while IFS= read -r -d '' f; do
    DNG_FILES+=("$f")
  done < <(find . -maxdepth 3 -type f -iname '*.dng' \
      -not -path './build/*' -not -path './.git/*' -print0 || true)
fi

REPORT="$REPORT_DIR/detected.jsonl"
: > "$REPORT"
if ((${#DNG_FILES[@]})); then
  log "Detecting ${#DNG_FILES[@]} DNG file(s)"
  python3 "$PROBE_PY" "${DNG_FILES[@]}" > "$REPORT"
else
  log "No DNG file supplied; batch build mode"
fi

SUMMARY="$REPORT_DIR/summary.txt"
python3 - "$REPORT" "$SUMMARY" <<'PY'
import json
import sys

lines = []
with open(sys.argv[1], encoding="utf-8") as fh:
    for line in fh:
        line = line.strip()
        if line:
            lines.append(json.loads(line))
google = [r for r in lines if r.get("google")]
out = []
out.append("DNG files: %d" % len(lines))
out.append("Google DNG files: %d" % len(google))
for r in lines:
    if r.get("error"):
        out.append("  ERROR %s: %s" % (r["file"], r["error"]))
        continue
    out.append("  %s | make=%s model=%s | kind=%s | dng=%s | samples=%s | compression=%s | %sx%s" % (
        r["file"], r.get("make") or "-", r.get("model") or "-", r.get("kind"),
        r.get("dng_version") or "-", r.get("samples_per_pixel"), r.get("compression"),
        r.get("width"), r.get("height")))
with open(sys.argv[2], "w", encoding="utf-8") as fh:
    fh.write("\n".join(out) + "\n")
print("\n".join(out))
PY

BAYER_MODELS=()
LINEAR_MODELS=()
while IFS='|' read -r kind model; do
  [[ -n "$model" ]] || continue
  if [[ "$kind" == "bayer" ]]; then
    BAYER_MODELS+=("$model")
  else
    LINEAR_MODELS+=("$model")
  fi
done < <(python3 - "$REPORT" <<'PY'
import json, sys
seen = set()
with open(sys.argv[1], encoding="utf-8") as fh:
    for line in fh:
        r = json.loads(line)
        if not r.get("google") or r.get("error"):
            continue
        model = (r.get("model") or r.get("unique_model") or "").strip()
        if model and (r.get("kind"), model) not in seen:
            seen.add((r.get("kind"), model))
            print("%s|%s" % (r.get("kind"), model))
PY
)

if ((${#LINEAR_MODELS[@]})); then
  echo "WARNING: Linear DNG detected: ${LINEAR_MODELS[*]}" >&2
  echo "WARNING: The project only accepts profiled Linear DNG when make == Apple." >&2
  if ((EXPERIMENTAL_LINEAR)); then
    python3 - "$DRY_RUN" <<'PY'
import sys

dry_run = sys.argv[1] == "1"
path = "app/src/main/cpp/apple_proraw_bridge.cpp"
with open(path, encoding="utf-8") as fh:
    src = fh.read()
if "cxoGoogleLinear" in src:
    print("Google Linear DNG bridge patch already present.")
    raise SystemExit(0)
old_include = "#include <algorithm>\n"
new_include = "#include <algorithm>\n#include <cctype>\n"
old_gate = '''        std::string model;
        {
            LibRaw metadata;
            metadata.set_progress_handler(progress, &cancellation);
            const int status = metadata.open_file(in.c_str());
            cancellation.Sniff();
            if (status != LIBRAW_SUCCESS) return nullptr;
            const auto &id = metadata.imgdata.idata;
            if (!id.dng_version || std::string(id.make) != "Apple" || id.filters || id.colors != 3)
                return nullptr;
            model = id.model;
        }
'''
new_gate = '''        std::string model;
        std::string cxoGoogleLinearMake;
        {
            LibRaw metadata;
            metadata.set_progress_handler(progress, &cancellation);
            const int status = metadata.open_file(in.c_str());
            cancellation.Sniff();
            if (status != LIBRAW_SUCCESS) return nullptr;
            const auto &id = metadata.imgdata.idata;
            cxoGoogleLinearMake = id.make ? id.make : "";
            const std::string cxoGoogleLinearModel = id.model ? id.model : "";
            auto cxoLower = [](std::string s) {
                for (char &c : s) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
                return s;
            };
            const bool googleLinear =
                cxoLower(cxoGoogleLinearMake).find("google") != std::string::npos ||
                cxoLower(cxoGoogleLinearModel).find("pixel") != std::string::npos;
            if (!id.dng_version || (cxoGoogleLinearMake != "Apple" && !googleLinear) || id.filters || id.colors != 3)
                return nullptr;
            model = id.model;
        }
'''
old_meta = '''            ",\\"rawBps\\":16,\\"colorDomain\\":\\"prophoto_linear_q15\\",\\"make\\":\\"Apple\\",\\"model\\":\\"" +
'''
new_meta = '''            ",\\"rawBps\\":16,\\"colorDomain\\":\\"prophoto_linear_q15\\",\\"make\\":\\"" +
            json(cxoGoogleLinearMake.c_str()) + "\\",\\"model\\":\\"" +
'''
if old_include not in src or old_gate not in src or old_meta not in src:
    raise SystemExit("expected bridge code not found; apply the linear patch manually")
src = src.replace(old_include, new_include, 1)
src = src.replace(old_gate, new_gate, 1)
src = src.replace(old_meta, new_meta, 1)
if dry_run:
    print("DRY-RUN would patch apple_proraw_bridge.cpp for Google Linear DNG.")
else:
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(src)
    print("Patched apple_proraw_bridge.cpp for Google Linear DNG (experimental).")
print("WARNING: profiled Linear DNG color/white balance is not validated for Google bodies.")
PY
  else
    echo "WARNING: Re-run with --experimental-linear to enable an unvalidated Google Linear DNG bridge." >&2
  fi
fi

if [[ -n "$BASE_MODEL" ]]; then
  if ((${#BAYER_MODELS[@]} == 0)); then
    die "--base-model requires at least one detected Bayer Google DNG"
  fi
  python3 - "$REPORT" "$BASE_MODEL" "$DRY_RUN" <<'PY'
import json
import re
import sys

report, base_model, dry_run = sys.argv[1], sys.argv[2], sys.argv[3] == "1"
catalog_paths = [
    "core/local-data/raw-profile/cameras.json",
    "core/local-data/raw-profile/batch-generated/cameras.json",
]
catalogs = []
for item in catalog_paths:
    with open(item, encoding="utf-8") as fh:
        catalogs.append((item, json.load(fh)))
with open(report, encoding="utf-8") as fh:
    rows = [json.loads(line) for line in fh if line.strip()]

base = None
path = None
catalog = None
for item, candidate in catalogs:
    for entry in candidate["cameras"]:
        if any(m.lower() == base_model.lower() for m in entry.get("models", [])):
            base, path, catalog = entry, item, candidate
            break
    if base is not None:
        break
if base is None:
    raise SystemExit("base model not found: " + base_model)

all_entries = [e for _, c in catalogs for e in c["cameras"]]
ids = {e.get("id") for e in all_entries}
body_ids = {e.get("bodyId") for e in all_entries}
known_models = {m.lower() for e in all_entries for m in e.get("models", [])}
next_body = max(body_ids) + 1
added = []

for r in rows:
    if not r.get("google") or r.get("error") or r.get("kind") != "bayer":
        continue
    model = (r.get("model") or r.get("unique_model") or "").strip()
    if not model or model.lower() in known_models:
        continue
    unique = (r.get("unique_model") or "").strip()
    aliases = [model]
    if unique and unique.lower() not in {a.lower() for a in aliases}:
        aliases.append(unique)
    qualified = ("Google " + model).strip()
    if qualified.lower() not in {a.lower() for a in aliases}:
        aliases.append(qualified)
    slug = re.sub(r"[^A-Za-z0-9]+", "-", model).strip("-").lower() or "google-dng"
    new_id = "google-" + slug
    suffix = 2
    while new_id in ids:
        new_id = "google-%s-%d" % (slug, suffix)
        suffix += 1
    entry = {
        "bodyId": next_body,
        "fidelity": base["fidelity"],
        "id": new_id,
        "models": aliases,
        "profileSha256": base.get("profileSha256", ""),
        "whiteBalance": base["whiteBalance"],
        "whiteBalanceSha256": base.get("whiteBalanceSha256", ""),
        "whiteBalanceShape": base.get("whiteBalanceShape", []),
    }
    catalog["cameras"].append(entry)
    ids.add(new_id)
    known_models.update(a.lower() for a in aliases)
    next_body += 1
    added.append((new_id, model, base.get("id")))

if not added:
    print("No new Bayer Google profile entries needed.")
elif dry_run:
    for new_id, model, src in added:
        print("DRY-RUN would add %s for %s from %s" % (new_id, model, src))
else:
    with open(path, "w", encoding="utf-8") as fh:
        json.dump(catalog, fh, indent=2, ensure_ascii=False)
        fh.write("\n")
    for new_id, model, src in added:
        print("Added %s for %s from surrogate %s" % (new_id, model, src))
    print("WARNING: surrogate calibration does not match the Google sensor.")
PY
fi

if ((SKIP_BUILD)); then
  log "Skipping build as requested"
  exit 0
fi

if ((DRY_RUN)); then
  log "Dry run: skipping resource staging and Gradle build"
  exit 0
fi

log "Checking Java and Android SDK"
if ! command -v java >/dev/null 2>&1 && [[ -z "${JAVA_HOME:-}" ]]; then
  die "java not found in PATH and JAVA_HOME is unset. Use Android Studio's JBR terminal."
fi
if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" && ! -f local.properties ]]; then
  die "ANDROID_HOME/ANDROID_SDK_ROOT is unset and local.properties is missing."
fi

log "Staging bundled grain pack"
mkdir -p releases
if [[ ! -f releases/native-grain8-v1.cxograinpack && -f release/native-grain8-v1.cxograinpack ]]; then
  cp release/native-grain8-v1.cxograinpack releases/native-grain8-v1.cxograinpack
fi
[[ -f releases/native-grain8-v1.cxograinpack ]] || die "native-grain8-v1.cxograinpack not found in release/ or releases/"

if [[ ! -f local.properties ]]; then
  SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -n "$SDK_DIR" ]]; then
    SDK_DIR="${SDK_DIR//\\//}"
    printf 'sdk.dir=%s\n' "$SDK_DIR" > local.properties
    log "Wrote local.properties from SDK environment"
  fi
fi

log "Building debug APK"
if [[ -x ./gradlew ]]; then
  ./gradlew :app:assembleDebug
else
  cmd.exe /c gradlew.bat :app:assembleDebug
fi

APK="app/build/outputs/apk/debug/app-debug.apk"
[[ -f "$APK" ]] || die "build finished but $APK is missing"
log "APK: $PROJECT_DIR/$APK"
log "Report: $REPORT_DIR/summary.txt"
