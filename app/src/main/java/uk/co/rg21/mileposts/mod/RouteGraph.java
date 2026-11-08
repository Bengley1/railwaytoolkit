package uk.co.rg21.mileposts.mod;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.PriorityQueue;

/**
 * Routable railway network built from a dataset.
 *
 * Two things matter for correct routing:
 *
 * 1. Junction points from the "Connections" (G02) layer are INSERTED into the polylines as
 *    real vertices. Several lines are very coarsely sampled (CGJ1 has 64 points over ~50
 *    miles), so snapping a junction to the nearest existing vertex leaves a gap and the
 *    junction silently disappears from the graph - which forced absurd detours (Crewe to
 *    Liverpool via Northwich and Chester).
 *
 * 2. The search runs over (node, arriving line) states with a penalty for changing line
 *    code, so the router cannot hop between parallel lines for trivial gains (at Crewe it
 *    used to shuttle LEC4 -> LEC6 -> LEC4 through the station throat).
 */
public final class RouteGraph {

    /** Metres of "cost" charged for each change of line code. */
    private static final int LINE_CHANGE_PENALTY = 300;

    /**
     * A single step in the line data longer than this is a gap in the survey, not track.
     *
     * <p>The data holds chords of several kilometres where it was decimated - the longest is
     * 8.6 km, and there are over ten thousand steps longer than 250 m - and a chord runs
     * straight across whatever lies between its ends, estuaries included. A route that uses
     * one is drawn across open water and picks up stations that are merely near the chord,
     * which is what happened on the Carlisle to Derby run. Such a step now costs a detour's
     * worth of distance, so it is used only when nothing else gets through.
     */
    private static final int DATA_GAP_METRES = 1000;
    private static final int DATA_GAP_PENALTY = 30000;

    public final RailData data;

    /** Private copy of the track geometry: junction vertices are inserted here, never in
     *  RailData.parts, which is what the map draws. */
    private final ArrayList<RailData.Part> parts = new ArrayList<>();

    private int nodeCount;
    private float[] nx = new float[1 << 15], ny = new float[1 << 15];
    private int[] first = new int[1 << 15];
    private int[] eTo = new int[1 << 17], eLen = new int[1 << 17], eLine = new int[1 << 17], eNext = new int[1 << 17];
    private int edgeCount;

    private final HashMap<Long, Integer> index = new HashMap<>(1 << 17);
    private final ArrayList<String> lineNames = new ArrayList<>();
    private final ArrayList<float[]> junctionLinks = new ArrayList<>();

    public static RouteGraph build(RailData d) {
        RouteGraph g = new RouteGraph(d);
        g.insertJunctions();
        g.buildEdges();
        g.linkJunctions();
        return g;
    }

    private RouteGraph(RailData data) {
        this.data = data;
        Arrays.fill(first, -1);
        for (RailData.Part src : data.parts) {
            RailData.Part copy = new RailData.Part();
            copy.code = src.code;
            copy.line = src.line;
            copy.status = src.status;
            copy.start = src.start;
            copy.end = src.end;
            copy.unit = src.unit;
            copy.minX = src.minX;
            copy.minY = src.minY;
            copy.maxX = src.maxX;
            copy.maxY = src.maxY;
            copy.length = src.length;
            for (RailData.Pt p : src.pts) copy.pts.add(new RailData.Pt(p.x, p.y));
            parts.add(copy);
        }
    }

    // ------------------------------------------------------- junction vertices

