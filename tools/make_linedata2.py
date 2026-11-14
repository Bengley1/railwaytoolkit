#!/usr/bin/env python3
"""Build the app's line data from Network Rail's track model, as a path through it.

The app wants one polyline per ELR - a single continuous road from one end of the ELR to the
other, carrying the mileage its stations and junctions are anchored to.

The model has 49,731 short segments, each with an ELR, a TRACK_ID and a mileage span. Neither
a mileage walk nor a TRACK_ID grouping can rebuild a route from them: several segments share a
mileage span (Up, Down, loop, siding), and the TRACK_ID changes as a route passes through
pointwork. What does hold is *connectivity*: segments meet end to end, and NWR_TrackNodes marks
exactly those meeting points.

So the segments are treated as a graph. Endpoints that coincide (within a couple of metres) are
one node; each segment is an edge between two nodes, carrying its length, its mileage span and
its track id. For each ELR, a path is found from the node at one end of the ELR to the node at
the other, costing length plus a penalty for leaving the running lines and for mileage that
runs backwards. That path is the ELR's line.

What cannot be built keeps the line that ships today, and everything is reported.

Usage:
    python make_linedata2.py "<shapefile folder>" [--tolerance 5] [--dry-run]
"""

import heapq
import math
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")

sys.path.insert(0, HERE)
from make_track_detail import GRID, iter_records, read_dbf, douglas_peucker  # noqa: E402

TOLERANCE_M = 5.0
LENGTH_TOLERANCE = 0.02
LENGTH_SLACK_M = 250.0
ANCHOR_NEAR_M = 250.0
FIT_NEAR_M = 120.0        # an anchor this close to the line fits the mileage
FIT_WORST_M = 250.0       # and the fit must then explain every anchor this well   # a station must lie this close to its line
NODE_M = 8.0              # endpoints this close are one node
END_TOLERANCE_MI = 0.35   # a built line may stop where the model stops, this close to the ELR's ends
SIDING_COST = 400.0       # metres of "cost" added for each non-running segment
FOREIGN_COST = 800.0      # cost of stepping onto a neighbouring ELR's segment
SIDING_COST_WALK = 400.0  # cost of a segment that is not a running line


def miles_yards_to_miles(v):
    whole = float(int(v))
    yards = (v - whole) * 10000.0
    return whole + yards / 1760.0


def miles_to_miles_yards(m):
    whole = float(int(m))
    yards = (m - whole) * 1760.0
    if yards >= 1760.0:
        whole += 1.0
        yards -= 1760.0
    return whole + yards / 10000.0


def is_running(track):
    """1100/2100/3100 and their numbered variants carry trains; 19xx, 39xx are yards."""
    return track[:2] in ("11", "21", "31", "10", "20", "30", "01", "02", "03", "04")


def load_segments(src):
    rows = read_dbf(os.path.join(src, "NWR_TrackCentreLines.dbf"))
    out = []
    i = 0
    for chunks in iter_records(os.path.join(src, "NWR_TrackCentreLines.shp")):
        for chunk in chunks:
            row = rows[i] if i < len(rows) else None
            i += 1
            if not row or len(chunk) < 2:
                continue
            elr = (row.get("ELR") or "").strip()
            start, end = row.get("START"), row.get("END")
            if not elr or start is None or end is None:
                continue
            pts = [GRID(x, y) for (x, y) in chunk]
            out.append({"elr": elr,
                        "track": (row.get("TRACK_ID") or "").strip(),
                        "a": miles_yards_to_miles(float(start)),
                        "b": miles_yards_to_miles(float(end)),
                        "pts": pts})
    return out


