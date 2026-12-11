#!/usr/bin/env python3
"""Fit the optional `originalCurve` / `filmCurve` field of a camera fidelity profile.

The RAW tail applies a luminance-only tone stage after the film renderer, in the
*encoded* working domain. A single lift exponent (`originalLiftGamma`) can open the
range but cannot hold a toe and a shoulder at once, which is why a film change used
to need a hand-tuned gamma. This tool measures the response instead: give it the
image the pipeline produces today (source) and the reference it should match
(target), and it emits monotone knots the stage consumes directly.

The fit is a quantile transfer, y(x) = Q_target(CDF_source(x)), the classic
histogram-specification mapping. It only depends on the tonal *distribution* of the
two pictures, so it survives small framing, crop and scaling differences that would
destroy a pointwise fit. Both images must still be the same photograph at the same
exposure: two renders of one RAW, or one export run through two engines.

Usage:
  python tools/fit-luma-curve.py --source current.jpg --target reference.jpg
  python tools/fit-luma-curve.py --source a.jpg --target b.jpg --field filmCurve --out curve.json
  python tools/fit-luma-curve.py --source a.jpg --target b.jpg --apply local-data/raw-profile/x-fidelity.json
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
from PIL import Image

DEFAULT_KNOTS = [0.0, 0.01, 0.03, 0.06, 0.1, 0.16, 0.24, 0.34, 0.45, 0.56,
                 0.67, 0.78, 0.88, 0.95, 1.0]


def load_luma(path: Path, longest: int) -> np.ndarray:
    image = Image.open(path).convert("RGB")
    if longest and max(image.size) > longest:
        scale = longest / max(image.size)
        image = image.resize((max(1, round(image.width * scale)), max(1, round(image.height * scale))),
                             Image.LANCZOS)
    array = np.asarray(image, dtype=np.float32) / 255.0
    # Encoded Rec.709 luminance: the same gamma-encoded domain the tone stage sees.
    return array[..., 0] * 0.2126 + array[..., 1] * 0.7152 + array[..., 2] * 0.0722


def quantile_transfer(source: np.ndarray, target: np.ndarray, positions: int = 4096) -> tuple[np.ndarray, np.ndarray]:
    ranks = np.linspace(0.0, 1.0, positions)
    source_quantiles = np.quantile(source.ravel(), ranks)
    target_quantiles = np.quantile(target.ravel(), ranks)
    # Quantiles can repeat on flat regions; keep them strictly increasing for interp.
    for i in range(1, len(source_quantiles)):
        if source_quantiles[i] <= source_quantiles[i - 1]:
            source_quantiles[i] = source_quantiles[i - 1] + 1e-7
    return source_quantiles, target_quantiles


def sample_knots(source_quantiles: np.ndarray, target_quantiles: np.ndarray, knots: list[float]) -> list[list[float]]:
    points = [[0.0, 0.0]]
    for knot in knots[1:-1]:
        points.append([knot, float(np.interp(knot, source_quantiles, target_quantiles))])
    points.append([1.0, 1.0])
    rounded = [[round(x, 5), round(y, 5)] for x, y in points]
    for i in range(1, len(rounded)):
        rounded[i][0] = max(rounded[i][0], round(rounded[i - 1][0] + 0.0001, 5))
        rounded[i][1] = max(rounded[i][1], rounded[i - 1][1])
    rounded[-1][0] = 1.0
    rounded[-1][1] = 1.0
    return rounded


def report(source: np.ndarray, target: np.ndarray, points: list[list[float]]) -> None:
    xs = np.array([p[0] for p in points])
    ys = np.array([p[1] for p in points])
    mapped = np.interp(source, xs, ys)
    print("\npercentile   source   target   fitted")
    for percentile in (5, 25, 50, 75, 95):
        values = [float(np.percentile(v, percentile)) for v in (source, target, mapped)]
        print(f"  p{percentile:<10d} {values[0]:7.4f} {values[1]:8.4f} {values[2]:8.4f}")
    drift = [abs(float(np.percentile(mapped, q)) - float(np.percentile(target, q)))
             for q in (5, 25, 50, 75, 95)]
    worst = max(drift)
    print(f"\nmax percentile drift after the curve = {worst:.4f} (encoded 0..1)")
    if worst > 0.02:
        print("warning: the tonal distributions differ too much; check that both images show the "
              "same frame at the same exposure", file=sys.stderr)


def fit(source: np.ndarray, target: np.ndarray, knots: list[float]) -> list[list[float]]:
    source_quantiles, target_quantiles = quantile_transfer(source, target)
    return sample_knots(source_quantiles, target_quantiles, knots)


def self_test(source: np.ndarray, knots: list[float], exponent: float = 1.8) -> int:
    """Feed the fitter a known transfer and check it comes back: no images needed."""
    target = np.power(source, exponent)
    points = fit(source, target, knots)
    xs = np.array([p[0] for p in points])
    ys = np.array([p[1] for p in points])
    expected = np.power(xs, exponent)
    worst = float(np.max(np.abs(ys - expected)))
    print("knot    fitted   expected")
    for x, y, e in zip(xs, ys, expected):
        print(f"{x:5.2f}  {y:8.4f} {e:10.4f}")
    print(f"\nmax deviation from x^{exponent} = {worst:.4f}")
    return 0 if worst < 0.02 else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--source", required=True, type=Path, help="image the pipeline produces today")
    parser.add_argument("--target", type=Path, help="reference image it must match (not needed for --self-test)")
    parser.add_argument("--field", default="originalCurve", choices=["originalCurve", "filmCurve"])
    parser.add_argument("--knots", default=",".join(str(k) for k in DEFAULT_KNOTS),
                        help="comma separated knot positions in 0..1")
    parser.add_argument("--longest", default=2048, type=int, help="downscale longest edge before fitting")
    parser.add_argument("--out", type=Path, help="write the JSON fragment here")
    parser.add_argument("--apply", type=Path, help="merge the field into an existing fidelity JSON")
    parser.add_argument("--self-test", action="store_true",
                        help="fit a known x^1.8 transfer of --source and verify recovery")
    args = parser.parse_args()

    knots = [float(k) for k in args.knots.split(",")]
    source = load_luma(args.source, args.longest)
    if args.self_test:
        return self_test(source, knots)
    target = load_luma(args.target, args.longest)
    if source.std() < 0.01 or target.std() < 0.01:
        print("one of the images is almost flat; nothing to fit", file=sys.stderr)
        return 3

    points = fit(source, target, knots)
    report(source, target, points)

    fragment = {args.field: {"points": points}}
    text = json.dumps(fragment, indent=2)
    print("\n" + text)
    if args.out:
        args.out.write_text(text + "\n", encoding="utf-8")
        print(f"\nwrote {args.out}")
    if args.apply:
        profile = json.loads(args.apply.read_text(encoding="utf-8"))
        profile[args.field] = {"points": points}
        args.apply.write_text(json.dumps(profile, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"merged {args.field} into {args.apply}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
