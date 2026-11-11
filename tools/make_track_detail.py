#!/usr/bin/env python3
"""Build the app's detailed track layer from the Network Rail track model shapefiles.

Input - the four layers of Network Rail's "NWR Track Model" release (shapefile sets):
    NWR_TrackCentreLines.shp/.dbf     every individual running line, loop and siding
    NWR_Waymarks.shp/.dbf             mileage posts: ELR, unit, value
    NWR_TrackNodes.shp/.dbf           pointwork: where tracks meet, with valency
    NWR_ELRs.shp/.dbf                 line limits (not used here yet)

Output - three assets in app/src/main/assets:
    trackdetail_gb.bin    every centre line, simplified and delta-encoded
    mileageposts_gb.bin   mileage post positions and values
    tracknodes_gb.bin     track node positions and valencies

The geometry is projected in British National Grid, which is what the app's line data
already uses: measured against the app's own lines the residual is under 3 m, so no
transform is applied.

Vertex format, little endian:

    magic 'RGTM' | version u8 | pad 3
    i32 unitsPerMetre              vertices are whole quarter-metres (4)
    i32 originX, originY           subtracted from every coordinate
    i32 polyCount
    i32 bbox[4 * polyCount]        minX, minY, maxX, maxY per polyline, metres
    i32 offset[polyCount]          byte offset into the vertex blob
    i32 blobBytes
    ... per polyline: u32 pointCount, i32 firstX, firstY, then zigzag varint deltas
    i32 cell                       grid cell size in metres
    i32 gridX0, gridY0, cols, rows
    i32 cellStart[cols*rows + 1]   CSR into cellItems
    i32 cellItems[n]               polyline indices, deduplicated

Point format:

    magic 4 | version 4 | i32 originX, originY | i32 count
    then per point: i32 x, i32 y (relative), f32 value, u8 flag

Usage:
    python make_track_detail.py "C:\\path\\to\\shapefiles"

Defaults to the temp directory the release was unpacked into.
"""

import math
import os
import struct
import sys

SIMPLIFY_M = 0.4          # metres; the map's closest zoom is 0.15 m/px
QUANT = 4                 # vertices are stored as whole quarter-metres
MIN_LENGTH_M = 6.0        # shorter stubs are not worth the bytes
MIN_POINTS = 2

# TRACK_ID is direction and use packed together: the first digit is up, down or reversible,
# the rest says what the road is for. The class travels with each track so the app can name
# the line under the train and set the running lines apart from the sidings.
TRACK_CLASSES = {
    1100: ("Up Main Fast", 2), 1200: ("Up Slow", 2), 1300: ("Up Goods", 2),
    1400: ("Up Single", 2), 1500: ("Up Loop", 1), 1600: ("Up Terminal", 1),
    1700: ("Up Crossover", 0), 1800: ("Up Other", 0), 1900: ("Up Siding", 0),
    2100: ("Down Main Fast", 2), 2200: ("Down Slow", 2), 2300: ("Down Goods", 2),
    2400: ("Down Single", 2), 2500: ("Down Loop", 1), 2600: ("Down Terminal", 1),
    2700: ("Down Crossover", 0), 2800: ("Down Other", 0), 2900: ("Down Siding", 0),
    3100: ("Reversible Main Fast", 2), 3200: ("Reversible Slow", 2),
    3300: ("Reversible Goods", 2), 3400: ("Reversible Single", 2),
    3500: ("Reversible Loop", 1), 3600: ("Reversible Terminal", 1),
    3700: ("Reversible Crossover", 0), 3800: ("Reversible Other", 0),
    3900: ("Reversible Siding", 0),
}
CLASS_ORDER = sorted(TRACK_CLASSES)

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets")
MAPPING_FILE = os.path.join(HERE, "bng_to_app_grid.txt")


