#!/usr/bin/env bash
set -euo pipefail

# Tested with PlayCanvas splat-transform 3.12.0 (5d5be2b), using the CPU backend.
# Set SPLAT_TRANSFORM to its executable path when it is not on PATH. Pass scene IDs to override the defaults.
tool="${SPLAT_TRANSFORM:-splat-transform}"
project="$(cd "$(dirname "$0")/.." && pwd)"
assets="$project/app/src/main/assets/scenes"
scratch="$(mktemp -d "${TMPDIR:-/tmp}/pinchdrop-motion.XXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT

if [[ $# -eq 0 ]]; then
    set -- 02-waterfall 10-snow 11-lake
fi

"$tool" --version
for scene in "$@"; do
    source="$assets/$scene/world.sog"
    intermediate="$scratch/$scene.ply"
    output="$assets/$scene/motion.sog"
    before="$(shasum -a 256 "$source")"
    "$tool" --gpu cpu --quiet "$source" --decimate-adaptive 95000 "$intermediate"
    python3 "$project/tools/bake-motion-coverage.py" "$intermediate" "$scratch/$scene-covered.ply" --exponent 0.75
    "$tool" --gpu cpu --quiet --sog-version 2 "$scratch/$scene-covered.ply" "$scratch/$scene.sog"
    after="$(shasum -a 256 "$source")"
    [[ "$before" == "$after" ]]
    mv -- "$scratch/$scene.sog" "$output"
    printf '%s: generated motion.sog from unchanged world.sog\n' "$scene"
done
