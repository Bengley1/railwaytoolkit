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
LENGTH_TOLERANCE = 0.01
LENGTH_SLACK_M = 250.0
ANCHOR_NEAR_M = 120.0
FIT_NEAR_M = 120.0        # an anchor this close to the line fits the mileage
FIT_WORST_M = 250.0       # and the fit must then explain every anchor this well   # a station must lie this close to its line
NODE_M = 8.0              # endpoints this close are one node
END_TOLERANCE_MI = 0.35   # a built line may stop where the model stops, this close to the ELR's ends
SIDING_COST = 400.0       # metres of "cost" added for each non-running segment
SHIPPED_NEAR_M = 40.0        # a rebuilt part must stay this close to the shipped railway
FOREIGN_CAP_M = 150.0       # a leg may use this much of another ELR, no more
FOREIGN_FACTOR = 6.0      # a metre of another ELR's track costs this many
SECTION_GAP_MI = 0.5      # a mileage jump this big means another railway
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
        if "line start" in f[2].lower():
            continue                 # a marker the data uses, not a place on the railway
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
    # An ELR shorter than the end tolerance has the same node at both ends: every segment
    # qualifies as both a start and a goal, the walk finishes before it starts, and the line
    # comes out empty. Those seeds are not goals.
    targets -= set(seeds)
    if not targets:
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
            step = s["_len"] * (1.0 if s["elr"] == elr else FOREIGN_FACTOR)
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


def sections_of(segments, gap_mi=SECTION_GAP_MI):
    """Split one ELR's segments where its mileage jumps.

    An ELR is not always one railway. DAC, for instance, is the Okehampton line and the Tamar
    Valley line wearing one code, with the closed Okehampton-Bere Alston route between them:
    twenty miles of mileage with no track under it. No walk can cross that, and a single
    polyline spanning it would draw a line across Dartmoor. Where the mileage jumps, the ELR is
    two railways and gets two parts - which the app already supports.
    """
    ordered = sorted(segments, key=lambda s: min(s["a"], s["b"]))
    out = []
    current = []
    high = None
    for s in ordered:
        low, top = min(s["a"], s["b"]), max(s["a"], s["b"])
        if high is not None and low - high > gap_mi:
            out.append(current)
            current = []
        current.append(s)
        high = top if high is None else max(high, top)
    if current:
        out.append(current)
    return out


def node_near(nodes, section, px, py):
    """The section endpoint nearest a place: a station snapped onto the track it stands on."""
    best, best_node = 1e18, None
    for s in section:
        for node in (s["_a"], s["_b"]):
            x, y = nodes.xy[node]
            d = math.hypot(x - px, y - py)
            if d < best:
                best, best_node = d, node
    return best_node


def route_between(adj, elr, start_node, goal_nodes):
    """Shortest sensible path from one node to any of several, preferring this ELR's track."""
    if start_node in goal_nodes:
        return []
    best = {start_node: 0.0}
    prev = {}
    pq = [(0.0, start_node)]
    heapq.heapify(pq)
    reached = None
    while pq:
        cost, node = heapq.heappop(pq)
        if cost > best.get(node, 1e18):
            continue
        if node in goal_nodes:
            reached = node
            break
        for (other, s) in adj.get(node, ()):
            step = s["_len"] * (1.0 if s["elr"] == elr else FOREIGN_FACTOR)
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
    return chain


