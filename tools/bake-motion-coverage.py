#!/usr/bin/env python3
"""Re-encode excess peak opacity from a PlayCanvas adaptive merge as a bounded projected-area gain.

Input is the binary PLY emitted by splat-transform 3.12.0 --decimate-adaptive.
Apply once, before writing SOG v2. No third-party Python modules are required.
"""
import argparse
from array import array
from math import isfinite, log
from pathlib import Path
import sys


def compensate(source: Path, target: Path, radius: float, exponent: float):
    if source.resolve() == target.resolve():
        raise ValueError('Use a distinct destination for the compensated PLY')
    if not (1 <= radius <= 1.15 and 0.5 <= exponent <= 1):
        raise ValueError('Unsupported covariance adjustment')
    with source.open('rb') as incoming:
        header = bytearray()
        names = []
        count = 0
        for line in incoming:
            header.extend(line)
            fields = line.strip().split()
            if fields[:2] == [b'element', b'vertex']:
                count = int(fields[2])
            elif fields[:1] == [b'property']:
                if fields[1] != b'float':
                    raise ValueError('Expected float32 vertex fields')
                names.append(fields[2].decode('ascii'))
            elif fields == [b'end_header']:
                break
        if b'format binary_little_endian 1.0\n' not in header or count < 1:
            raise ValueError('Expected binary little-endian PLY')
        data = array('f')
        data.fromfile(incoming, count * len(names))
        if incoming.read(1):
            raise ValueError('Additional unsupported PLY elements')
    if sys.byteorder != 'little':
        data.byteswap()
    peak_index = names.index('opacity_linear')
    scales = [names.index(f'scale_{axis}') for axis in range(3)]
    changed = 0
    for offset in range(0, len(data), len(names)):
        index = offset + peak_index
        peak = data[index]
        if not isfinite(peak) or peak < 0:
            raise ValueError('Invalid linear opacity')
        # A two-dimensional Gaussian contributes integrated mass proportional to
        # the product of its projected radii. Match excess mass with a bounded
        # radius gain. PlayCanvas caps over-unity contribution at 1.5625.
        delta = exponent * log(min(1.5625, max(1.0, peak))) + log(radius)
        for column in scales:
            data[offset + column] += delta
        if peak > 1:
            data[index] = 1
            changed += 1
    if sys.byteorder != 'little':
        data.byteswap()
    with target.open('wb') as outgoing:
        outgoing.write(header)
        data.tofile(outgoing)
    print(f'{count} splats, {changed} over-unity peaks, radius multiplier {radius:g}, exponent {exponent:g}')

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('target', type=Path)
    parser.add_argument('--radius', type=float, default=1.0)
    parser.add_argument('--exponent', type=float, default=.75)
    args=parser.parse_args()
    compensate(args.source, args.target, args.radius, args.exponent)