def load_anchors():
    """Every waypoint's ELR and mileage, so a line can be checked against them."""
    out = {}
    path = os.path.join(ASSETS, "waypoints_gb.txt")
    if not os.path.exists(path):
        return out
    for line in open(path, encoding="latin-1"):
        f = line.rstrip("\n").split("\t")
        if len(f) < 6 or not f[0] or f[0].startswith("#"):
            continue
        try:
            dist = float(f[1])
        except ValueError:
            continue
        try:
            x, y = float(f[3]), float(f[4])
        except (IndexError, ValueError):
            x = y = None
        out.setdefault(f[0], []).append((dist, x, y))
    return out


def load_elrs(src):
    out = {}
    for row in read_dbf(os.path.join(src, "NWR_ELRs.dbf")):
        elr = (row.get("ELR") or "").strip()
        s, e = row.get("START"), row.get("END")
        if not elr or s is None or e is None:
            continue
        lo, hi = miles_yards_to_miles(float(s)), miles_yards_to_miles(float(e))
        out[elr] = (min(lo, hi), max(lo, hi))
    return out


class Nodes:
    """Endpoints that coincide are one node."""

    def __init__(self, tol=NODE_M):
        self.tol = tol
        self.cells = {}
        self.xy = []

    def get(self, x, y):
        cx, cy = int(x // self.tol), int(y // self.tol)
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for idx in self.cells.get((cx + dx, cy + dy), ()):
                    ux, uy = self.xy[idx]
                    if abs(ux - x) <= self.tol and abs(uy - y) <= self.tol:
                        return idx
        idx = len(self.xy)
        self.xy.append((x, y))
        self.cells.setdefault((cx, cy), []).append(idx)
        return idx


def build_graph(segments, nodes):
    """Every segment as an edge between two nodes, with its own length."""
    adj = {}
    for s in segments:
        a = nodes.get(*s["pts"][0])
        b = nodes.get(*s["pts"][-1])
        length = sum(math.hypot(s["pts"][i][0] - s["pts"][i - 1][0],
                                s["pts"][i][1] - s["pts"][i - 1][1])
                     for i in range(1, len(s["pts"])))
        s["_a"], s["_b"], s["_len"] = a, b, length
        adj.setdefault(a, []).append((b, s))
        adj.setdefault(b, []).append((a, s))
    return adj


def build_route(elr, own, adj, nodes, lo, hi):
    """A path from the ELR's low end to its high end, through the whole network.

    An ELR is not closed under its own segments: at pointwork the connecting pieces belong
    to a neighbouring ELR, and a graph built only from one ELR's segments breaks at every
    junction. The path may therefore use another ELR's segment, at a cost, so that it prefers
    its own track and only borrows where the railway actually does.
    """
    seeds, targets = [], set()
    for s in own:
        low, high = min(s["a"], s["b"]), max(s["a"], s["b"])
        if abs(low - lo) <= END_TOLERANCE_MI:
            seeds.append(s["_a"] if s["a"] <= s["b"] else s["_b"])
        if abs(high - hi) <= END_TOLERANCE_MI:
            targets.add(s["_b"] if s["b"] >= s["a"] else s["_a"])
    if not seeds or not targets:
        return None

    best = {n: 0.0 for n in seeds}
    prev = {}
    pq = [(0.0, n) for n in seeds]
    heapq.heapify(pq)
    reached = None
    while pq:
        cost, node = heapq.heappop(pq)
        if cost > best.get(node, 1e18):
            continue
        if node in targets:
            reached = node
            break
        for (other, s) in adj.get(node, ()):
            step = s["_len"]
            if s["elr"] != elr:
                step += FOREIGN_COST
            if not is_running(s["track"]):
                step += SIDING_COST_WALK
            nc = cost + step
            if nc < best.get(other, 1e18):
                best[other] = nc
                prev[other] = (node, s)
                heapq.heappush(pq, (nc, other))
    if reached is None:
        return None

    chain = []
    node = reached
    while node in prev:
        parent, s = prev[node]
        chain.append((parent, node, s))
        node = parent
    chain.reverse()

    own_spans = [s for (_, _, s) in chain if s["elr"] == elr]
    if not own_spans:
        return None
    return {"chain": chain,
            "start": min(min(s["a"], s["b"]) for s in own_spans),
            "end": max(max(s["a"], s["b"]) for s in own_spans),
            "foreign": sum(1 for (_, _, s) in chain if s["elr"] != elr)}


def assemble(route, nodes):
    """The path's points, each segment laid in the direction the walk took it."""
    path = []
    for (parent, node, s) in route["chain"]:
        pts = list(s["pts"])
        if math.hypot(pts[0][0] - nodes.xy[parent][0], pts[0][1] - nodes.xy[parent][1]) > \
                math.hypot(pts[-1][0] - nodes.xy[parent][0], pts[-1][1] - nodes.xy[parent][1]):
            pts.reverse()
        if path and math.hypot(pts[0][0] - path[-1][0], pts[0][1] - path[-1][1]) > 1.0:
            path.append(pts[0])
        path.extend(pts)
    return path


def extend_to(path, metres, at_start):
    """Carry the line straight on for a short distance at one end.

    The model stops a little short of the mileage the ELR claims at its ends - by tens of
    metres, occasionally a few hundred. A station anchored out there would otherwise be
    dragged to the line's end, so the line is carried on along its own last bearing for the
    shortfall. At most END_TOLERANCE_MI, and only at the very end of an ELR.
    """
    if metres <= 0:
        return path
    if at_start:
        x0, y0 = path[0]
        x1, y1 = path[1]
    else:
        x0, y0 = path[-1]
        x1, y1 = path[-2]
    dx, dy = x0 - x1, y0 - y1
    norm = math.hypot(dx, dy)
    if norm <= 0:
        return path
    nx, ny = dx / norm, dy / norm
    px, py = x0 + nx * metres, y0 + ny * metres
    return ([(px, py)] + path) if at_start else (path + [(px, py)])


def seg_distance(px, py, a, b):
    dx, dy = b[0] - a[0], b[1] - a[1]
    l2 = dx * dx + dy * dy
    if l2 <= 0:
        return math.hypot(px - a[0], py - a[1])
    t = ((px - a[0]) * dx + (py - a[1]) * dy) / l2
    t = max(0.0, min(1.0, t))
    return math.hypot(px - (a[0] + t * dx), py - (a[1] + t * dy))


def project_onto(path, px, py):
    """Arc length along the path at the nearest point to (px, py), and that distance."""
    best_d, best_s = 1e18, 0.0
    cum = 0.0
    for i in range(1, len(path)):
        ax, ay = path[i - 1]
        bx, by = path[i]
        dx, dy = bx - ax, by - ay
        l2 = dx * dx + dy * dy
        seg = math.sqrt(l2)
        if seg <= 0:
            continue
        u = ((px - ax) * dx + (py - ay) * dy) / l2
        u = max(0.0, min(1.0, u))
        qx, qy = ax + u * dx, ay + u * dy
        d = math.hypot(px - qx, py - qy)
        if d < best_d:
            best_d, best_s = d, cum + u * seg
        cum += seg
    return best_s, best_d


def fit_mileage(path, anchors):
    """Mileage as a straight-line fit against distance along the path.

    The app interpolates chainage linearly along a part, so the honest mapping is a straight
    line - and every anchored place on the ELR is one observation of it. That also decides the
    part's declared start and end: the fit evaluated at the two ends of the geometry. A built
    line's chainage then agrees with the places on it, which is exactly what a mileage span
    copied from the model's own segments did not.

    Returns (slope miles/metre, intercept miles, worst residual in metres, points used).
    """
    pairs = []
    for (dist, ax, ay) in anchors:
        if ax is None:
            continue
        s, d = project_onto(path, ax, ay)
        if d <= FIT_NEAR_M:
            pairs.append((s, dist))
    if len(pairs) < 2:
        return None
    n = float(len(pairs))
    sx = sum(p[0] for p in pairs)
    sy = sum(p[1] for p in pairs)
    sxx = sum(p[0] * p[0] for p in pairs)
    sxy = sum(p[0] * p[1] for p in pairs)
    denom = n * sxx - sx * sx
    if abs(denom) < 1e-9:
        return None
    slope = (n * sxy - sx * sy) / denom
    intercept = (sy - slope * sx) / n
    worst = 0.0
    for (s, dist) in pairs:
        worst = max(worst, abs((slope * s + intercept - dist) * 1609.344))
    return slope, intercept, worst, len(pairs)


def build(src, tol):
    segments = load_segments(src)
    elrs = load_elrs(src)
    anchors = load_anchors()
    print("segments %d   ELR records %d" % (len(segments), len(elrs)))

    by_elr = {}
    for s in segments:
        by_elr.setdefault(s["elr"], []).append(s)

    nodes = Nodes()
    adj = build_graph(segments, nodes)
    built, rejected = {}, []
    why = {}
    for elr, segs in by_elr.items():
        extent = elrs.get(elr)
        if extent is None:
            rejected.append(elr)
            continue
        route = build_route(elr, segs, adj, nodes, extent[0], extent[1])
        if route is None:
            rejected.append(elr)
            lo, hi = extent
            near_lo = any(abs(min(s["a"], s["b"]) - lo) <= END_TOLERANCE_MI for s in segs)
            near_hi = any(abs(max(s["a"], s["b"]) - hi) <= END_TOLERANCE_MI for s in segs)
            key = ("no geometry at the %s end" % ("low" if not near_lo else "high")
                   if not (near_lo and near_hi) else "no connected path")
            why[key] = why.get(key, 0) + 1
            continue
        pts = douglas_peucker(assemble(route, nodes), tol)
        if len(pts) < 2:
            rejected.append(elr)
            why["collapsed"] = why.get("collapsed", 0) + 1
            continue
        # The line must actually pass the places anchored on it. A mile apart in mileage but
        # in the wrong county is what a path through the wrong segments looks like.
        far = []
        for (dist, ax, ay) in anchors.get(elr, ()):
            if ax is None:
                continue
            best = min(seg_distance(ax, ay, pts[i - 1], pts[i]) for i in range(1, len(pts)))
            if best > ANCHOR_NEAR_M:
                far.append((best, dist))
        if far:
            rejected.append(elr)
            why["a line that misses its own stations"] = \
                why.get("a line that misses its own stations", 0) + 1
            continue

        # Chainage comes from the places on the line, not from a mileage span copied from the
        # segments. Each anchored place is projected onto the geometry and mileage is fitted
        # against distance along it; the part's range is that fit at its two ends.
        fit = fit_mileage(pts, anchors.get(elr, []))
        if fit is not None and fit[0] < 0:
            pts = list(reversed(pts))
            fit = fit_mileage(pts, anchors.get(elr, []))
        if fit is None:
            # No places to fit against - a freight line, a yard connection. The mileage span
            # of the ELR's own segments in the path is the only evidence there is, and it is
            # what this used before, so fall back to it rather than keeping the shipped line.
            slope = intercept = worst = None
            used = 0
        else:
            slope, intercept, worst, used = fit
        if fit is not None and worst > FIT_WORST_M:
            rejected.append(elr)
            why["the mileage does not fit the places on the line"] = \
                why.get("the mileage does not fit the places on the line", 0) + 1
            continue

        length = sum(math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1])
                     for i in range(1, len(pts)))
        if fit is not None:
            fitted_lo = intercept
            fitted_hi = slope * length + intercept
            route["start"] = min(fitted_lo, fitted_hi)
            route["end"] = max(fitted_lo, fitted_hi)
        span = abs(route["end"] - route["start"]) * 1609.344
        if span < 50:
            rejected.append(elr)
            why["too short to be a line"] = why.get("too short to be a line", 0) + 1
            continue
        if abs(length - span) > max(LENGTH_SLACK_M, span * LENGTH_TOLERANCE):
            rejected.append(elr)
            why["length does not match the fitted mileage"] = \
                why.get("length does not match the fitted mileage", 0) + 1
            continue
        if route["foreign"] > max(6, len(route["chain"]) // 4):
            rejected.append(elr)
            why["borrowed too much of another ELR"] = \
                why.get("borrowed too much of another ELR", 0) + 1
            continue
        built[elr] = {"start": route["start"], "end": route["end"], "pts": pts,
                      "length": length, "span": span, "segments": len(route["chain"]),
                      "fit": worst if worst is not None else -1.0, "anchors": used}

    total = sum(len(v["pts"]) for v in built.values())
    print("built %d ELRs, %d points" % (len(built), total))
    if rejected:
        print("rejected %d ELRs (kept the shipped line), e.g. %s"
              % (len(rejected), ", ".join(sorted(rejected)[:8])))
        for k in sorted(why, key=lambda k: -why[k]):
            print("   %-36s %d" % (k, why[k]))
    built_km = sum(v["span"] for v in built.values()) / 1000.0
    all_km = sum(abs(hi - lo) * 1.609344 for (lo, hi) in elrs.values())
    print("coverage: %.0f of %.0f km of ELR mileage (%.0f%%)"
          % (built_km, all_km, 100.0 * built_km / max(1, all_km)))
    worst = sorted(built.items(), key=lambda kv: -(kv[1]["length"] / max(1, kv[1]["span"])))
    print("length/span: median %.3f, worst %.3f (%s)"
          % (sorted(v["length"] / max(1, v["span"]) for v in built.values())[len(built) // 2],
             worst[0][1]["length"] / max(1, worst[0][1]["span"]), worst[0][0]))
    return built, rejected


def fallback_lines():
    out = {}
    path = os.path.join(ASSETS, "linedata_gb.txt")
    if not os.path.exists(path):
        return out
    cur = None
    for line in open(path, encoding="utf-8"):
        line = line.rstrip("\n")
        if line.startswith("PLINE"):
            cur = line.split()[1].split("_")[0]
            out.setdefault(cur, []).append(line)
        elif line.startswith("#"):
            cur = None
        elif line and cur is not None:
            out[cur].append(line)
    return out


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else os.getcwd()
    tol = TOLERANCE_M
    if "--tolerance" in sys.argv:
        tol = float(sys.argv[sys.argv.index("--tolerance") + 1])
    dry = "--dry-run" in sys.argv

    built, rejected = build(src, tol)
    old = fallback_lines()
    kept = sorted(e for e in old if e not in built)
    print("keeping the shipped line for %d ELRs" % len(kept))
    if dry:
        return

    lines = ["#V Linedata 2026-11-11T00:00:00Z nwr-20261026",
             "#C Network Rail's 'NWR Track Model' [20261026] published on "
             "Rail Data Marketplace under Open Government Licence v3.0 "
             "https://www.nationalarchives.gov.uk/doc/open-government-licence/version/3/",
             "#P projection_gb"]
    bbox = None
    path = os.path.join(ASSETS, "linedata_gb.txt")
    if os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            if line.startswith("#B"):
                bbox = line.strip()
                break
    if bbox:
        lines.append(bbox)
    for elr in sorted(built):
        v = built[elr]
        lines.append("PLINE %s_1 %.4f %.4f ACTIVE MY" % (
            elr, miles_to_miles_yards(v["start"]), miles_to_miles_yards(v["end"])))
        for (x, y) in v["pts"]:
            lines.append("%.1f,%.1f" % (x, y))
    for elr in kept:
        lines.extend(old[elr])

    out = os.path.join(ASSETS, "linedata_gb.txt")
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines))
        f.write("\n")
    print("wrote %s: %d built + %d kept, %d new points, %.2f MB"
          % (out, len(built), len(kept), sum(len(v["pts"]) for v in built.values()),
             os.path.getsize(out) / 1048576))


if __name__ == "__main__":
    main()
