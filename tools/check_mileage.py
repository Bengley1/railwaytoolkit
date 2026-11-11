#!/usr/bin/env python3
"""Measure the app's chainage against the track model's mileage posts."""

import math
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")
M_PER_MILE = 1609.344
NEAR_M = 300.0


def read_dbf(path):
    with open(path, "rb") as f:
        data = f.read()
    nrec, hlen, rlen = struct.unpack_from("<IHH", data, 4)
    fields, off = [], 32
    while off + 32 <= hlen and data[off] != 0x0D:
        fields.append((data[off:off + 11].split(b"\x00")[0].decode("latin-1").strip(),
                       chr(data[off + 11]), data[off + 16]))
        off += 32
    rows = []
    for i in range(nrec):
        base = hlen + i * rlen
        if base + rlen > len(data):
            break
        row, pos = {}, base + 1
        for (name, ftype, flen) in fields:
            text = data[pos:pos + flen].decode("latin-1").strip()
            pos += flen
            if ftype in "NF":
                try:
                    row[name] = float(text) if text else None
                except ValueError:
                    row[name] = None
            else:
                row[name] = text
        rows.append(row)
    return rows


def iter_points(path):
    with open(path, "rb") as f:
        data = f.read()
    off = 100
    n = len(data)
    while off + 8 <= n:
        _num, clen = struct.unpack_from(">ii", data, off)
        off += 8
        content = data[off:off + clen * 2]
        off += clen * 2
        if len(content) < 4:
            continue
        if struct.unpack_from("<i", content, 0)[0] in (1, 11, 21):
            yield struct.unpack_from("<2d", content, 4)
        else:
            yield None


def load_posts(src):
    rows = read_dbf(os.path.join(src, "NWR_Waymarks.dbf"))
    posts = {}
    i = 0
    for pt in iter_points(os.path.join(src, "NWR_Waymarks.shp")):
        if pt is None:
            continue
        row = rows[i] if i < len(rows) else None
        i += 1
        if not row:
            continue
        elr = (row.get("ELR") or "").strip()
        if not elr or row.get("VALUE") is None or (row.get("UNIT") or "").strip() != "M":
            continue
        posts.setdefault(elr, []).append((pt[0], pt[1], float(row["VALUE"])))
    return posts


def load_app_lines():
    lines = []
    with open(os.path.join(ASSETS, "linedata_gb.txt"), "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line.startswith("PLINE"):
                parts = line.split()
                lines.append([parts[1].split("_")[0], float(parts[2]), float(parts[3]), []])
            elif line and not line.startswith("#") and "," in line and lines:
                try:
                    x, y = line.split(",")[:2]
                    lines[-1][3].append((float(x), float(y)))
                except ValueError:
                    pass
    return lines


def prepare(lines):
    by_elr = {}
    for (elr, start, end, pts) in lines:
        if len(pts) < 2:
            continue
        along = [0.0]
        for i in range(1, len(pts)):
            along.append(along[-1] + math.hypot(pts[i][0] - pts[i - 1][0],
                                                pts[i][1] - pts[i - 1][1]))
        by_elr.setdefault(elr, []).append({
            "start": start, "end": end, "desc": end < start, "pts": pts, "along": along,
            "length": along[-1],
            "x0": min(p[0] for p in pts), "x1": max(p[0] for p in pts),
            "y0": min(p[1] for p in pts), "y1": max(p[1] for p in pts)})
    return by_elr


def best_fit(candidates, px, py):
    best = None
    for c in candidates:
        if px < c["x0"] - NEAR_M or px > c["x1"] + NEAR_M:
            continue
        if py < c["y0"] - NEAR_M or py > c["y1"] + NEAR_M:
            continue
        pts, along = c["pts"], c["along"]
        for i in range(len(pts) - 1):
            ax, ay = pts[i]
            bx, by = pts[i + 1]
            dx, dy = bx - ax, by - ay
            seg2 = dx * dx + dy * dy
            if seg2 <= 0:
                continue
            t = ((px - ax) * dx + (py - ay) * dy) / seg2
            t = 0.0 if t < 0 else (1.0 if t > 1 else t)
            cx, cy = ax + t * dx, ay + t * dy
            d = math.hypot(px - cx, py - cy)
            if best is not None and d >= best[0]:
                continue
            # exactly how Locator places a position: the fraction along the line, scaled
            # onto the mileage the line declares at its ends
            walked = along[i] + t * math.sqrt(seg2)
            miles = c["start"] + walked / c["length"] * (c["end"] - c["start"])
            best = (d, miles)
    return best


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else os.getcwd()
    worst_n = int(sys.argv[sys.argv.index("--worst") + 1]) if "--worst" in sys.argv else 10
    posts = load_posts(src)
    lines = load_app_lines()
    by_elr = prepare(lines)
    print("app lines: %d in %d ELRs   mileage posts: %d in %d ELRs"
          % (len(lines), len(by_elr), sum(len(v) for v in posts.values()), len(posts)))
    errors = []
    unmatched = 0
    for elr, plist in posts.items():
        candidates = by_elr.get(elr)
        if not candidates:
            unmatched += len(plist)
            continue
        for (px, py, value) in plist:
            fit = best_fit(candidates, px, py)
            if fit is None or fit[0] > NEAR_M:
                unmatched += 1
                continue
            errors.append((abs((fit[1] - value) * M_PER_MILE), elr, fit[1], value))
    if not errors:
        print("no posts matched")
        return
    errors.sort()
    mags = sorted(e[0] for e in errors)

    def pct(p):
        return mags[min(len(mags) - 1, int(len(mags) * p))]

    def within(m):
        return 100.0 * sum(1 for v in mags if v <= m) / len(mags)

    print("posts measured: %d   not matched: %d" % (len(errors), unmatched))
    print("chainage error: median %.1f m   p75 %.1f m   p90 %.1f m   p99 %.1f m   worst %.1f m"
          % (pct(0.50), pct(0.75), pct(0.90), pct(0.99), mags[-1]))
    print("within 10 m: %.0f%%   25 m: %.0f%%   50 m: %.0f%%   100 m: %.0f%%"
          % (within(10), within(25), within(50), within(100)))
    print("")
    print("worst (claimed mileage against the post):")
    for (err, elr, claimed, value) in errors[-worst_n:][::-1]:
        print("  %-4s  %9.4f claimed  %9.4f posted   %6.1f m out" % (elr, claimed, value, err))


if __name__ == "__main__":
    main()