class Grid:
    """British National Grid to the grid the app draws in.

    The app's projection is its own, tuned against the dataset's station coordinates rather
    than being OSGB36 proper: measured station by station the two grids differ by about 180 m,
    and by more than 300 m in the far north. Geometry laid on the map in plain BNG therefore
    sits a couple of hundred metres off the imagery. The mapping is a quadratic in position,
    fitted to 2,589 stations and good to 0.1 m in the median, so the track model lands where
    the app expects it.
    """

    def __init__(self):
        self.x0 = self.y0 = self.sx = self.sy = 0.0
        self.degree = 0
        self.cx = self.cy = []
        self.ok = False
        if not os.path.exists(MAPPING_FILE):
            print("WARNING: no bng_to_app_grid.txt; writing raw BNG coordinates")
            return
        with open(MAPPING_FILE, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#"):
                    continue
                key, rest = line.split(None, 1)
                if key == "degree":
                    self.degree = int(rest)
                elif key == "origin":
                    self.x0, self.y0 = (float(v) for v in rest.split())
                elif key == "scale":
                    self.sx, self.sy = (float(v) for v in rest.split())
                elif key == "x":
                    self.cx = [float(v) for v in rest.split()]
                elif key == "y":
                    self.cy = [float(v) for v in rest.split()]
        self.ok = (self.degree > 0 and self.sx > 0 and self.sy > 0
                   and len(self.cx) == len(self.cy) > 0)
        if not self.ok:
            print("WARNING: bng_to_app_grid.txt not understood; writing raw BNG")

    def __call__(self, x, y):
        if not self.ok:
            return (x, y)
        u = (x - self.x0) / self.sx
        v = (y - self.y0) / self.sy
        b = []
        for i in range(self.degree + 1):
            for j in range(self.degree + 1 - i):
                b.append((u ** i) * (v ** j))
        return (sum(b[i] * self.cx[i] for i in range(len(b))),
                sum(b[i] * self.cy[i] for i in range(len(b))))


GRID = Grid()


# ---------------------------------------------------------------- shapefile input

def iter_records(path):
    """Yield one record's parts at a time: a list of coordinate lists."""
    with open(path, "rb") as f:
        data = f.read()
    off = 100
    n = len(data)
    while off + 8 <= n:
        _num, clen = struct.unpack_from(">ii", data, off)
        off += 8
        end = off + clen * 2
        content = data[off:end]
        off = end
        if len(content) < 4:
            continue
        stype = struct.unpack_from("<i", content, 0)[0]
        if stype in (3, 5, 13, 15, 23, 25):
            nparts, npoints = struct.unpack_from("<ii", content, 36)
            parts = list(struct.unpack_from("<%di" % nparts, content, 44))
            pbase = 44 + 4 * nparts
            pts = [struct.unpack_from("<2d", content, pbase + 16 * i) for i in range(npoints)]
            chunks = []
            for i, start in enumerate(parts):
                stop = parts[i + 1] if i + 1 < len(parts) else npoints
                chunks.append(pts[start:stop])
            yield chunks
        elif stype in (1, 11, 21):
            x, y = struct.unpack_from("<2d", content, 4)
            yield [[(x, y)]]
        else:
            yield []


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


# ---------------------------------------------------------------- simplification

def class_of(track_id):
    """TRACK_ID to (class index, weight).

    The published table lists 1900, 2900, 3900 and so on, but the data carries numbered
    variants of them - 1901, 2902, 3906 - the same kind of road with an instance number
    appended. Nearly half the records are of that form, so matching only the table's exact
    codes left 48 per cent of the network unclassified.
    """
    try:
        code = int((track_id or "").strip())
    except ValueError:
        return (0, 1)
    if code in TRACK_CLASSES:
        return (CLASS_ORDER.index(code) + 1, TRACK_CLASSES[code][1])
    base = (code // 10) * 10
    if base in TRACK_CLASSES:
        return (CLASS_ORDER.index(base) + 1, TRACK_CLASSES[base][1])
    base = (code // 100) * 100
    if base in TRACK_CLASSES:
        return (CLASS_ORDER.index(base) + 1, TRACK_CLASSES[base][1])
    return (0, 1)


def douglas_peucker(points, tol):
    if len(points) < 3:
        return list(points)
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        a, b = stack.pop()
        if b <= a + 1:
            continue
        ax, ay = points[a]
        bx, by = points[b]
        dx, dy = bx - ax, by - ay
        norm = math.hypot(dx, dy)
        worst, worst_i = -1.0, -1
        for i in range(a + 1, b):
            px, py = points[i]
            if norm == 0:
                d = math.hypot(px - ax, py - ay)
            else:
                d = abs(dy * px - dx * py + bx * ay - by * ax) / norm
            if d > worst:
                worst, worst_i = d, i
        if worst > tol:
            keep[worst_i] = True
            stack.append((a, worst_i))
            stack.append((worst_i, b))
    return [p for p, k in zip(points, keep) if k]


def polyline_length(points):
    return sum(math.hypot(points[i][0] - points[i - 1][0], points[i][1] - points[i - 1][1])
               for i in range(1, len(points)))


def zigzag(value):
    return (value << 1) ^ (value >> 31)


def put_varint(out, value):
    v = zigzag(value)
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            out.append(b | 0x80)
        else:
            out.append(b)
            break


# ---------------------------------------------------------------- builders

def build_track_detail(src, dst):
    rows = read_dbf(os.path.join(src, "NWR_TrackCentreLines.dbf"))
    polylines = []
    class_codes = []
    weights = []
    raw_points = 0
    record_index = 0
    for chunks in iter_records(os.path.join(src, "NWR_TrackCentreLines.shp")):
        for chunk in chunks:
            row = rows[record_index] if record_index < len(rows) else None
            record_index += 1
            raw_points += len(chunk)
            if len(chunk) < MIN_POINTS:
                continue
            chunk = [GRID(x, y) for (x, y) in chunk]
            if polyline_length(chunk) < MIN_LENGTH_M:
                continue
            simplified = douglas_peucker(chunk, SIMPLIFY_M)
            if len(simplified) < MIN_POINTS:
                simplified = [chunk[0], chunk[-1]]
            polylines.append(simplified)
            code, weight = class_of((row or {}).get("TRACK_ID"))
            class_codes.append(code)
            weights.append(weight)

    minx = min(p[0][0] for p in polylines)
    miny = min(p[0][1] for p in polylines)
    origin_x = int(math.floor(minx / 1000.0) * 1000)
    origin_y = int(math.floor(miny / 1000.0) * 1000)

    blob = bytearray()
    offsets, bboxes = [], []
    points = 0
    for pts in polylines:
        offsets.append(len(blob))
        xs = [int(round(x * QUANT)) for (x, y) in pts]
        ys = [int(round(y * QUANT)) for (x, y) in pts]
        relx = [x - origin_x * QUANT for x in xs]
        rely = [y - origin_y * QUANT for y in ys]
        bboxes.append((min(relx) // QUANT, min(rely) // QUANT,
                       max(relx) // QUANT, max(rely) // QUANT))
        blob += struct.pack("<Iii", len(pts), relx[0], rely[0])
        for i in range(1, len(pts)):
            put_varint(blob, relx[i] - relx[i - 1])
            put_varint(blob, rely[i] - rely[i - 1])
        points += len(pts)

    count = len(polylines)
    cell = 2000
    cols = int(max(b[2] for b in bboxes) // cell) + 1
    rows = int(max(b[3] for b in bboxes) // cell) + 1
    buckets = {}
    for i, (x0, y0, x1, y1) in enumerate(bboxes):
        for cx in range(x0 // cell, x1 // cell + 1):
            for cy in range(y0 // cell, y1 // cell + 1):
                buckets.setdefault((cx, cy), []).append(i)
    cell_start, cell_items = [0] * (cols * rows + 1), []
    for cy in range(rows):
        for cx in range(cols):
            cell_start[cy * cols + cx] = len(cell_items)
            cell_items.extend(buckets.get((cx, cy), ()))
    cell_start[cols * rows] = len(cell_items)

    out = bytearray(b"RGTM")
    out += bytes([2, 0, 0, 0])
    out += struct.pack("<i", QUANT)
    out += struct.pack("<ii", origin_x, origin_y)
    out += struct.pack("<i", count)
    for (x0, y0, x1, y1) in bboxes:
        out += struct.pack("<4i", x0, y0, x1, y1)
    for off in offsets:
        out += struct.pack("<i", off)
    out += struct.pack("<i", len(blob))
    out += blob
    out += struct.pack("<iiiii", cell, 0, 0, cols, rows)
    for v in cell_start:
        out += struct.pack("<i", v)
    for v in cell_items:
        out += struct.pack("<i", v)
    # one byte per polyline each: which road it is, and how loudly to draw it
    out += bytes(class_codes)
    out += bytes(weights)

    with open(dst, "wb") as f:
        f.write(out)
    print("track detail: %d polylines, %d points (from %d), %.2f MB"
          % (count, points, raw_points, os.path.getsize(dst) / 1048576))


def write_points(items, magic, dst):
    items = [(GRID(x, y)[0], GRID(x, y)[1], v, f) for (x, y, v, f) in items]
    ox = int(math.floor(min(p[0] for p in items) / 1000.0) * 1000)
    oy = int(math.floor(min(p[1] for p in items) / 1000.0) * 1000)
    out = bytearray(magic.encode("ascii"))
    out += bytes([1, 0, 0, 0])
    out += struct.pack("<ii", ox, oy)
    out += struct.pack("<i", len(items))
    for (x, y, value, flag) in items:
        gx, gy = GRID(x, y)
        out += struct.pack("<iifB", int(round(gx)) - ox, int(round(gy)) - oy, value, flag)
    with open(dst, "wb") as f:
        f.write(out)
    print("%s: %d points, %.2f MB" % (os.path.basename(dst), len(items),
                                      os.path.getsize(dst) / 1048576))


def build_posts(src, dst):
    rows = read_dbf(os.path.join(src, "NWR_Waymarks.dbf"))
    items = []
    i = 0
    for chunks in iter_records(os.path.join(src, "NWR_Waymarks.shp")):
        if not chunks or not chunks[0]:
            continue
        x, y = chunks[0][0]
        row = rows[i] if i < len(rows) else None
        i += 1
        if row is None or row.get("VALUE") is None:
            continue
        unit = (row.get("UNIT") or "").strip()
        items.append((x, y, float(row["VALUE"]), 1 if unit == "M" else 0))
    write_points(items, "MGPT", dst)


def build_nodes(src, dst):
    rows = read_dbf(os.path.join(src, "NWR_TrackNodes.dbf"))
    items = []
    i = 0
    for chunks in iter_records(os.path.join(src, "NWR_TrackNodes.shp")):
        if not chunks or not chunks[0]:
            continue
        x, y = chunks[0][0]
        row = rows[i] if i < len(rows) else None
        i += 1
        val = (row or {}).get("VALENCY") or 0
        items.append((x, y, float(val), 0))
    write_points(items, "TRND", dst)


if __name__ == "__main__":
    src = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("NWR_DIR", os.getcwd())
    if not os.path.exists(os.path.join(src, "NWR_TrackCentreLines.shp")):
        sys.exit("no NWR_TrackCentreLines.shp in " + src)
    os.makedirs(ASSETS, exist_ok=True)
    build_track_detail(src, os.path.join(ASSETS, "trackdetail_gb.bin"))
    build_posts(src, os.path.join(ASSETS, "mileageposts_gb.bin"))
    build_nodes(src, os.path.join(ASSETS, "tracknodes_gb.bin"))
