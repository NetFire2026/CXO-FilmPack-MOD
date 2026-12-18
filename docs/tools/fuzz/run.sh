#!/usr/bin/env bash
# Smoke-runs every built harness against the committed seed corpus. Intended
# for CI: each run is time-bounded; any crash (ASan report or libFuzzer
# finding) fails the job and leaves the reproducer input in crashes/ for
# attachment as an artifact.
#
# Usage: FUZZ_TIME=30 bash run.sh
set -u

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/build"
CRASHES="$HERE/crashes"
mkdir -p "$CRASHES"
TIME="${FUZZ_TIME:-30}"
status=0

for target in fuzz_cmm fuzz_resample fuzz_film fuzz_jpeg; do
    binary="$OUT/$target"
    if [ ! -x "$binary" ]; then
        echo "!! $target not built; skipping"
        continue
    fi
    echo "== $target (max_total_time=${TIME}s) =="
    "$binary" "$HERE/seeds/${target#fuzz_}" \
        -max_total_time="$TIME" -max_len=65536 -rss_limit_mb=2560 \
        -timeout=10 -artifact_prefix="$CRASHES/$target-" \
        -print_final_stats=1 || status=1
done

if [ "$status" -ne 0 ]; then
    echo "!! fuzzer crash detected; reproducers in $CRASHES/"
fi
exit "$status"
