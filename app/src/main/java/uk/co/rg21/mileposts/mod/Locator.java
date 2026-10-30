package uk.co.rg21.mileposts.mod;

/** Snaps a position onto the nearest line part and interpolates official chainage. */
public final class Locator {

    public static final class Pos {
        public String line = "";
        public float dist, offset, x, y, bearing;
        public int unit;
        public boolean valid;
        public boolean inBounds;
    }

    private static final float MATCH_LIMIT_M = 1000f;

    public static Pos locate(RailData d, double lon, double lat) {
        Pos pos = new Pos();
        if (d == null || d.parts.isEmpty()) return pos;
        if (lon < d.minLon - 0.3 || lon > d.maxLon + 0.3
                || lat < d.minLat - 0.3 || lat > d.maxLat + 0.3) {
            return pos;
        }
        double[] xy = Projection.toGrid(d.projection, lon, lat);
        if (xy == null) return pos;
        Pos p = locateXY(d, (float) xy[0], (float) xy[1]);
        p.inBounds = true;
        return p;
    }

    /** Same match, for a point already in the dataset's grid. */
    public static Pos locateXY(RailData d, float x, float y) {
        Pos pos = new Pos();
        if (d == null || d.parts.isEmpty()) return pos;
        pos.inBounds = true;
        float best = MATCH_LIMIT_M;

        for (RailData.Part p : d.parts) {
            if (p.pts.size() < 2 || p.length <= 0f) continue;
            if (x < p.minX - MATCH_LIMIT_M || x > p.maxX + MATCH_LIMIT_M
                    || y < p.minY - MATCH_LIMIT_M || y > p.maxY + MATCH_LIMIT_M) continue;

            float cum = 0;
            for (int i = 1; i < p.pts.size(); i++) {
                RailData.Pt a = p.pts.get(i - 1);
                RailData.Pt b = p.pts.get(i);
                float dx = b.x - a.x, dy = b.y - a.y;
                float seg = (float) Math.hypot(dx, dy);
                if (seg <= 0.01f) continue;

                float t = ((x - a.x) * dx + (y - a.y) * dy) / (seg * seg);
                if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
                float px = a.x + t * dx, py = a.y + t * dy;
                float dist = (float) Math.hypot(x - px, y - py);

                if (dist < best) {
                    best = dist;
                    pos.line = p.line;
                    pos.offset = dist;
                    pos.x = px;
                    pos.y = py;
                    pos.unit = p.unit;
                    pos.dist = p.start + (cum + t * seg) / p.length * (p.end - p.start);
                    pos.bearing = (float) Math.toDegrees(Math.atan2(dx, dy));
                }
                cum += seg;
            }
        }
        pos.valid = best < MATCH_LIMIT_M;
        return pos;
    }

    /** First waypoint on the same line at or after the current chainage. */
    public static RailData.Wpt nextWaypoint(RailData d, Locator.Pos pos) {
        if (d == null || pos == null || !pos.valid) return null;
        java.util.ArrayList<RailData.Wpt> list = d.byLine.get(pos.line);
        if (list == null) return null;
        for (RailData.Wpt w : list) {
            if (w.dist >= pos.dist) return w;
        }
        return null;
    }

    /**
     * Inverse of the projection above: the point on {@code line} at a given
     * chainage, in dataset grid coordinates.
     *
     * <p>Between-fix prediction runs in chainage space and is mapped back through
     * this, so the marker always lies on the track — it can never drift sideways
     * off the line the way straight-line dead reckoning can.
     *
     * @param outXY receives {x, y}
     * @return false when the line has no usable geometry
     */
    public static boolean pointAt(RailData d, String line, float dist, float[] outXY) {
        if (d == null || line == null || outXY == null || outXY.length < 2) return false;
        RailData.Part best = null;
        float bestGap = Float.MAX_VALUE;
        for (RailData.Part p : d.parts) {
            if (!line.equals(p.line) || p.pts.size() < 2 || p.length <= 0f) continue;
            float lo = Math.min(p.start, p.end);
            float hi = Math.max(p.start, p.end);
            if (hi <= lo) continue;
            if (dist >= lo && dist <= hi) {
                best = p;
                bestGap = 0f;
                break;
            }
            float gap = dist < lo ? lo - dist : dist - hi;
            if (gap < bestGap) {
                bestGap = gap;
                best = p;
            }
        }
        if (best == null) return false;

        float lo = Math.min(best.start, best.end);
        float hi = Math.max(best.start, best.end);
        float frac = (dist - lo) / (hi - lo);
        if (frac < 0f) frac = 0f;
        else if (frac > 1f) frac = 1f;
        // a part whose chainage runs backwards is walked from its far end
        if (best.end < best.start) frac = 1f - frac;

        float target = frac * best.length;
        float cum = 0f;
        for (int i = 1; i < best.pts.size(); i++) {
            RailData.Pt a = best.pts.get(i - 1);
            RailData.Pt b = best.pts.get(i);
            float seg = (float) Math.hypot(b.x - a.x, b.y - a.y);
            if (seg <= 0f) continue;
            if (cum + seg >= target) {
                float t = (target - cum) / seg;
                outXY[0] = a.x + (b.x - a.x) * t;
                outXY[1] = a.y + (b.y - a.y) * t;
                return true;
            }
            cum += seg;
        }
        RailData.Pt last = best.pts.get(best.pts.size() - 1);
        outXY[0] = last.x;
        outXY[1] = last.y;
        return true;
    }
}