    private void insertJunctions() {
        // Junction waypoints are grouped by POSITION, but the two sides of a connection
        // are not always at identical coordinates: Kirkby's "Connection to WKL2" and
        // "Connection to WJK" are six metres apart, so an exact-coordinate key put them
        // in separate groups and the through route was never built. Cluster by proximity
        // instead, which joins them while leaving genuinely separate junctions alone.
        ArrayList<ArrayList<RailData.Wpt>> buckets = new ArrayList<>();
        // always build the network from the dataset as loaded: user edits only
        // affect labels, never the topology the router depends on
        java.util.List<RailData.Wpt> jnSrc =
                data.baseWpts.isEmpty() ? data.wpts : data.baseWpts;
        for (RailData.Wpt w : jnSrc) {
            if (!"G02".equals(w.group)) continue;
            ArrayList<RailData.Wpt> hit = null;
            for (ArrayList<RailData.Wpt> list : buckets) {
                RailData.Wpt first = list.get(0);
                if (Math.hypot(first.x - w.x, first.y - w.y) <= 25f) {
                    hit = list;
                    break;
                }
            }
            if (hit == null) {
                hit = new ArrayList<>(2);
                buckets.add(hit);
            }
            hit.add(w);
        }

        ArrayList<ArrayList<float[]>> inserts = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i++) inserts.add(null);
        ArrayList<ArrayList<float[]>> groups = new ArrayList<>();

        for (ArrayList<RailData.Wpt> group : buckets) {
            ArrayList<float[]> projections = new ArrayList<>();
            for (RailData.Wpt w : group) {
                String line = w.line.split("_")[0];
                int bestPart = -1, bestSeg = -1;
                float bestT = 0f, bestD = 150f;
                float bestPx = 0f, bestPy = 0f;
                for (int pi = 0; pi < parts.size(); pi++) {
                    RailData.Part p = parts.get(pi);
                    if (!p.line.equals(line)) continue;
                    for (int si = 1; si < p.pts.size(); si++) {
                        RailData.Pt a = p.pts.get(si - 1);
                        RailData.Pt b = p.pts.get(si);
                        float dx = b.x - a.x, dy = b.y - a.y;
                        float l2 = dx * dx + dy * dy;
                        if (l2 <= 0f) continue;
                        float tt = ((w.x - a.x) * dx + (w.y - a.y) * dy) / l2;
                        if (tt < 0f) tt = 0f; else if (tt > 1f) tt = 1f;
                        float px = a.x + tt * dx, py = a.y + tt * dy;
                        float d = (float) Math.hypot(w.x - px, w.y - py);
                        if (d < bestD) {
                            bestD = d;
                            bestPart = pi;
                            bestSeg = si;
                            bestT = tt;
                            bestPx = px;
                            bestPy = py;
                        }
                    }
                }
                if (bestPart >= 0) {
                    ArrayList<float[]> list = inserts.get(bestPart);
                    if (list == null) {
                        list = new ArrayList<>();
                        inserts.set(bestPart, list);
                    }
                    // insert the PROJECTION so the drawn line never steps off the track
                    list.add(new float[]{bestSeg, bestT, bestPx, bestPy});
                    projections.add(new float[]{bestPx, bestPy, lineIndex(line)});
                }
            }
            if (projections.size() >= 2) groups.add(projections);
            StringBuilder names = new StringBuilder();
            for (RailData.Wpt w : group) {
                if (names.length() > 0) names.append(" + ");
                names.append(w.line).append('/').append(w.name);
            }
            if (names.indexOf("Kirkby") >= 0 || names.indexOf("WKL2") >= 0
                    || names.indexOf("WJK") >= 0) {
                android.util.Log.d("RouteDbg", "cluster " + names + " members=" + group.size()
                        + " projections=" + projections.size());
            }
            for (float[] q : projections) {
                if (Math.hypot(q[0] - 334152f, q[1] - 393207f) < 400f) {
                    StringBuilder sb = new StringBuilder();
                    for (RailData.Wpt w : group) {
                        if (sb.length() > 0) sb.append(" + ");
                        sb.append(w.line).append('/').append(w.name);
                    }
                    android.util.Log.d("RouteDbg", "Sandhills cluster " + sb
                            + " proj " + Math.round(q[0]) + "," + Math.round(q[1])
                            + " line=" + lineNames.get((int) q[2]));
                    break;
                }
            }
        }

        for (int pi = 0; pi < inserts.size(); pi++) {
            ArrayList<float[]> list = inserts.get(pi);
            if (list == null) continue;
            list.sort((a, b) -> a[0] != b[0] ? Float.compare(a[0], b[0]) : Float.compare(a[1], b[1]));
            RailData.Part p = parts.get(pi);
            ArrayList<RailData.Pt> out = new ArrayList<>(p.pts.size() + list.size());
            int ri = 0;
            for (int si = 0; si < p.pts.size(); si++) {
                out.add(p.pts.get(si));
                while (ri < list.size() && (int) list.get(ri)[0] == si + 1) {
                    out.add(new RailData.Pt(list.get(ri)[2], list.get(ri)[3]));
                    ri++;
                }
            }
            p.pts.clear();
            p.pts.addAll(out);
        }

