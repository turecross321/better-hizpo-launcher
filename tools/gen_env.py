#!/usr/bin/env python3
"""Bakes the studio the car reflects (launcher/app/src/main/assets/env/studio.bin).

The car's shaders sample this as a cubemap: level 0 is the studio itself, each level after it the
same studio blurred for a rougher surface (GGX, perceptual roughness level/4), at half the size.
It used to be built when the app started, with Filament's own prefilter on the GPU, which took 1.3 s
of the car's start. Run again after changing studio(); the layout is read by CarStageView.loadStudio():
for each of the 5 levels, the 6 faces (+X -X +Y -Y +Z -Z), each size*size texels of 3 half floats (r, g, b).
"""
import numpy as np, pathlib, sys

BASE, LEVELS, SAMPLES = 128, 5, 2048
OUT = pathlib.Path(__file__).resolve().parent.parent / "launcher/app/src/main/assets/env/studio.bin"


def studio(d):
    """Radiance seen in direction d (n, 3), y up. The same studio CarStageView used to draw per texel."""
    dx, dy, dz = d[:, 0], d[:, 1], d[:, 2]
    r = np.zeros(len(d)); g = np.zeros(len(d)); b = np.zeros(len(d))
    up = dy >= 0
    sky = np.power(np.clip(dy, 0, 1), 0.6)
    ur, ug, ub = 0.72 - 0.16 * sky, 0.75 - 0.15 * sky, 0.80 - 0.12 * sky
    # Main overhead softbox
    m = up & (dy > 0.72) & (np.abs(dx) < 0.42) & (np.abs(dz) < 0.62)
    ex = np.minimum(1, (0.42 - np.abs(dx)) / 0.10); ez = np.minimum(1, (0.62 - np.abs(dz)) / 0.12)
    ey = np.minimum(1, (dy - 0.72) / 0.08)
    boost = np.where(m, 3.2 * ex * ez * ey, 0)
    ur, ug, ub = ur + boost * 1.00, ug + boost * 0.99, ub + boost * 0.97
    # Flank strips
    m = up & (dy > 0.14) & (dy < 0.50) & (np.abs(dx) > 0.55)
    ey = np.minimum(1, np.minimum(dy - 0.14, 0.50 - dy) / 0.08); ex = np.minimum(1, (np.abs(dx) - 0.55) / 0.14)
    boost = np.where(m, 2.0 * ex * ey, 0)
    ur, ug, ub = ur + boost * 0.96, ug + boost * 0.98, ub + boost * 1.02
    # Front/rear fill strip near the horizon
    m = up & (dy > 0.06) & (dy < 0.28) & (np.abs(dz) > 0.65)
    ey = np.minimum(1, np.minimum(dy - 0.06, 0.28 - dy) / 0.06); ez = np.minimum(1, (np.abs(dz) - 0.65) / 0.12)
    boost = np.where(m, 1.4 * ez * ey, 0)
    ur, ug, ub = ur + boost, ug + boost, ub + boost * 1.02
    # Floor
    gnd = np.minimum(1, -dy * 2.2)
    fr, fg, fb = 0.52 - 0.36 * gnd, 0.54 - 0.37 * gnd, 0.57 - 0.39 * gnd
    return np.stack([np.where(up, ur, fr), np.where(up, ug, fg), np.where(up, ub, fb)], 1)


def face_dirs(size):
    """Direction through the middle of every texel of the 6 faces, GL cubemap convention."""
    t = (np.arange(size) + 0.5) / size * 2 - 1
    u, v = np.meshgrid(t, t)  # row = v (t), column = u (s)
    one = np.ones_like(u)
    faces = [(one, -v, -u), (-one, -v, u), (u, one, v), (u, -one, -v), (u, -v, one), (-u, -v, -one)]
    out = [np.stack([x, y, z], -1).reshape(-1, 3) for x, y, z in faces]
    return [o / np.linalg.norm(o, axis=1, keepdims=True) for o in out]


def hammersley(n):
    i = np.arange(n, dtype=np.uint32)
    bits = i.copy()
    bits = ((bits << 16) | (bits >> 16)) & 0xFFFFFFFF
    bits = ((bits & 0x55555555) << 1) | ((bits & 0xAAAAAAAA) >> 1)
    bits = ((bits & 0x33333333) << 2) | ((bits & 0xCCCCCCCC) >> 2)
    bits = ((bits & 0x0F0F0F0F) << 4) | ((bits & 0xF0F0F0F0) >> 4)
    bits = ((bits & 0x00FF00FF) << 8) | ((bits & 0xFF00FF00) >> 8)
    return (i + 0.5) / n, bits.astype(np.float64) / 2**32


def prefilter(dirs, alpha):
    """GGX lobe around each direction (view = normal, as for a reflection probe)."""
    xi1, xi2 = hammersley(SAMPLES)
    cos_h = np.sqrt((1 - xi1) / (1 + (alpha * alpha - 1) * xi1))  # N.H
    sin_h = np.sqrt(1 - cos_h ** 2)
    phi = 2 * np.pi * xi2
    hx, hy, hz = sin_h * np.cos(phi), sin_h * np.sin(phi), cos_h
    # L = 2 (V.H) H - V with V = N = z; so L.z = 2 cos^2 - 1
    lx, ly, lz = 2 * cos_h * hx, 2 * cos_h * hy, 2 * cos_h * hz - 1
    keep = lz > 0  # N.L
    lx, ly, lz = lx[keep], ly[keep], lz[keep]
    result = np.zeros((len(dirs), 3))
    for s in range(0, len(dirs), 512):
        n = dirs[s:s + 512]
        up = np.where(np.abs(n[:, 1:2]) < 0.99, [[0, 1, 0]], [[1, 0, 0]])
        tx = np.cross(up, n); tx /= np.linalg.norm(tx, axis=1, keepdims=True)
        ty = np.cross(n, tx)
        L = (tx[:, None, :] * lx[None, :, None] + ty[:, None, :] * ly[None, :, None] + n[:, None, :] * lz[None, :, None])
        rad = studio(L.reshape(-1, 3)).reshape(len(n), len(lx), 3)
        w = lz[None, :, None]
        result[s:s + 512] = (rad * w).sum(1) / w.sum()
    return result


def main():
    out = bytearray()
    for level in range(LEVELS):
        size = BASE >> level
        for dirs in face_dirs(size):
            rgb = studio(dirs) if level == 0 else prefilter(dirs, (level / (LEVELS - 1)) ** 2)
            out += rgb.astype("<f2").tobytes()
        print("level", level, size, file=sys.stderr)
    OUT.write_bytes(bytes(out))
    print(OUT, len(out), "bytes")


main()
