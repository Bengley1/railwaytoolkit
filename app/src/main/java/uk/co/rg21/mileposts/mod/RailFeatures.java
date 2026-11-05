package uk.co.rg21.mileposts.mod;

import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;

/**
 * Level crossings and named junctions, taken from OpenStreetMap (via Overpass).
 * Data (c) OpenStreetMap contributors, ODbL.
 */
public final class RailFeatures {

    public static final char CROSSING = 'X';
    public static final char JUNCTION = 'J';
    public static final char SIGNAL_BOX = 'B';
    public static final char TUNNEL = 'T';
    /** Town beside the railway, with no station of its own. */
    public static final char TOWN = 'P';
    /** Village beside the railway, with no station of its own. */
    public static final char VILLAGE = 'V';

    public static final class Feature {
        public char type;
        public String name = "";
        public float x, y;
        /** Position as loaded, so a move can be undone before edits are re-applied. */
        public float baseX, baseY;
        /** Added by the user rather than loaded from the asset. */
        public boolean added;
    }

    /**
     * Add a feature at runtime, from a user-added location. Goes into the spatial cells
     * as well, so a tap on it finds it just like a loaded junction or crossing.
     */
    public void add(Feature f) {
        items.add(f);
        int cx = (int) Math.floor(f.x / CELL), cy = (int) Math.floor(f.y / CELL);
        long k = cellKey(cx, cy);
        ArrayList<Feature> bucket = cells.get(k);
        if (bucket == null) {
            bucket = new ArrayList<>();
            cells.put(k, bucket);
        }
        bucket.add(f);
    }

    public final ArrayList<Feature> items = new ArrayList<>();
    public final ArrayList<Feature> baseItems = new ArrayList<>();
    public boolean loaded;

    private static final int CELL = 500;
    private final java.util.HashMap<Long, ArrayList<Feature>> cells = new java.util.HashMap<>();
    /** Put every feature back where it was loaded from. */
    public void restoreBasePositions() {
        for (Feature f : items) {
            f.x = f.baseX;
            f.y = f.baseY;
        }
        reindex();
    }



    /**
     * Rebuild the spatial index from {@link #items}. Needed after items have been removed
     * or renamed in place: lookups read the index, not the list, so a deleted junction
     * would otherwise keep being found by every proximity search.
     */
    public void reindex() {
        cells.clear();
        for (Feature f : items) {
            int cx = (int) Math.floor(f.x / CELL), cy = (int) Math.floor(f.y / CELL);
            long k = cellKey(cx, cy);
            ArrayList<Feature> bucket = cells.get(k);
            if (bucket == null) {
                bucket = new ArrayList<>();
                cells.put(k, bucket);
            }
            bucket.add(f);
        }
    }

    private static long cellKey(int cx, int cy) {
        return ((long) cx << 32) ^ (cy & 0xFFFFFFFFL);
    }

    /** Every feature within radius metres of (x,y). */
    public void within(float x, float y, float radius, ArrayList<Feature> out) {
        int cx = (int) Math.floor(x / CELL), cy = (int) Math.floor(y / CELL);
        int span = (int) Math.ceil(radius / CELL);
        for (int i = -span; i <= span; i++) {
            for (int j = -span; j <= span; j++) {
                ArrayList<Feature> list = cells.get(cellKey(cx + i, cy + j));
                if (list == null) continue;
                for (Feature f : list) {
                    if (Math.hypot(f.x - x, f.y - y) <= radius) out.add(f);
                }
            }
        }
    }

    /** Nearest feature of any type within maxDist metres (grid lookup, cheap enough for 1 Hz). */
    public Feature nearest(float x, float y, float maxDist) {
        Feature best = null;
        float bd = maxDist;
        int cx = (int) Math.floor(x / CELL), cy = (int) Math.floor(y / CELL);
        for (int i = -1; i <= 1; i++) {
            for (int j = -1; j <= 1; j++) {
                ArrayList<Feature> list = cells.get(cellKey(cx + i, cy + j));
                if (list == null) continue;
                for (Feature f : list) {
                    float d = (float) Math.hypot(f.x - x, f.y - y);
                    if (d < bd) { bd = d; best = f; }
                }
            }
        }
        return best;
    }

    /** Loads "type \t name \t lat \t lon" lines and projects them into the dataset grid. */
    public static RailFeatures load(AssetManager am, String asset, String projection) {
        return loadAll(am, projection, asset);
    }

    /**
     * Loads several asset files into one feature set, so places and railway features
     * share the same spatial cells and culling.
     */
    public static RailFeatures loadAll(AssetManager am, String projection, String... assets) {
        RailFeatures f = new RailFeatures();
        boolean any = false;
        for (String asset : assets) {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(am.open(asset), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.isEmpty() || line.charAt(0) == '#') continue;
                    String[] p = line.split("\t", -1);
                    if (p.length < 4) continue;
                    char type = p[0].charAt(0);
                    if (type != CROSSING && type != JUNCTION && type != SIGNAL_BOX
                            && type != TUNNEL && type != TOWN && type != VILLAGE) continue;
                    double lat, lon;
                    try {
                        lat = Double.parseDouble(p[2]);
                        lon = Double.parseDouble(p[3]);
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    double[] xy = Projection.toGrid(projection, lon, lat);
                    if (xy == null) continue;
                    Feature x = new Feature();
                    x.type = type;
                    x.name = p[1];
                    x.x = (float) xy[0];
                    x.y = (float) xy[1];
                    x.baseX = x.x;
                    x.baseY = x.y;
                    f.items.add(x);
                    f.baseItems.add(x);
                    int cx = (int) Math.floor(x.x / CELL), cy = (int) Math.floor(x.y / CELL);
                    long k = cellKey(cx, cy);
                    ArrayList<Feature> bucket = f.cells.get(k);
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        f.cells.put(k, bucket);
                    }
                    bucket.add(x);
                }
                any = true;
            } catch (Exception e) {
                // a missing optional asset (e.g. no places for this dataset) is not fatal
            }
        }
        f.loaded = any;
        return f;
    }

    public int count(char type) {
        int n = 0;
        for (Feature f : items) if (f.type == type) n++;
        return n;
    }
}
