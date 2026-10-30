package uk.co.rg21.mileposts.mod;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * Parsed railway dataset: line parts (polylines with official chainage) plus waypoints.
 * Format is the one shipped in the original app's assets (ISO-8859-1, tab/comma separated).
 */
public final class RailData {

    public static final class Pt {
        public final float x, y;
        public Pt(float x, float y) { this.x = x; this.y = y; }
    }

    public static final class Part {
        public String code = "";
        public String line = "";
        public String status = "";
        public float start, end;
        public int unit = 0;
        public final ArrayList<Pt> pts = new ArrayList<>();
        public float minX, minY, maxX, maxY;
        public float length;

        void finish() {
            minX = minY = Float.MAX_VALUE;
            maxX = maxY = -Float.MAX_VALUE;
            double len = 0;
            for (int i = 0; i < pts.size(); i++) {
                Pt p = pts.get(i);
                minX = Math.min(minX, p.x); maxX = Math.max(maxX, p.x);
                minY = Math.min(minY, p.y); maxY = Math.max(maxY, p.y);
                if (i > 0) {
                    Pt q = pts.get(i - 1);
                    len += Math.hypot(p.x - q.x, p.y - q.y);
                }
            }
            length = (float) len;
        }

        public boolean active() {
            return "ACTIVE".equalsIgnoreCase(status);
        }
    }

    public static final class Wpt {
        public String line = "", name = "", group = "", region = "", flag = "";
        public float dist, x, y;
        /** Set when the user has explicitly allowed a change of ends at this stop. */
        public boolean allowReversal;
        /** Added by the user, so it gets a label ahead of the dataset's own waypoints. */
        public boolean added;
    }

    public final ArrayList<Part> parts = new ArrayList<>();
    public final ArrayList<Wpt> wpts = new ArrayList<>();
    /** Pristine waypoints as loaded, so edits never compound. */
    public final ArrayList<Wpt> baseWpts = new ArrayList<>();
    public final LinkedHashMap<String, String> groups = new LinkedHashMap<>();
    public final LinkedHashMap<String, ArrayList<Wpt>> byLine = new LinkedHashMap<>();
    private final LinkedHashMap<String, Integer> lineUnit = new LinkedHashMap<>();

    public String version = "", credit = "", projection = "", dataset = "";
    public float minLon, minLat, maxLon, maxLat;
    public int pointCount;

    public static RailData load(Context ctx, String datasetFile) throws Exception {
        RailData d = new RailData();
        d.ctx = ctx;
        d.dataset = datasetFile;
        d.run();
        return d;
    }

    /** Directory-backed loader, used by the offline verification harness. */
    public static RailData load(java.io.File dir, String datasetFile) throws Exception {
        RailData d = new RailData();
        d.dir = dir;
        d.dataset = datasetFile;
        d.run();
        return d;
    }

    private Context ctx;
    private java.io.File dir;

    private void run() throws Exception {
        loadTracks(dataset);
        loadWaypoints("waypoints_" + dataset.split("_")[1]);
    }