        // the two lines meet at slightly different projected points now, so join them
        for (ArrayList<float[]> projections : groups) {
            float[] first = projections.get(0);
            for (int i = 1; i < projections.size(); i++) {
                float[] q = projections.get(i);
                float d = (float) Math.hypot(q[0] - first[0], q[1] - first[1]);
                // Always try to link, however close the two projections are. Nodes are
                // keyed to a 1 m grid, so two points a few centimetres apart can round to
                // DIFFERENT nodes; the old "near enough to merge" assumption therefore
                // left junctions disconnected. linkJunctions() drops the link if both
                // ends round to the same node, so this cannot create duplicates.
                if (d < 200f) {
                    junctionLinks.add(new float[]{first[0], first[1], q[0], q[1], first[2]});
                }
            }
        }
    }

    /** Add the short connectors between the two sides of each junction. */
    private void linkJunctions() {
        android.util.Log.d("RouteDbg", "junction links: " + junctionLinks.size());
        for (float[] l : junctionLinks) {
            if (Math.hypot(l[0] - 334152f, l[1] - 393207f) < 400f) {
                android.util.Log.d("RouteDbg", "Sandhills link " + Math.round(l[0]) + ","
                        + Math.round(l[1]) + " -> " + Math.round(l[2]) + "," + Math.round(l[3])
                        + " len=" + Math.round(Math.hypot(l[2] - l[0], l[3] - l[1])));
            }
            if (Math.hypot(l[0] - 340160f, l[1] - 399330f) < 100f) {
                android.util.Log.d("RouteDbg", "Kirkby link " + Math.round(l[0]) + ","
                        + Math.round(l[1]) + " -> " + Math.round(l[2]) + "," + Math.round(l[3]));
            }
            int a = nodeFor(l[0], l[1]);
            int b = nodeFor(l[2], l[3]);
            if (a == b) continue;
            int len = Math.max(1, Math.round((float) Math.hypot(l[2] - l[0], l[3] - l[1])));
            int li = (int) l[4];
            addDirected(a, b, len, li);
            addDirected(b, a, len, li);
        }
    }

    // --------------------------------------------------------------- vertices

    private void buildEdges() {
        for (RailData.Part p : parts) {
            if (p.pts.size() < 2) continue;
            int li = lineIndex(p.line);
            int prev = -1;
            for (int pi = 0; pi < p.pts.size(); pi++) {
                RailData.Pt pt = p.pts.get(pi);
                int id = nodeFor(pt.x, pt.y);
                if (prev >= 0 && prev != id) {
                    RailData.Pt q = p.pts.get(pi - 1);
                    int len = Math.max(1, Math.round((float) Math.hypot(pt.x - q.x, pt.y - q.y)));
                    addEdge(prev, id, len, li);
                }
                prev = id;
            }
        }
    }

    private int nodeFor(float x, float y) {
        int rx = Math.round(x), ry = Math.round(y);
        long k = key(rx, ry);
        Integer id = index.get(k);
        if (id != null) return id;
        id = nodeCount++;
        if (id >= nx.length) {
            int n = nx.length * 2;
            nx = Arrays.copyOf(nx, n);
            ny = Arrays.copyOf(ny, n);
            first = Arrays.copyOf(first, n);
            Arrays.fill(first, id, n, -1);
        }
        nx[id] = rx;
        ny[id] = ry;
        first[id] = -1;
        index.put(k, id);
        return id;
    }

    private static long key(int x, int y) {
        return ((long) x << 32) ^ (y & 0xFFFFFFFFL);
    }

    private void addEdge(int a, int b, int len, int line) {
        if (edgeCount + 2 > eTo.length) {
            int n = eTo.length * 2;
            eTo = Arrays.copyOf(eTo, n);
            eLen = Arrays.copyOf(eLen, n);
            eLine = Arrays.copyOf(eLine, n);
            eNext = Arrays.copyOf(eNext, n);
        }
        eTo[edgeCount] = b; eLen[edgeCount] = len; eLine[edgeCount] = line; eNext[edgeCount] = first[a];
        first[a] = edgeCount++;
        eTo[edgeCount] = a; eLen[edgeCount] = len; eLine[edgeCount] = line; eNext[edgeCount] = first[b];
        first[b] = edgeCount++;
    }

    private int lineIndex(String name) {
        int i = lineNames.indexOf(name);
        if (i < 0) {
            lineNames.add(name);
            i = lineNames.size() - 1;
        }
        return i;
    }

    public float nodeX(int i) { return nx[i]; }

    public float nodeY(int i) { return ny[i]; }

    /**
     * Graph nodes within radius of a point, nearest first.
     *
     * A station can exist twice, once on each side of a buffer stop - Ormskirk is the
     * example, its two platforms recorded under SJO2 and FCO two metres apart. Picking
     * the single nearest node may choose the side that is only reachable the long way
     * round, so routing asks for the candidates and keeps whichever gives the shorter
     * leg.
     */
    public int[] nodesNear(float x, float y, float radius) {
        ArrayList<Integer> hits = new ArrayList<>();
        ArrayList<Float> dists = new ArrayList<>();
        for (int i = 0; i < nx.length; i++) {
            float dx = nx[i] - x, dy = ny[i] - y;
            float d2 = dx * dx + dy * dy;
            if (d2 <= radius * radius) {
                hits.add(i);
                dists.add(d2);
            }
        }
        Integer[] order = new Integer[hits.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> Float.compare(dists.get(a), dists.get(b)));
        int[] out = new int[order.length];
        for (int i = 0; i < order.length; i++) out[i] = hits.get(order[i]);
        return out;
    }

    public int nearestNode(float x, float y) {
        int best = -1;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < nodeCount; i++) {
            float dx = nx[i] - x, dy = ny[i] - y;
            float d = dx * dx + dy * dy;
            if (d < bestD) { bestD = d; best = i; }
        }
        return best;
    }

    // ------------------------------------------------------- snapping to track

    public static final class Snap {
        public int node = -1;
        public float x, y;
        public String line = "";
        public float offTrack;      // metres from the tapped point to the track
    }

    /**
     * Snap an arbitrary point onto the nearest piece of track (nearest point on a segment,
     * not the nearest vertex - polylines are sparse, some lines every ~1 km) and insert a
     * graph node there so the route ends exactly where the user tapped, on the right line.
     */
    public Snap snapToNetwork(float x, float y) {
        Snap best = null;
        int bestEdge = -1;
        float bestT = 0f;
        for (int e = 0; e < edgeCount; e += 2) {
            int a = eTo[e ^ 1], b = eTo[e];
            float ax = nx[a], ay = ny[a], bx = nx[b], by = ny[b];
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            if (l2 <= 0f) continue;
            float t = ((x - ax) * dx + (y - ay) * dy) / l2;
            if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
            float px = ax + t * dx, py = ay + t * dy;
            float d = (float) Math.hypot(x - px, y - py);
            if (best == null || d < best.offTrack) {
                best = new Snap();
                best.offTrack = d;
                best.x = px;
                best.y = py;
                best.line = lineNames.get(eLine[e]);
                bestEdge = e;
                bestT = t;
            }
        }
        if (best == null) return null;
        best.node = splitEdge(bestEdge, bestT);
        best.x = nx[best.node];
        best.y = ny[best.node];
        return best;
    }

    /** Snap only onto one named line (used when dragging the route, so it stays on that line). */
    public Snap snapToNetworkOnLine(float x, float y, String line) {
        if (line == null || line.isEmpty()) return snapToNetwork(x, y);
        Snap best = null;
        int bestEdge = -1;
        float bestT = 0f;
        for (int e = 0; e < edgeCount; e += 2) {
            if (!line.equals(lineNames.get(eLine[e]))) continue;
            int a = eTo[e ^ 1], b = eTo[e];
            float ax = nx[a], ay = ny[a], bx = nx[b], by = ny[b];
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            if (l2 <= 0f) continue;
            float t = ((x - ax) * dx + (y - ay) * dy) / l2;
            if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
            float px = ax + t * dx, py = ay + t * dy;
            float d = (float) Math.hypot(x - px, y - py);
            if (best == null || d < best.offTrack) {
                best = new Snap();
                best.offTrack = d;
                best.x = px;
                best.y = py;
                best.line = line;
                bestEdge = e;
                bestT = t;
            }
        }
        if (best == null || best.offTrack > 400f) return snapToNetwork(x, y);
        best.node = splitEdge(bestEdge, bestT);
        best.x = nx[best.node];
        best.y = ny[best.node];
        return best;
    }

    /** Split edge e at parameter t, returning the id of the node created on it. */
    private int splitEdge(int e, float t) {
        int b = eTo[e], a = eTo[e ^ 1];
        float ax = nx[a], ay = ny[a], bx = nx[b], by = ny[b];
        float px = ax + t * (bx - ax), py = ay + t * (by - ay);
        int id = nodeFor(px, py);
        if (id == a || id == b) return id;          // rounding collapsed onto an end
        int li = eLine[e];
        int len1 = Math.max(1, Math.round((float) Math.hypot(px - ax, py - ay)));
        int len2 = Math.max(1, Math.round((float) Math.hypot(bx - px, by - py)));
        eTo[e] = id; eLen[e] = len1;                // a -> id
        eTo[e ^ 1] = id; eLen[e ^ 1] = len2;        // b -> id
        addDirected(id, b, len2, li);
        addDirected(id, a, len1, li);
        return id;
    }

    private void addDirected(int from, int to, int len, int line) {
        if (edgeCount + 1 > eTo.length) {
            int n = eTo.length * 2;
            eTo = Arrays.copyOf(eTo, n);
            eLen = Arrays.copyOf(eLen, n);
            eLine = Arrays.copyOf(eLine, n);
            eNext = Arrays.copyOf(eNext, n);
        }
        eTo[edgeCount] = to; eLen[edgeCount] = len; eLine[edgeCount] = line; eNext[edgeCount] = first[from];
        first[from] = edgeCount++;
    }
    // ----------------------------------------------------------------- route

    public static final class Leg {
        public String line;
        public int fromIndex, toIndex;
        public float metres;
    }

    public static final class Junction {
        public int index;
        public String fromLine, toLine;
        public int turnDegrees;
        public String towards;
        public float remaining;
    }

    public static final class Route {
        public int[] nodes = new int[0];
        public int[] edges = new int[0];
        public float[] cum = new float[0];
        public float total;
        public String[] lines = new String[0];
        public final ArrayList<Leg> legs = new ArrayList<>();
        public final ArrayList<Junction> junctions = new ArrayList<>();
        public int viaIndex = -1;
        public boolean requiresReversal;
        /** Cumulative distance at each stop boundary: [0, end of leg 1, ... , total]. */
        public float[] stopCum = new float[0];
        public String startName = "", endName = "";
    }

    /** Cost added when the route would need a change of direction (a reversal). */
    private static final int REVERSAL_PENALTY = 50000;
    public static final java.util.ArrayList<String> DEBUG_BANS = new java.util.ArrayList<>();

    /**
     * Route between two nodes, preferring paths that never require the train to reverse.
     * A reversal is only allowed when no reversal-free path exists at all.
     */
    public Route route(int from, int to) {
        java.util.HashSet<Long> banned = new java.util.HashSet<>();
        Route first = null;
        for (int attempt = 0; attempt < 8; attempt++) {
            Route r = routeInternal(from, to, banned, attempt > 0);
            if (r == null) break;
            int bad = firstReversalNode(r);
            if (bad < 0) return r;              // no reversal needed

            // No automatic exemptions: a change of ends must be asked for explicitly.
            if (first == null) first = r;
            // Forbid only the sharp transition (and its mirror), so the rest of the
            // junction - including the straight-through route - stays usable.
            // The reversal is usually "roll past the junction then swing onto a chord", so the
            // transition that must be forbidden is the line change, not the node we flagged.
            int pivot = bad;
            for (int j = bad; j < Math.min(r.nodes.length - 1, bad + 12); j++) {
                String a1 = r.lines[j], b1 = r.lines[j + 1];
                if (a1 != null && b1 != null && !a1.equals(b1)) {
                    double turn = turnAt(r, j);
                    if (Math.abs(turn) > 120) { pivot = j; break; }
                }
            }
            int eIn = r.edges[pivot];
            int eOut = r.edges[pivot + 1];
            if (eIn < 0 || eOut < 0) break;
            banned.add(((long) eIn << 32) | (eOut & 0xFFFFFFFFL));
            banned.add(((long) (eOut ^ 1) << 32) | ((eIn ^ 1) & 0xFFFFFFFFL));
            DEBUG_BANS.add("ban turn " + eIn + "->" + eOut + " at (" + Math.round(nx[r.nodes[pivot]])
                    + "," + Math.round(ny[r.nodes[pivot]]) + ") turn " + turnAt(r, pivot)
                    + " lines " + r.lines[pivot] + "->" + r.lines[pivot + 1]);
        }
        if (first != null) first.requiresReversal = true;
        return first;                            // reversal unavoidable: keep the original
    }

    /** Index in the path where the train would have to reverse, or -1. */
    public int firstReversal(Route r) {
        return firstReversalNode(r);
    }

    /** Shortest route allowing changes of ends (penalised), flagged as requiring one. */
    public Route routeAllowReversal(int from, int to) {
        Route r = routeInternal(from, to, new java.util.HashSet<Long>(), true);
        if (r != null) r.requiresReversal = true;
        return r;
    }

    /** Point on the path at a given cumulative distance (interpolated between nodes). */
    private float[] pointAt(Route r, float target) {
        int last = r.nodes.length - 1;
        if (target <= 0f) return new float[]{nx[r.nodes[0]], ny[r.nodes[0]]};
        if (target >= r.total) return new float[]{nx[r.nodes[last]], ny[r.nodes[last]]};
        for (int i = 1; i < r.nodes.length; i++) {
            if (r.cum[i] >= target) {
                float seg = r.cum[i] - r.cum[i - 1];
                float t = seg <= 0f ? 0f : (target - r.cum[i - 1]) / seg;
                float ax = nx[r.nodes[i - 1]], ay = ny[r.nodes[i - 1]];
                float bx = nx[r.nodes[i]], by = ny[r.nodes[i]];
                return new float[]{ax + t * (bx - ax), ay + t * (by - ay)};
            }
        }
        return new float[]{nx[r.nodes[last]], ny[r.nodes[last]]};
    }

    private static double bearingDeg(float ax, float ay, float bx, float by) {
        return Math.toDegrees(Math.atan2(bx - ax, by - ay));
    }

    /**
     * Index in the path where the train would have to reverse, or -1.
     * Direction is sampled a fixed distance either side (interpolated, so sparse polylines
     * with 1 km node spacing cannot hide a 200 m shunt).
     */
    /** Signed direction change at node i, in degrees (|d| > 150 means a change of ends). */
    public double turnAtNode(Route r, int i) {
        final float W = 120f;
        float[] back = pointAt(r, r.cum[i] - W);
        float[] here = pointAt(r, r.cum[i]);
        float[] fwd = pointAt(r, r.cum[i] + W);
        double in = bearingDeg(back[0], back[1], here[0], here[1]);
        double out = bearingDeg(here[0], here[1], fwd[0], fwd[1]);
        double d = out - in;
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        return d;
    }

    /**
     * Index where the train would have to change ends, or -1.
     * Two tests, because shunts are often a curve rather than one sharp corner:
     *   - a single near-180 degree turn, or
     *   - the path doubling back: over 500 m of travel it gains under 175 m of ground,
     *     which only happens if the train retraces its own track.
     */
    private int firstReversalNode(Route r) {
        final float W = 250f;
        for (int i = 1; i < r.nodes.length - 1; i++) {
            if (Math.abs(turnAtNode(r, i)) > 150) return i;
            float[] a1 = pointAt(r, r.cum[i] - W);
            float[] b1 = pointAt(r, r.cum[i] + W);
            double travelled = Math.min(r.cum[i] + W, r.total) - Math.max(r.cum[i] - W, 0f);
            double net = Math.hypot(b1[0] - a1[0], b1[1] - a1[1]);
            if (travelled > 2 * W * 0.9 && net < 0.35 * travelled) return i;
        }
        return -1;
    }

    private Route routeInternal(int from, int to, java.util.Set<Long> banned, boolean allowReversal) {
        if (from == to) return null;
        float[] dist = new float[edgeCount];
        int[] prev = new int[edgeCount];
        Arrays.fill(dist, Float.MAX_VALUE);
        Arrays.fill(prev, -1);
        PriorityQueue<long[]> pq = new PriorityQueue<>((a, b) -> Long.compare(a[0], b[0]));

        for (int e = first[from]; e >= 0; e = eNext[e]) {
            float c = eLen[e] + (eLen[e] > DATA_GAP_METRES ? DATA_GAP_PENALTY : 0f);
            if (c < dist[e]) {
                dist[e] = c;
                prev[e] = -1;
                pq.add(new long[]{(long) (c * 10f), e});
            }
        }

        int goal = -1;
        while (!pq.isEmpty()) {
            long[] top = pq.poll();
            int e = (int) top[1];
            float c = top[0] / 10f;
            if (c > dist[e] + 0.01f) continue;
            int v = eTo[e];
            if (v == to) { goal = e; break; }
            for (int f = first[v]; f >= 0; f = eNext[f]) {
                if (f == (e ^ 1)) continue;                       // never double back on the same track
                if (banned.contains(((long) e << 32) | (f & 0xFFFFFFFFL))) continue;
                float nc = c + eLen[f];
                if (eLen[f] > DATA_GAP_METRES) {
                    // a chord across a gap in the survey, not a piece of railway
                    nc += DATA_GAP_PENALTY;
                }
                if (eLine[f] != eLine[e]) nc += LINE_CHANGE_PENALTY;
                if (isReversal(e, f)) {
                    if (!allowReversal) continue;
                    nc += REVERSAL_PENALTY;
                }
                if (nc < dist[f] - 0.01f) {
                    dist[f] = nc;
                    prev[f] = e;
                    pq.add(new long[]{(long) (nc * 10f), f});
                }
            }
        }
        if (goal < 0) return null;

        java.util.ArrayList<Integer> edgesRev = new java.util.ArrayList<>();
        int e = goal;
        while (e >= 0) { edgesRev.add(e); e = prev[e]; }
        java.util.Collections.reverse(edgesRev);

        Route r = new Route();
        int n = edgesRev.size() + 1;
        r.nodes = new int[n];
        r.lines = new String[n];
        r.cum = new float[n];
        r.edges = new int[n];
        r.nodes[0] = from;
        r.lines[0] = "";
        r.edges[0] = -1;
        for (int i = 0; i < edgesRev.size(); i++) {
            int ed = edgesRev.get(i);
            r.edges[i + 1] = ed;
            r.nodes[i + 1] = eTo[ed];
            r.lines[i + 1] = lineNames.get(eLine[ed]);
            r.cum[i + 1] = r.cum[i] + eLen[ed];
        }
        r.total = r.cum[n - 1];
        buildLegsAndJunctions(r);

        // Record the shape of the answer. A route that leans on a multi-kilometre step, or
        // wanders through a dozen unrelated lines, should be visible in the log rather than
        // only on the map.
        float worst = 0;
        for (int i = 1; i < n; i++) {
            float d = r.cum[i] - r.cum[i - 1];
            if (d > worst) worst = d;
        }
        StringBuilder used = new StringBuilder();
        for (Leg l : r.legs) {
            if (used.length() > 60) {
                used.append("...");
                break;
            }
            used.append(l.line).append(' ');
        }
        android.util.Log.d("RouteDbg", "route " + Math.round(r.total / 1000) + " km, "
                + r.legs.size() + " legs, longest step " + Math.round(worst) + " m, lines: "
                + used);
        return r;
    }

    /** True when continuing from edge e onto edge f would send the train back the way it came. */
    private boolean isReversal(int e, int f) {
        int u = eTo[e ^ 1];
        int v = eTo[e];
        int w = eTo[f];
        if (u == v || w == v) return false;
        double ax = nx[v] - nx[u], ay = ny[v] - ny[u];
        double bx = nx[w] - nx[v], by = ny[w] - ny[v];
        double la = Math.hypot(ax, ay), lb = Math.hypot(bx, by);
        if (la < 0.5 || lb < 0.5) return false;
        double cos = (ax * bx + ay * by) / (la * lb);
        return cos < -0.866;      // more than 150 degrees from straight ahead
    }
    private void buildLegsAndJunctions(Route r) {
        String current = null;
        Leg leg = null;
        for (int i = 1; i < r.nodes.length; i++) {
            String l = r.lines[i];
            if (l == null || l.isEmpty()) continue;
            if (!l.equals(current)) {
                if (leg != null) {
                    leg.toIndex = i - 1;
                    leg.metres = r.cum[i - 1] - r.cum[leg.fromIndex];
                }
                current = l;
                leg = new Leg();
                leg.line = l;
                leg.fromIndex = i - 1;
                r.legs.add(leg);
            }
        }
        if (leg != null) {
            leg.toIndex = r.nodes.length - 1;
            leg.metres = r.cum[r.nodes.length - 1] - r.cum[leg.fromIndex];
        }

        for (int k = 1; k < r.legs.size(); k++) {
            Leg prev = r.legs.get(k - 1), next = r.legs.get(k);
            Junction j = new Junction();
            j.index = next.fromIndex;
            j.fromLine = prev.line;
            j.toLine = next.line;
            j.remaining = r.total - r.cum[j.index];
            j.turnDegrees = turnAt(r, j.index);
            j.towards = nextStation(r, j.index);
            r.junctions.add(j);
        }
    }

    private int turnAt(Route r, int idx) {
        int before = idx, after = idx;
        while (before > 0 && r.cum[idx] - r.cum[before] < 40f) before--;
        while (after < r.nodes.length - 1 && r.cum[after] - r.cum[idx] < 40f) after++;
        if (before == idx || after == idx) return 0;
        double in = bearing(r.nodes[before], r.nodes[idx]);
        double out = bearing(r.nodes[idx], r.nodes[after]);
        double d = out - in;
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        return (int) Math.round(d);
    }

    private double bearing(int a, int b) {
        double dx = nx[b] - nx[a], dy = ny[b] - ny[a];
        return Math.toDegrees(Math.atan2(dx, dy));
    }

    private String nextStation(Route r, int idx) {
        for (int i = idx + 1; i < r.nodes.length; i++) {
            if (r.cum[i] - r.cum[idx] < 100f) continue;
            String s = stationNear(nx[r.nodes[i]], ny[r.nodes[i]], 260f);
            if (s != null) return s;
        }
        return "";
    }

    private String stationNear(float x, float y, float radius) {
        String best = null;
        float bestD = radius * radius;
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;
            float dx = w.x - x, dy = w.y - y;
            float d = dx * dx + dy * dy;
            if (d < bestD) { bestD = d; best = w.name; }
        }
        return best;
    }

    public Route concat(Route a, Route b) {
        Route r = new Route();
        int n = a.nodes.length + b.nodes.length - 1;
        r.nodes = new int[n];
        r.lines = new String[n];
        r.cum = new float[n];
        for (int i = 0; i < a.nodes.length; i++) {
            r.nodes[i] = a.nodes[i];
            r.lines[i] = a.lines[i];
            r.cum[i] = a.cum[i];
        }
        int off = a.nodes.length - 1;
        for (int i = 1; i < b.nodes.length; i++) {
            r.nodes[off + i] = b.nodes[i];
            r.lines[off + i] = b.lines[i];
            r.cum[off + i] = a.total + b.cum[i];
        }
        r.total = a.total + b.total;
        r.viaIndex = a.nodes.length - 1;
        buildLegsAndJunctions(r);
        return r;
    }
}
