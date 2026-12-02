#!/usr/bin/env python3
"""Sample actual Gaussian centers and colors for the native reveal effect.

Requires Python 3 and libwebp's dwebp. Run from any directory. Pass one or more
SOG v2 files to generate neighboring reveal.pdr files for replacement scenes.
"""

import argparse
import json
import math
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import zipfile


SH_DC = 0.28209479177387814
POINT_LIMIT = 1_120
MAX_SOURCE_SAMPLES = 85_000


def decode_webp(archive, filename, temp):
    source = temp / "plane.webp"
    source.write_bytes(archive.read(filename))
    pam = subprocess.run(
        ["dwebp", "-quiet", "-pam", str(source), "-o", "-"],
        check=True, stdout=subprocess.PIPE,
    ).stdout
    header, pixels = pam.split(b"ENDHDR\n", 1)
    lines = header.decode("ascii").splitlines()
    if lines[0] != "P7":
        raise ValueError("dwebp did not return a PAM image")
    fields = dict(line.split(maxsplit=1) for line in lines[1:] if not line.startswith("#"))
    width, height, channels = (int(fields[key]) for key in ("WIDTH", "HEIGHT", "DEPTH"))
    if width <= 0 or height <= 0 or channels not in (3, 4) or len(pixels) != width * height * channels:
        raise ValueError("Invalid SOG WebP plane")
    return pixels, width, height, channels


def quantile(values, fraction):
    ordered = sorted(values)
    return ordered[round((len(ordered) - 1) * fraction)]


def read_points(path):
    with zipfile.ZipFile(path) as archive, tempfile.TemporaryDirectory(prefix="pinchdrop-sog-") as folder:
        data = json.loads(archive.read("meta.json"))
        if data["version"] != 2 or data["count"] <= 0:
            raise ValueError(f"Unsupported SOG metadata: {path}")
        temp = Path(folder)
        (lo, width, height, lo_channels), (hi, hi_width, hi_height, hi_channels) = (
            decode_webp(archive, filename, temp) for filename in data["means"]["files"]
        )
        colors, color_width, color_height, color_channels = decode_webp(archive, data["sh0"]["files"][0], temp)
        if ((width, height) != (hi_width, hi_height) or (width, height) != (color_width, color_height)
                or width * height < data["count"]):
            raise ValueError("SOG position and color plane dimensions differ")

    mins = data["means"]["mins"]
    ranges = [(maximum - minimum) / 65535 for minimum, maximum in zip(mins, data["means"]["maxs"])]
    color_lookup = tuple(round(255 * min(1, max(0, 0.5 + value * SH_DC))) for value in data["sh0"]["codebook"])
    stride = max(1, (data["count"] + MAX_SOURCE_SAMPLES - 1) // MAX_SOURCE_SAMPLES)
    result = []
    for index in range(0, data["count"], stride):
        color_offset = index * color_channels
        opacity = colors[color_offset + 3] if color_channels == 4 else 255
        if opacity < 82:
            continue
        position = []
        for axis in range(3):
            low, high = lo[index * lo_channels + axis], hi[index * hi_channels + axis]
            packed = mins[axis] + ranges[axis] * (low | high << 8)
            position.append(math.copysign(math.expm1(abs(packed)), packed))
        x, y, z = position
        if z < 0.32 or not all(map(math.isfinite, position)) or abs(x) > 1.6 * z or abs(y) > 1.6 * z:
            continue
        sr, sg, sb = (color_lookup[colors[color_offset + channel]] for channel in range(3))
        result.append((x, y, z, (sr << 16) | (sg << 8) | sb, opacity, index))
    return result


def sample(points):
    if len(points) < 16:
        raise ValueError("The splat has too few visible points for the reveal")
    max_depth = min(28, quantile((point[2] for point in points), 0.985))
    visible = [point for point in points if point[2] <= max_depth]
    if not visible:
        raise ValueError("The model has no usable points within the supported reveal depth")
    far_limits = [quantile((point[2] for point in visible), rank) for rank in (0.32, 0.68)]
    x_angles = [x / z for x, _, z, _, _, _ in visible]
    y_angles = [y / z for _, y, z, _, _, _ in visible]
    left, right = (quantile(x_angles, rank) for rank in (0.012, 0.988))
    top, bottom = (quantile(y_angles, rank) for rank in (0.012, 0.988))
    x_scale = 32 / max(right - left, 0.01)
    y_scale = 27 / max(bottom - top, 0.01)

    # Reserve separately populated angular cells at near, middle and far depths.
    # This keeps the handoff perceptibly 3D even when a dense foreground dominates the model.
    best = {}
    for point in visible:
        x, y, z, _, opacity, index = point
        u = int((x / z - left) * x_scale)
        v = int((y / z - top) * y_scale)
        if not (0 <= u < 32 and 0 <= v < 27):
            continue
        depth = int(z >= far_limits[0]) + int(z >= far_limits[1])
        key = (u, v, depth)
        shuffle = ((index * 2_654_435_761) & 0xFFFFFFFF) / 0xFFFFFFFF
        score = opacity + 56 * shuffle
        if key not in best or score > best[key][0]:
            best[key] = (score, point)

    by_depth = []
    for depth in range(3):
        values = [point for (_, _, band), (_, point) in best.items() if band == depth]
        # Scramble selection rather than clipping any one part of the photographed frame.
        values.sort(key=lambda point: (point[-1] * 2_246_822_519) & 0xFFFFFFFF)
        by_depth.append(values)
    layer_limit = POINT_LIMIT // len(by_depth)
    selected = [point for band in by_depth for point in band[:layer_limit]]
    if len(selected) < POINT_LIMIT:
        leftovers = [point for band in by_depth for point in band[layer_limit:]]
        selected.extend(leftovers[:POINT_LIMIT - len(selected)])
    return selected


def generate(path):
    selected = sample(read_points(path))
    output = path.with_name("reveal.pdr")
    with output.open("wb") as out:
        out.write(struct.pack("<4sI", b"PDR1", len(selected)))
        for x, y, z, rgb, _, _ in selected:
            out.write(struct.pack("<3fI", x, y, z, rgb))
    distances = [point[2] for point in selected]
    print(f"{path.parent.name}: {len(selected)} points, depth {min(distances):.2f}–{max(distances):.2f} m")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sog", nargs="*", type=Path)
    options = parser.parse_args()
    if shutil.which("dwebp") is None:
        parser.error("dwebp from libwebp must be installed")
    project = Path(__file__).resolve().parents[1]
    for path in options.sog or sorted((project / "app/src/main/assets/scenes").glob("*/world.sog")):
        generate(path)


if __name__ == "__main__":
    main()
