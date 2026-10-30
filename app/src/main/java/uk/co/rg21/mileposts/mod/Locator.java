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
}