    private void loadTracks(String file) throws Exception {
        Part cur = null;
        BufferedReader r = open(file);
        String line;
        try {
            while ((line = r.readLine()) != null) {
                if (line.startsWith("PLINE")) {
                    String[] f = line.split(" ");
                    cur = new Part();
                    cur.code = f[1];
                    cur.line = f[1].split("_")[0];
                    cur.unit = f.length > 5 ? unitOf(f[5]) : 0;
                    // Distances in the dataset are packed: miles.chains, miles.yards, km or decimal miles.
                    cur.start = toMiles(Float.parseFloat(f[2]), cur.unit);
                    cur.end = toMiles(Float.parseFloat(f[3]), cur.unit);
                    cur.status = f[4];
                    parts.add(cur);
                    if (!lineUnit.containsKey(cur.line)) lineUnit.put(cur.line, cur.unit);
                } else if (line.startsWith("#V")) {
                    version = line;
                } else if (line.startsWith("#C")) {
                    credit = line;
                } else if (line.startsWith("#P")) {
                    String[] f = line.split(" ");
                    projection = f.length == 3 ? f[1] + " " + f[2] : f[1];
                } else if (line.startsWith("#B")) {
                    String[] f = line.split(" ");
                    minLon = Float.parseFloat(f[1]);
                    minLat = Float.parseFloat(f[2]);
                    maxLon = Float.parseFloat(f[3]);
                    maxLat = Float.parseFloat(f[4]);
                } else if (!line.isEmpty() && cur != null && line.indexOf(',') > 0) {
                    int c = line.indexOf(',');
                    cur.pts.add(new Pt(Float.parseFloat(line.substring(0, c)),
                            Float.parseFloat(line.substring(c + 1))));
                    pointCount++;
                }
            }
        } finally {
            r.close();
        }
        for (Part p : parts) p.finish();
    }

    private void loadWaypoints(String file) throws Exception {
        BufferedReader r = open(file);
        String line;
        try {
            while ((line = r.readLine()) != null) {
                if (line.startsWith("#G")) {
                    String[] f = line.split("\t");
                    if (f.length >= 2) groups.put(f[0].substring(1), f[1]);
                } else if (!line.isEmpty() && !line.startsWith("#")) {
                    String[] f = line.split("\t");
                    if (f.length >= 5) {
                        Wpt w = new Wpt();
                        w.line = f[0].split("_")[0];
                        Integer u = lineUnit.get(w.line);
                        w.dist = toMiles(Float.parseFloat(f[1]), u == null ? 0 : u);
                        w.name = f[2];
                        w.x = Float.parseFloat(f[3]);
                        w.y = Float.parseFloat(f[4]);
                        w.group = f.length > 5 ? f[5] : "";
                        w.region = f.length > 6 ? f[6] : "";
                        w.flag = f.length > 7 ? f[7] : "";
                        wpts.add(w);
        baseWpts.add(w);
                        ArrayList<Wpt> list = byLine.get(w.line);
                        if (list == null) {
                            list = new ArrayList<>();
                            byLine.put(w.line, list);
                        }
                        list.add(w);
                    }
                }
            }
        } finally {
            r.close();
        }
        for (ArrayList<Wpt> l : byLine.values()) {
            l.sort((a, b) -> Float.compare(a.dist, b.dist));
        }
    }

    private BufferedReader open(String file) throws Exception {
        InputStream is = dir != null
                ? new java.io.FileInputStream(new java.io.File(dir, file))
                : ctx.getAssets().open(file);
        return new BufferedReader(new InputStreamReader(is, "ISO-8859-1"), 1 << 16);
    }

    /** Distance unit used by a line: 0 mc, 1 km, 2 my, 3 mi, 4 unknown. */
    public int unitFor(String line) {
        Integer u = lineUnit.get(line);
        return u == null ? 0 : u;
    }

    static int unitOf(String token) {
        if (token == null) return 0;
        if (token.equalsIgnoreCase("km")) return 1;
        if (token.equalsIgnoreCase("mc")) return 0;
        if (token.equalsIgnoreCase("mi")) return 3;
        if (token.equalsIgnoreCase("my")) return 2;
        return 4;
    }

    /**
     * Unpack the dataset's distance notation into a single decimal number:
     * 0 = miles.chains (2 digits), 2 = miles.yards (4 digits), 1 = km, 3 = decimal miles.
     */
    static float toMiles(float v, int unit) {
        if (unit == 0) {
            int whole = (int) v;
            int chains = (int) ((v - whole) * 100f + 0.001f);
            return whole + chains / 80f;
        }
        if (unit == 2) {
            int whole = (int) v;
            int yards = (int) ((v - whole) * 10000f + 1e-5f);
            return whole + yards / 1760f;
        }
        return v;
    }
}
