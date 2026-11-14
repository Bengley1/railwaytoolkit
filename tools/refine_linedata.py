#!/usr/bin/env python3
"""Refine the shipped line data in place, without moving anything.

The app interpolates chainage by fraction of a part's length, so changing a part's geometry
changes where its mileage falls. A part rebuilt along a different corridor moved places by
kilometres. This does the opposite: it keeps every part's polyline, its endpoints and its
mileage range, and only adds points that lie within a few metres of the line already there,
pulled onto the detailed track model so curves follow the track instead of a chord.

Because the corridor is a few metres, the length changes by centimetres, and a part whose length
would change by more than a small budget is left exactly as it was - so no place can move more
than half that budget along the line.

Usage:
    python refine_linedata.py [--corridor 8] [--budget 30] [--dry-run]
"""

import io
import math
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")

CORRIDOR_M = 8.0        # how far a refined point may sit from the line that ships
BUDGET_M = 30.0         # and how much a part's own length may change
BUDGET_FRACTION = 0.005
SAMPLE_M = 10.0         # spacing of the points considered along each chord
MIN_ADD_M = 4.0         # do not add a point closer than this to the previous one


def read_varint(data, p):
    result, shift = 0, 0
    while True:
        b = data[p]
        p += 1
        result |= (b & 0x7F) << shift
        if not b & 0x80:
            return result, p
        shift += 7


def load_detail(path):
    """Every detailed track, as lists of points in the app's grid."""
    data = io.open(path, "rb").read()
    p = 8
    units, ox, oy = struct.unpack_from("<iii", data, p)
    p += 12
    (count,) = struct.unpack_from("<i", data, p)
    p += 4
    p += count * 16
    offsets = struct.unpack_from("<%di" % count, data, p)
    p += count * 4
    (blob_bytes,) = struct.unpack_from("<i", data, p)
    p += 4
    blob = p
    inv = 1.0 / units if units else 1.0
    tracks = []
    for i in range(count):
        q = blob + offsets[i]
        (n,) = struct.unpack_from("<i", data, q)
        q += 4
        x, y = struct.unpack_from("<ii", data, q)
        q += 8
        xs = [ox + x * inv]
        ys = [oy + y * inv]
        for _ in range(1, n):
            vx, q = read_varint(data, q)
            vy, q = read_varint(data, q)
            x += (vx >> 1) ^ -(vx & 1)
            y += (vy >> 1) ^ -(vy & 1)
            xs.append(ox + x * inv)
            ys.append(oy + y * inv)
        tracks.append((xs, ys))
    return tracks


def build_grid(tracks, cell=60.0):
    grid = {}
    for ti, (xs, ys) in enumerate(tracks):
        for k in range(len(xs)):
            grid.setdefault((round(xs[k] / cell), round(ys[k] / cell)), []).append(
                (xs[k], ys[k], ti))
    return grid, cell


def nearest(grid, cell, x, y, corridor):
    best, best_track = None, -1
    cx, cy = round(x / cell), round(y / cell)
    for dx in (-1, 0, 1):
        for dy in (-1, 0, 1):
            for (u, v, ti) in grid.get((cx + dx, cy + dy), ()):
                d = math.hypot(u - x, v - y)
                if d <= corridor and (best is None or d < best[0]):
                    best, best_track = (u, v, d), ti
    return (best[0], best[1], best[2], best_track) if best else None


def length(pts):
    return sum(math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1])
               for i in range(1, len(pts)))


def refine_part(pts, grid, cell, corridor):
    """The part's own line, with intermediate points pulled onto the detailed track."""
    out = [pts[0]]
    for i in range(1, len(pts)):
        ax, ay = pts[i - 1]
        bx, by = pts[i]
        seg = math.hypot(bx - ax, by - ay)
        n = int(seg // SAMPLE_M)
        track = -1
        for k in range(1, n + 1):
            t = k / (n + 1)
            sx, sy = ax + (bx - ax) * t, ay + (by - ay) * t
            hit = nearest(grid, cell, sx, sy, corridor)
            if hit is None:
                px, py = sx, sy
            else:
                u, v, d, ti = hit
                # stay with the track already chosen: hopping between two parallel roads is
                # what made an earlier attempt draw a sawtooth
                if track >= 0 and ti != track and d > corridor * 0.5:
                    px, py = sx, sy
                else:
                    px, py = u, v
                    track = ti
            if math.hypot(px - out[-1][0], py - out[-1][1]) >= MIN_ADD_M:
                out.append((px, py))
        out.append((bx, by))
    return out


def main():
    corridor = CORRIDOR_M
    budget = BUDGET_M
    dry = "--dry-run" in sys.argv
    if "--corridor" in sys.argv:
        corridor = float(sys.argv[sys.argv.index("--corridor") + 1])
    if "--budget" in sys.argv:
        budget = float(sys.argv[sys.argv.index("--budget") + 1])

    src = os.path.join(ASSETS, "linedata_gb.txt")
    tracks = load_detail(os.path.join(ASSETS, "trackdetail_gb.bin"))
    grid, cell = build_grid(tracks)
    print("detail tracks %d" % len(tracks))

    out, cur, stats = [], None, {"parts": 0, "refined": 0, "kept": 0, "added": 0}
    for line in io.open(src, encoding="latin-1"):
        line = line.rstrip("\n")
        if line.startswith("PLINE") or line.startswith("#") or not line:
            if line.startswith("PLINE"):
                stats["parts"] += 1
            out.append(line)
            cur = None
            continue
        try:
            x, y = [float(v) for v in line.split(",")]
        except ValueError:
            out.append(line)
            continue
        if out and out[-1].startswith("PLINE"):
            cur = {"head": out[-1], "pts": [(x, y)], "at": len(out) - 1}
            out.append(line)
            continue
        if cur is not None:
            cur["pts"].append((x, y))
            out.append(line)
            continue
        out.append(line)

    # second pass: refine part by part, rewriting their point runs
    text = "\n".join(out)
    lines = text.split("\n")
    result = []
    i = 0
    while i < len(lines):
        ln = lines[i]
        if not ln.startswith("PLINE"):
            result.append(ln)
            i += 1
            continue
        result.append(ln)
        i += 1
        pts = []
        while i < len(lines) and lines[i] and not lines[i].startswith("PLINE"):
            try:
                x, y = [float(v) for v in lines[i].split(",")]
            except ValueError:
                break
            pts.append((x, y))
            i += 1
        if len(pts) < 2:
            result.extend("%.1f,%.1f" % p for p in pts)
            continue
        old_len = length(pts)
        refined = refine_part(pts, grid, cell, corridor)
        new_len = length(refined)
        change = new_len - old_len
        allowed = min(budget, max(5.0, old_len * BUDGET_FRACTION))
        if abs(change) > allowed or len(refined) <= len(pts):
            stats["kept"] += 1
            result.extend("%.1f,%.1f" % p for p in pts)
        else:
            stats["refined"] += 1
            stats["added"] += len(refined) - len(pts)
            result.extend("%.1f,%.1f" % p for p in refined)

    print("parts %d: refined %d, kept %d, points added %d"
          % (stats["parts"], stats["refined"], stats["kept"], stats["added"]))
    if dry:
        return
    dst = src
    with io.open(dst, "w", encoding="latin-1", newline="\n") as f:
        f.write("\n".join(result) + "\n")
    print("wrote %s: %d lines, %.2f MB"
          % (dst, len(result), os.path.getsize(dst) / 1048576))


if __name__ == "__main__":
    main()
