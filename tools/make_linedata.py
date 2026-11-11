#!/usr/bin/env python3
"""Build the app's line data from the Network Rail track model.

The app routes and reads chainage from one line per ELR: `PLINE <ELR>_<n> <start> <end>
<status> <unit>` followed by the line's points. Stations, junctions and connections all
reference an ELR and a mileage, so the replacement has to keep those anchor points exactly
as they are and only improve the geometry underneath them.

Each ELR's individual tracks are chained end to end by mileage, choosing at each join the
segment that actually continues from where the last one finished, and simplified to a
tolerance the app can afford. Anything the model cannot express is left out and reported, so
the old line can be kept for it rather than silently losing a route.

Usage:
    python make_linedata.py "C:\\path\\to\\shapefiles" [--tolerance 5] [--dry-run]
"""

import math
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")

sys.path.insert(0, HERE)
from make_track_detail import GRID, iter_records, read_dbf, douglas_peucker  # noqa: E402

TOLERANCE_M = 5.0
# The model's mileage is mile.yards whatever the ELR's own unit: the whole number is miles
# and the fraction is yards in four digits, so 16.0854 is 16 miles 854 yards.
MAIN_TRACKS = set()
for _base in (1100, 2100, 3100):
    for _step in range(0, 500, 100):
        MAIN_TRACKS.add(str(_base + _step))
LENGTH_TOLERANCE = 0.10    # the built line must be about as long as its mileage span says
LENGTH_SLACK_M = 400.0
SAME_POINT_M = 30.0        # a join this close is the same place
MILEAGE_GAP = 0.05         # a join this close in mileage is continuous


def miles_yards_to_miles(v):
    """mile.yards packed value to decimal miles."""
    whole = float(int(v))
    yards = (v - whole) * 10000.0
    return whole + yards / 1760.0


def miles_to_miles_yards(m):
    """Decimal miles back to the packed value the dataset uses."""
    whole = float(int(m))
    yards = (m - whole) * 1760.0
    if yards >= 1760.0:
        whole += 1.0
        yards -= 1760.0
    return whole + yards / 10000.0


def load_tracks(src):
    """Every centre-line record: ELR, start mileage, end mileage, points."""
    rows = read_dbf(os.path.join(src, "NWR_TrackCentreLines.dbf"))
    records = []
    i = 0
    for chunks in iter_records(os.path.join(src, "NWR_TrackCentreLines.shp")):
        for chunk in chunks:
            row = rows[i] if i < len(rows) else None
            i += 1
            if not row or len(chunk) < 2:
                continue
            elr = (row.get("ELR") or "").strip()
            start = row.get("START")
            end = row.get("END")
            if not elr or start is None or end is None:
                continue
            records.append({"elr": elr,
                            "start": miles_yards_to_miles(float(start)),
                            "end": miles_yards_to_miles(float(end)),
                            "track": (row.get("TRACK_ID") or "").strip(),
                            "raw_start": float(start),
                            "raw_end": float(end),
                            "pts": chunk})
    return records


def load_elrs(src):
    rows = read_dbf(os.path.join(src, "NWR_ELRs.dbf"))
    out = []
    for row in rows:
        elr = (row.get("ELR") or "").strip()
        if not elr:
            continue
        out.append({"elr": elr,
                    "start": float(row.get("START") or 0.0),
                    "end": float(row.get("END") or 0.0)})
    return out