def build_route_guided(elr, section, adj, nodes, lo, hi, anchors):
    """Walk the ELR through its own stations, in mileage order.

    A shortest-path walk answers "how do I get from one end of this ELR to the other", and in
    a model that holds every road - Up, Down, loops, goods - it will happily answer with a
    different corridor that happens to be shorter. MLN1 came out 30 km from Bristol Temple
    Meads that way. The railway is the path that serves its stations, so the stations are used
    as waypoints: the walk is forced through each one in turn, and only the legs between them
    are left to the graph.
    """
    ends = []
    for s in section:
        low, high = min(s["a"], s["b"]), max(s["a"], s["b"])
        node_lo = s["_a"] if s["a"] <= s["b"] else s["_b"]
        node_hi = s["_b"] if s["b"] >= s["a"] else s["_a"]
        ends.append((node_lo, node_hi, low, high, s))

    seeds = [e[0] for e in ends if abs(e[2] - lo) <= END_TOLERANCE_MI]
    goals = {e[1] for e in ends if abs(e[3] - hi) <= END_TOLERANCE_MI}
    if not seeds or not goals:
        return None

    stops = []
    for (dist, ax, ay) in sorted(anchors, key=lambda a: a[0]):
        if ax is None or not (lo - 0.01 <= dist <= hi + 0.01):
            continue
        node = node_near(nodes, section, ax, ay)
        if node is not None:
            stops.append(node)

    cur = seeds[0]
    chain = []
    for target in stops + [None]:
        goal_set = goals if target is None else {target}
        leg = route_between(adj, elr, cur, goal_set)
        if leg is None:
            return None
        # A joining piece at pointwork is metres; a hundred metres of another ELR's track is
        # the walk taking a different route, and that shows up later as geometry longer than
        # the mileage it claims to cover, which moves every place on the line.
        leg_len = sum(s["_len"] for (_, _, s) in leg)
        foreign = sum(s["_len"] for (_, _, s) in leg if s["elr"] != elr)
        if leg_len > 0 and foreign > max(FOREIGN_CAP_M, 0.03 * leg_len):
            return None
        chain.extend(leg)
        if target is None:
            cur = chain[-1][1] if chain else cur
        else:
            cur = target
    if not chain:
        return None
    own_spans = [s for (_, _, s) in chain if s["elr"] == elr]
    if not own_spans:
        return None
    return {"chain": chain,
            "start": min(min(s["a"], s["b"]) for s in own_spans),
            "end": max(max(s["a"], s["b"]) for s in own_spans),
            "foreign": sum(1 for (_, _, s) in chain if s["elr"] != elr)}


def load_shipped():
    """The line data that ships, by ELR code, as lists of points."""
    out = {}
    path = os.path.join(ASSETS, "linedata_gb.txt")
    if not os.path.exists(path):
        return out
    cur = None
    for line in open(path, encoding="latin-1"):
        line = line.rstrip("\n")
        if line.startswith("PLINE"):
            f = line.split()
            cur = {"start": float(f[2]), "end": float(f[3]), "pts": []}
            out.setdefault(f[1].split("_")[0], []).append(cur)
            continue
        if cur is None or not line.strip() or line.startswith("#"):
            continue
        try:
            x, y = [float(v) for v in line.split(",")]
        except ValueError:
            continue
        cur["pts"].append((x, y))
    return out


def near_shipped(pts, shipped, limit):
    """How far the built line strays from the railway that ships today.

    Replacing a line is only safe if it is the same railway: same corridor, better geometry.
    Where the builder chose a different road - MLN1 went thirty kilometres astray - the part is
    not a refinement, it is a different route, and every place on it would move with it.
    """
    if not shipped:
        return 1e9, None
    worst = 0.0
    best_part = None
    for (x, y) in pts[::2]:
        best = 1e18
        best_here = None
        for part in shipped:
            for i in range(1, len(part["pts"])):
                d = seg_distance(x, y, part["pts"][i - 1], part["pts"][i])
                if d < best:
                    best, best_here = d, part
            if best < worst:
                break
        if best < 1e18 and (best_part is None or best < worst):
            best_part = best_here
        worst = max(worst, best)
        if worst > limit * 3:
            return worst, best_part
    return worst, best_part


