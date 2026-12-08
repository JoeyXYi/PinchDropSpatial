#!/usr/bin/env bash
set -euo pipefail

# PinchDrop scene conversion, tested with PlayCanvas splat-transform 3.12.0.
# Use 600000 for the default PICO budget and 450000 if the scene needs more GPU headroom.
if [[ $# -lt 2 || $# -gt 3 ]]; then
    printf 'Usage: %s input.ply new-output-directory [point-cap]\n' "$0" >&2
    exit 2
fi

source_ply="$1"
output_dir="$2"
point_cap="${3:-600000}"
if [[ ! -f "$source_ply" || "$source_ply" != *.ply || ! "$point_cap" =~ ^[1-9][0-9]*$ ]]; then
    printf 'Provide an existing .ply and a positive integer point cap.\n' >&2
    exit 2
fi
if [[ -e "$output_dir" || -L "$output_dir" ]]; then
    printf 'Choose a new output directory: %s\n' "$output_dir" >&2
    exit 2
fi

tool="${SPLAT_TRANSFORM:-splat-transform}"
project_root="$(cd "$(dirname "$0")/.." && pwd)"
output_parent="$(dirname "$output_dir")"
mkdir -p -- "$output_parent"
scratch="$(mktemp -d "$output_parent/.pinchdrop-scene.XXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
mkdir "$scratch/scene"

"$tool" --gpu cpu --quiet "$source_ply" --filter-nan --filter-value opacity,gte,0.004 \
    --decimate-adaptive "$point_cap" "$scratch/reduced.ply"
"$tool" --gpu cpu --quiet --sog-version 2 "$scratch/reduced.ply" "$scratch/scene/world.sog"
python3 "$project_root/tools/build-reveal-targets.py" "$scratch/scene/world.sog"

python3 - "$scratch/scene" "$output_dir" "$point_cap" <<'PY'
import json
from pathlib import Path
import sys
import zipfile

source, output = map(Path, sys.argv[1:3])
with zipfile.ZipFile(source / "world.sog") as archive:
    meta = json.loads(archive.read("meta.json"))
if meta["version"] != 2 or not 0 < meta["count"] <= int(sys.argv[3]):
    sys.exit("The SOG does not meet the requested version and point cap.")
if output.exists() or output.is_symlink():
    sys.exit(f"Output directory already exists: {output}")
source.rename(output)
print(f"{output}: SOG v2, {meta['count']:,} points; matching reveal.pdr")
PY