def chain(records):
    """Order one ELR's track records end to end by mileage and position."""
    if not records:
        return None
    # Start on a running line where there is one: a siding has the same mileage range as
    # the main line beside it, and beginning there would walk the wrong road.
    left = sorted(records, key=lambda r: (r["start"], r["end"]))
    best_first = 0
    for i, r in enumerate(left):
        if r["track"] in MAIN_TRACKS:
            best_first = i
            break
    first = left.pop(best_first)
    path = list(first["pts"])
    mileage_start = first["start"]
    mileage_end = first["end"]
    while left:
        tail = path[-1]
        best = None
        best_score = None
        for idx, cand in enumerate(left):
            join = cand["pts"][0]
            gap = math.hypot(join[0] - tail[0], join[1] - tail[1])
            # Mileage continuity is what makes a join real. Position alone will happily
            # hop between parallel tracks and string a yard together end to end.
            # Strictly ahead in mileage. A parallel road has the same start and end as the
            # one already walked, so allowing "equal" here stitched the up and down lines
            # together and doubled the length of the result.
            mileage_ok = (cand["start"] >= mileage_end - 0.005
                          and cand["end"] > mileage_end + 0.001)
            if not mileage_ok:
                continue
            if gap > SAME_POINT_M:
                continue
            score = gap + abs(cand["start"] - mileage_end) * 1000
            if cand["track"] not in MAIN_TRACKS:
                score += 500       # only if no running line continues
            if best_score is None or score < best_score:
                best_score = score
                best = idx
        if best is None:
            break
        cand = left.pop(best)
        # if the candidate runs the other way, take it in reverse
        head_gap = math.hypot(cand["pts"][0][0] - tail[0], cand["pts"][0][1] - tail[1])
        tail_gap = math.hypot(cand["pts"][-1][0] - tail[0], cand["pts"][-1][1] - tail[1])
        if tail_gap < head_gap:
            path.extend(reversed(cand["pts"]))
            mileage_start = min(mileage_start, cand["start"])
            mileage_end = max(mileage_end, cand["end"])
        else:
            path.extend(cand["pts"])
            mileage_start = min(mileage_start, cand["start"])
            mileage_end = max(mileage_end, cand["end"])
    if len(path) < 2:
        return None
    return {"start": mileage_start, "end": mileage_end, "pts": path,
            "used": len(records) - len(left), "of": len(records)}


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else os.getcwd()
    tol = TOLERANCE_M
    if "--tolerance" in sys.argv:
        tol = float(sys.argv[sys.argv.index("--tolerance") + 1])
    dry = "--dry-run" in sys.argv

    tracks = load_tracks(src)
    elrs = load_elrs(src)
    print("track records %d   ELR records %d" % (len(tracks), len(elrs)))

    by_elr = {}
    for r in tracks:
        by_elr.setdefault(r["elr"], []).append(r)
    print("ELRs with geometry: %d" % len(by_elr))

    built = {}
    partial = []
    rejected = []
    for elr, records in by_elr.items():
        c = chain(records)
        if c is None:
            partial.append((elr, "no usable path"))
            continue
        if c["used"] < c["of"]:
            partial.append((elr, "%d of %d segments chained" % (c["used"], c["of"])))
        pts = [GRID(x, y) for (x, y) in c["pts"]]
        simplified = douglas_peucker(pts, tol)
        if len(simplified) < 2:
            partial.append((elr, "collapsed when simplified"))
            continue
        # A line whose length does not match its own mileage span is not the running line:
        # the chaining picked up a siding or a loop and stopped. Those keep the old geometry.
        # The line must also run the whole length of the ELR the model gives it, or the
        # chaining stopped short of one end and stations out there would lose their anchor.
        lo = min(r["start"] for r in records)
        hi = max(r["end"] for r in records)
        if abs(c["start"] - lo) > 0.02 or abs(c["end"] - hi) > 0.02:
            rejected.append((elr, 0.0, 0.0))
            continue
        span_m = abs(c["end"] - c["start"]) * 1609.344
        actual = sum(math.hypot(simplified[i][0] - simplified[i - 1][0],
                                simplified[i][1] - simplified[i - 1][1])
                     for i in range(1, len(simplified)))
        if span_m > 100 and abs(actual - span_m) > max(LENGTH_SLACK_M,
                                                       span_m * LENGTH_TOLERANCE):
            rejected.append((elr, actual, span_m))
            continue
        built[elr] = {"start": c["start"], "end": c["end"], "pts": simplified}

    total_points = sum(len(v["pts"]) for v in built.values())
    print("built %d lines, %d points" % (len(built), total_points))
    if rejected:
        print("rejected %d ELRs whose line did not match its mileage span, e.g." % len(rejected))
        for (elr, actual, span) in rejected[:6]:
            print("   %-5s line %.0f m, mileage span %.0f m" % (elr, actual, span))
    if partial:
        print("incomplete: %d ELRs" % len(partial))
        for elr, why in partial[:10]:
            print("   %-5s %s" % (elr, why))

    # ELRs the model knows about but has no geometry for
    have = set(built)
    missing = [e["elr"] for e in elrs if e["elr"] not in have]
    if missing:
        print("ELR records without a built line: %d (%s%s)"
              % (len(missing), ", ".join(missing[:8]), " ..." if len(missing) > 8 else ""))

    if dry:
        return

    # Keep the shipped line for any ELR the model could not express, rather than dropping a
    # route. Those lines are reported, so the gap is visible rather than silent.
    fallback = {}
    old_path = os.path.join(ASSETS, "linedata_gb.txt")
    if os.path.exists(old_path):
        with open(old_path, encoding="utf-8") as f:
            cur = None
            for line in f:
                line = line.rstrip("\n")
                if line.startswith("PLINE"):
                    parts = line.split()
                    cur = parts[1].split("_")[0]
                    fallback.setdefault(cur, []).append(line)
                elif line and not line.startswith("#") and cur is not None:
                    fallback[cur].append(line)
                elif line.startswith("#"):
                    cur = None
    kept = [e for e in fallback if e not in built]
    print("keeping the shipped line for %d ELRs the model cannot express" % len(kept))

    lines = []
    lines.append("#V Linedata " + "2026-11-11T00:00:00Z nwr-20261026")
    lines.append("#C Network Rail's 'NWR Track Model' [20261026] published on "
                 "Rail Data Marketplace under Open Government Licence v3.0 "
                 "https://www.nationalarchives.gov.uk/doc/open-government-licence/version/3/")
    lines.append("#P projection_gb")
    old = os.path.join(ASSETS, "linedata_gb.txt")
    bbox = None
    if os.path.exists(old):
        with open(old, encoding="utf-8") as f:
            for line in f:
                if line.startswith("#B"):
                    bbox = line.strip()
                    break
    xmin = min(p[0] for v in built.values() for p in v["pts"])
    xmax = max(p[0] for v in built.values() for p in v["pts"])
    ymin = min(p[1] for v in built.values() for p in v["pts"])
    ymax = max(p[1] for v in built.values() for p in v["pts"])
    lines.append(bbox if bbox else
                 "#B %.6f %.6f %.6f %.6f" % (xmin, ymin, xmax, ymax))

    for elr in sorted(built):
        v = built[elr]
        lines.append("PLINE %s_1 %.4f %.4f ACTIVE MY" % (
            elr, miles_to_miles_yards(v["start"]), miles_to_miles_yards(v["end"])))
        for (x, y) in v["pts"]:
            lines.append("%.1f,%.1f" % (x, y))
    for elr in sorted(kept):
        for line in fallback[elr]:
            lines.append(line)

    out = os.path.join(ASSETS, "linedata_gb.txt")
    with open(out, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines))
        f.write("\n")
    print("wrote %s: %d lines, %d points, %.2f MB"
          % (out, len(built), total_points, os.path.getsize(out) / 1048576))


if __name__ == "__main__":
    main()