def build(src, tol):
    segments = load_segments(src)
    elrs = load_elrs(src)
    anchors = load_anchors()
    shipped = load_shipped()

    print("segments %d   ELR records %d" % (len(segments), len(elrs)))
    by_elr = {}
    for s in segments:
        by_elr.setdefault(s["elr"], []).append(s)

    nodes = Nodes()
    adj = build_graph(segments, nodes)
    built, rejected, why = {}, [], {}

    def reject(key):
        rejected.append(elr)
        why[key] = why.get(key, 0) + 1

    for elr, segs in by_elr.items():
        if elr not in elrs:
            rejected.append(elr)
            continue
        parts = []
        failed = None
        for section in sections_of(segs):
            lo = min(min(s["a"], s["b"]) for s in section)
            hi = max(max(s["a"], s["b"]) for s in section)
            route = build_route_guided(elr, section, adj, nodes, lo, hi,
                                       anchors.get(elr, []))
            if route is None:
                route = build_route(elr, section, adj, nodes, lo, hi)
            if route is None:
                failed = "no connected path"
                break
            pts = douglas_peucker(assemble(route, nodes), tol)
            if len(pts) < 2:
                failed = "collapsed"
                break

            # the line must pass the places anchored on it
            far = [d for (d, ax, ay) in
                   ((seg_distance(ax, ay, pts[i - 1], pts[i]), ax, ay)
                    for (dist, ax, ay) in anchors.get(elr, ()) if ax is not None
                    for i in range(1, len(pts)))
                   if d > ANCHOR_NEAR_M]
            mine = [(dist, ax, ay) for (dist, ax, ay) in anchors.get(elr, ())
                    if ax is not None and lo - 0.01 <= dist <= hi + 0.01]
            bad = []
            for (dist, ax, ay) in mine:
                best = min(seg_distance(ax, ay, pts[i - 1], pts[i])
                           for i in range(1, len(pts)))
                if best > ANCHOR_NEAR_M:
                    bad.append(best)
            if bad:
                failed = "a line that misses its own stations"
                break

            fit = fit_mileage(pts, mine)
            if fit is not None and fit[0] < 0:
                pts = list(reversed(pts))
                fit = fit_mileage(pts, mine)
            if fit is None:
                slope = intercept = worst = None
                used = 0
            else:
                slope, intercept, worst, used = fit
            if fit is not None and worst > FIT_WORST_M:
                failed = "the mileage does not fit the places on the line"
                break

            length = sum(math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1])
                         for i in range(1, len(pts)))
            # With the walk forced through the stations, the mileage they carry can be trusted
            # to describe this geometry: the part's range is the fit at its two ends, and the
            # check is that the same fit explains every anchor to within FIT_WORST_M.
            start_mi, end_mi = lo, hi
            span = abs(end_mi - start_mi) * 1609.344
            if span < 50:
                failed = "too short to be a line"
                break
            # With anchored places the residual check above is the real test of the mapping:
            # comparing the fitted span against the geometry's length double-counts it, and
            # rejected lines that the places agreed with. It is still the only check available
            # where there are no places to fit against.
            # The check the shipped data passes: a part's geometry must be as long as its
            # mileage span says, or its places do not sit where their mileage puts them.
            if abs(length - span) > max(LENGTH_SLACK_M, span * LENGTH_TOLERANCE):
                failed = "geometry is not the length its mileage says"
                break
            stray, ship_part = near_shipped(pts, shipped.get(elr, []), SHIPPED_NEAR_M)
            if stray > SHIPPED_NEAR_M or ship_part is None:
                failed = "a different route from the one that ships"
                break
            # Same railway, so keep the mileage range it ships with. Recomputing it - from the
            # section's own span, or from a fit against the anchors - moved places by hundreds
            # of metres even where the geometry was identical, because the mapping changed
            # under them. Refining the geometry must not move the chainage.
            start_mi, end_mi = ship_part["start"], ship_part["end"]
            span = abs(end_mi - start_mi) * 1609.344
            parts.append({"start": start_mi, "end": end_mi, "pts": pts,
                          "length": length, "span": span,
                          "segments": len(route["chain"]),
                          "fit": worst if worst is not None else -1.0})
        if failed:
            reject(failed)
            continue
        if not parts:
            reject("nothing to build")
            continue
        built[elr] = parts

    total = sum(len(p["pts"]) for parts in built.values() for p in parts)
    print("built %d ELRs in %d parts, %d points"
          % (len(built), sum(len(v) for v in built.values()), total))
    if rejected:
        print("rejected %d ELRs (kept the shipped line), e.g. %s"
              % (len(rejected), ", ".join(sorted(rejected)[:8])))
        for k in sorted(why, key=lambda k: -why[k]):
            print("   %-42s %d" % (k, why[k]))
    built_km = sum(p["span"] for parts in built.values() for p in parts) / 1000.0
    all_km = sum(abs(hi - lo) * 1.609344 for (lo, hi) in elrs.values())
    print("coverage: %.0f of %.0f km of ELR mileage (%.0f%%)"
          % (built_km, all_km, 100.0 * built_km / max(1, all_km)))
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
        for n, v in enumerate(built[elr], 1):
            lines.append("PLINE %s_%d %.4f %.4f ACTIVE MY" % (
                elr, n, miles_to_miles_yards(v["start"]), miles_to_miles_yards(v["end"])))
            for (x, y) in v["pts"]:
                lines.append("%.1f,%.1f" % (x, y))
    for elr in kept:
        lines.extend(old[elr])

    out = os.path.join(ASSETS, "linedata_gb.txt")
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines))
        f.write("\n")
    print("wrote %s: %d built + %d kept, %d new points, %.2f MB"
          % (out, len(built), len(kept),
             sum(len(p["pts"]) for parts in built.values() for p in parts),
             os.path.getsize(out) / 1048576))


if __name__ == "__main__":
    main()
