package uk.co.rg21.mileposts.mod;

import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * The detailed track geometry: every running line, loop and siding, at building-level accuracy.
 *
 * <p>The app's line data has one line per route, which is what routing and chainage need. This
 * is the other half of the picture - 48,900 individual tracks simplified to about a metre and
 * stored as delta-encoded whole metres, so the whole network fits in three megabytes.
 *
 * <p>Geometry is decoded on demand from a 2 km grid index rather than loaded into objects:
 * only the tracks in view are touched, and only while zoomed in far enough for them to be
 * distinguishable.
 */
public final class TrackDetail {

    /**
     * Receives one decoded polyline in dataset grid metres, with the road it belongs to:
     * a class index for naming it, and a weight for drawing it.
     */
    public interface Sink {
        void line(float[] xs, float[] ys, int n, int cls, int weight);
    }

    /** Track classifications, in the order the asset stores them; index 0 is unknown. */
    public static final String[] CLASS_NAMES = {
        "Unknown road",
        "Up Main Fast", "Up Slow", "Up Goods", "Up Single", "Up Loop", "Up Terminal",
        "Up Crossover", "Up Other", "Up Siding",
        "Down Main Fast", "Down Slow", "Down Goods", "Down Single", "Down Loop",
        "Down Terminal", "Down Crossover", "Down Other", "Down Siding",
        "Reversible Main Fast", "Reversible Slow", "Reversible Goods", "Reversible Single",
        "Reversible Loop", "Reversible Terminal", "Reversible Crossover",
        "Reversible Other", "Reversible Siding",
    };

    private byte[] data;
    private int originX, originY;
    /** Vertex units per metre: 4 means the geometry is held in quarter metres. */
    private int unitsPerMetre = 1;
    private int count;
    private int blobStart;
    private int cell, gridX0, gridY0, cols, rows;
    private int[] bbox;        // 4 per polyline, relative metres
    private int[] offsets;     // 1 per polyline, into the vertex blob
    private int[] cellStart;   // CSR offsets into cellItems
    private int[] cellItems;
    private int[] seen;        // stamp per polyline, so a track spanning cells is drawn once
    private byte[] classOf;    // class index per polyline
    private byte[] weightOf;   // 2 running line, 1 ordinary, 0 siding or yard
    private int stamp;
    private boolean loaded;

    private float[] xs = new float[256];
    private float[] ys = new float[256];

    public boolean load(AssetManager assets, String name) {
        try (InputStream in = assets.open(name)) {
            return load(readAll(in));
        } catch (IOException e) {
            android.util.Log.w("TrackDetail", "no " + name + ": " + e);
            return false;
        }
    }

    /** Parse an asset already in memory; separate so the format can be tested off-device. */
    boolean load(byte[] bytes) {
        data = bytes;
        if (data.length < 32 || data[0] != 'R' || data[1] != 'G' || data[2] != 'T' || data[3] != 'M') {
            android.util.Log.w("TrackDetail", "not a track detail file");
            return false;
        }
        // Every length in the header is checked against the bytes actually present before
        // it is used. A half-written or truncated asset is a thing that happens - a cancelled
        // copy, a corrupt download - and reading past the end of it threw out of the render
        // call rather than leaving the map without detail.
        try {
            int p = 4 + 4;                                   // magic and version
            if (!have(p, 4)) return false;
            unitsPerMetre = readInt(p);                      // vertices are stored in these
            if (unitsPerMetre <= 0) unitsPerMetre = 1;
            if (!have(p + 4, 8)) return false;
            originX = readInt(p + 4);
            originY = readInt(p + 8);
            p += 12;
            if (!have(p, 4)) return false;
            count = readInt(p);
            p += 4;
            if (count <= 0 || count > 2_000_000) return false;
            if (!have(p, count * 16)) return false;
            bbox = new int[count * 4];
            for (int i = 0; i < count * 4; i++) bbox[i] = readInt(p + i * 4);
            p += count * 16;
            if (!have(p, count * 4)) return false;
            offsets = new int[count];
            for (int i = 0; i < count; i++) offsets[i] = readInt(p + i * 4);
            p += count * 4;
            if (!have(p, 4)) return false;
            int blobBytes = readInt(p);
            p += 4;
            blobStart = p;
            if (blobBytes < 0 || !have(p, blobBytes)) return false;
            p += blobBytes;
            if (!have(p, 20)) return false;
            cell = readInt(p);
            gridX0 = readInt(p + 4);
            gridY0 = readInt(p + 8);
            cols = readInt(p + 12);
            rows = readInt(p + 16);
            p += 20;
            if (cell <= 0 || cols <= 0 || rows <= 0 || cols > 100_000 || rows > 100_000) {
                return false;
            }
            long cellsLong = (long) cols * (long) rows;
            if (cellsLong > 20_000_000L) return false;
            int cells = (int) cellsLong;
            if (!have(p, (cells + 1) * 4)) return false;
            cellStart = new int[cells + 1];
            for (int i = 0; i <= cells; i++) cellStart[i] = readInt(p + i * 4);
            p += (cells + 1) * 4;
            int items = cellStart[cells];
            if (items < 0 || !have(p, items * 4)) return false;
            cellItems = new int[items];
            for (int i = 0; i < items; i++) cellItems[i] = readInt(p + i * 4);
            p += items * 4;
            if (!have(p, count * 2)) return false;
            classOf = new byte[count];
            weightOf = new byte[count];
            System.arraycopy(data, p, classOf, 0, count);
            System.arraycopy(data, p + count, weightOf, 0, count);
            seen = new int[count];
            stamp = 0;
            loaded = true;
        } catch (RuntimeException e) {
            android.util.Log.w("TrackDetail", "asset could not be read: " + e);
            loaded = false;
            return false;
        }
        android.util.Log.d("TrackDetail", "loaded " + count + " tracks, "
                + (cellStart.length - 1) + " cells, " + cellItems.length + " references");
        return true;
    }

    /** Temporary: report what the class arrays actually hold. */
    void debugClasses() {
        int nonZero = 0;
        java.util.Map<Integer, Integer> hist = new java.util.TreeMap<>();
        for (int i = 0; i < count; i++) {
            int c = classOf[i];
            if (c != 0) nonZero++;
            hist.merge(c, 1, Integer::sum);
        }
        System.out.println("nonZeroClasses=" + nonZero + " of " + count + " histogram=" + hist);
    }

    /** True when the loaded bytes really do extend to this offset and length. */
    private boolean have(int offset, int bytes) {
        return offset >= 0 && bytes >= 0 && (long) offset + bytes <= data.length;
    }

    public boolean isLoaded() {
        return loaded;
    }

    public int count() {
        return count;
    }

    /** Every track whose extent touches the box, each one only once. */
    public void linesIn(float x0, float y0, float x1, float y1, Sink sink) {
        if (!loaded) return;
        int c0 = Math.max(0, (int) ((x0 - originX - gridX0) / cell));
        int c1 = Math.min(cols - 1, (int) ((x1 - originX - gridX0) / cell));
        int r0 = Math.max(0, (int) ((y0 - originY - gridY0) / cell));
        int r1 = Math.min(rows - 1, (int) ((y1 - originY - gridY0) / cell));
        if (c0 > c1 || r0 > r1) return;
        stamp++;
        if (stamp == Integer.MAX_VALUE) {
            java.util.Arrays.fill(seen, 0);
            stamp = 1;
        }
        for (int r = r0; r <= r1; r++) {
            int rowBase = r * cols;
            for (int c = c0; c <= c1; c++) {
                int ci = rowBase + c;
                int from = cellStart[ci], to = cellStart[ci + 1];
                for (int k = from; k < to; k++) {
                    int i = cellItems[k];
                    if (seen[i] == stamp) continue;
                    seen[i] = stamp;
                    // bbox check: the grid is coarse, the track may sit in a corner
                    int bx0 = bbox[i * 4], by0 = bbox[i * 4 + 1];
                    int bx1 = bbox[i * 4 + 2], by1 = bbox[i * 4 + 3];
                    if (originX + bx1 < x0 || originX + bx0 > x1) continue;
                    if (originY + by1 < y0 || originY + by0 > y1) continue;
                    int n = decode(i);
                    if (n >= 2) sink.line(xs, ys, n, classOf[i], weightOf[i]);
                }
            }
        }
    }

    /**
     * The road nearest a point: its class name, or null when nothing is close enough to
     * be sure or when two different roads are too near to tell apart.
     *
     * <p>Two tracks on a plain double line are about 3.4 m apart, which is at the edge of
     * what a phone's fix can resolve. Rather than guess when the choice is marginal, this
     * returns null and the caller shows nothing.
     */
    public String trackNameAt(float x, float y, float maxDist, float margin) {
        return trackUnder(x, y, maxDist, margin, null);
    }

    /**
     * The road under a point, and where that road actually is.
     *
     * @param outXY receives the nearest point on the named road, in dataset grid metres, so
     *              the marker can be put on the track it is really on rather than on the
     *              centre line the app routes by
     * @return the road's name, or null when nothing is close enough or two roads are too
     *         near each other to tell apart
     */
    public String trackUnder(float x, float y, float maxDist, float margin, float[] outXY) {
        return trackUnder(x, y, maxDist, margin, outXY, Float.NaN);
    }

    /**
     * The road under a point, told apart from its neighbour by the direction of travel.
     *
     * <p>Two tracks on a plain double line are about 3.4 m apart, which is finer than a
     * phone's fix can resolve, so nearest-wins picks the wrong road about half the time.
     * Britain runs on the left, so of two roads running together the one to the left of
     * the way the train is going is the one it is on - which is what makes "we are on the
     * Up Main" answerable even when the fix is midway between the two.
     *
     * @param travelDeg direction of travel in degrees from true north; NaN keeps the old
     *                  behaviour and refuses when two roads are too close to separate
     */
    public String trackUnder(float x, float y, float maxDist, float margin, float[] outXY,
                             float travelDeg) {
        return trackUnder(x, y, maxDist, margin, outXY, travelDeg, null, false);
    }

    public String trackUnder(float x, float y, float maxDist, float margin, float[] outXY,
                             float travelDeg, String preferred) {
        return trackUnder(x, y, maxDist, margin, outXY, travelDeg, preferred, false);
    }

    /** Two neighbouring tracks further apart than this belong to separate formations. */
    private static final float FORMATION_GAP = 7f;
    /**
     * How far either side the rest of the formation is looked for, whatever the fix's own
     * accuracy: on a four-track railway paired by use the line that settles the direction can
     * be ten metres or more across from the one we are on.
     */
    private static final float FORMATION_REACH = 25f;
    /** cos 35 degrees: a track turned further than this from our way is not one we run along. */
    private static final float PARALLEL_COS = 0.819f;
    /** How much nearer another road of our direction must be before the answer leaves ours. */
    private static final float KEEP_MARGIN = 1.0f;

    /**
     * The road under the train.
     *
     * <p>Distances are measured to the tracks' segments, not their vertices. The geometry is
     * simplified, so on plain line the vertices are typically 40 m apart and often hundreds;
     * measuring to the nearest vertex put the right track twenty metres away while the
     * neighbour happened to have one alongside, and in the gaps neither was found at all.
     *
     * <p>With a direction of travel the choice is made in two steps:
     * <ol>
     * <li>Which way we are going, Up or Down. The running lines alongside us are put in order
     *     across the formation, and Britain runs on the left, so the leftmost Up or Down line
     *     of the formation is one of ours. This holds on double track and on four tracks
     *     whether they are paired by direction or by use, and it does not depend on the fix
     *     being good: it only needs the tracks to be in range.</li>
     * <li>Which of our direction's lines. On double track there is only one. On four tracks
     *     there are two, a few metres apart, and the one nearer the fix is taken - with a
     *     little preference for the road already shown, so that scatter does not flick the
     *     badge between them.</li>
     * </ol>
     * Each track is measured sideways in its own direction rather than the train's, so the
     * order across the formation stays right on curves where the measured heading lags.
     *
     * @param preferred     the road currently shown, or null
     * @param preferRunning kept for callers; running lines are always preferred when present
     */
    public String trackUnder(float x, float y, float maxDist, float margin, float[] outXY,
                             float travelDeg, String preferred, boolean preferRunning) {
        if (!loaded) return null;

        float reach = Math.max(maxDist, FORMATION_REACH);
        int cap = 256;
        int[] idx = new int[cap];
        float[] dist = new float[cap];
        float[] px = new float[cap];
        float[] py = new float[cap];
        float[] ux = new float[cap];
        float[] uy = new float[cap];
        int found = gatherRoads(x, y, reach, idx, dist, px, py, ux, uy);
        if (found == 0) return null;

        int nearest = 0;
        for (int i = 1; i < found; i++) if (dist[i] < dist[nearest]) nearest = i;
        // The wider reach is only for seeing the rest of the formation; the road we name
        // must still be within the distance the caller trusts the fix to.
        if (dist[nearest] > maxDist) return null;

        int pick = nearest;
        String why = "nearest";
        if (!Float.isNaN(travelDeg)) {
            double t = Math.toRadians(travelDeg);
            float tx = (float) Math.sin(t), ty = (float) Math.cos(t);
            // The tracks running alongside us, each with its sideways offset from the fix,
            // positive to the left of the way we are going.
            int[] par = new int[found];
            float[] off = new float[found];
            int np = 0;
            for (int i = 0; i < found; i++) {
                float dot = ux[i] * tx + uy[i] * ty;
                if (Math.abs(dot) < PARALLEL_COS) continue;
                float s = dot < 0 ? -1f : 1f;
                float left = s * (ux[i] * (py[i] - y) - uy[i] * (px[i] - x));
                // insertion sort, rightmost first: there are only ever a handful
                int j = np++;
                while (j > 0 && off[j - 1] > left) {
                    off[j] = off[j - 1];
                    par[j] = par[j - 1];
                    j--;
                }
                off[j] = left;
                par[j] = i;
            }
            if (np > 0) {
                int k = 0;
                for (int j = 1; j < np; j++) if (dist[par[j]] < dist[par[k]]) k = j;
                // the formation: everything joined to the nearest track by ordinary gaps
                int lo = k, hi = k;
                while (lo > 0 && off[lo] - off[lo - 1] <= FORMATION_GAP) lo--;
                while (hi < np - 1 && off[hi + 1] - off[hi] <= FORMATION_GAP) hi++;
                // which way we are going: the leftmost Up or Down line of the formation.
                // Reversible lines say nothing about it and are passed over.
                int dir = 0;
                for (int j = hi; j >= lo && dir == 0; j--) {
                    int d = directionOf(classOf[idx[par[j]]]);
                    if (d == 1 || d == 2) dir = d;
                }
                if (dir != 0) {
                    int bestJ = -1;
                    for (int j = lo; j <= hi; j++) {
                        if (directionOf(classOf[idx[par[j]]]) != dir) continue;
                        if (bestJ < 0 || Math.abs(off[j]) < Math.abs(off[bestJ])) bestJ = j;
                    }
                    if (preferred != null && bestJ >= 0
                            && !preferred.equals(CLASS_NAMES[classOf[idx[par[bestJ]]]])) {
                        for (int j = lo; j <= hi; j++) {
                            if (directionOf(classOf[idx[par[j]]]) != dir) continue;
                            if (!preferred.equals(CLASS_NAMES[classOf[idx[par[j]]]])) continue;
                            if (Math.abs(off[j]) <= Math.abs(off[bestJ]) + KEEP_MARGIN) {
                                bestJ = j;
                                break;
                            }
                        }
                    }
                    pick = par[bestJ];
                    why = "left-of-formation (" + (hi - lo + 1) + " tracks)";
                } else {
                    // no Up or Down line here at all - a reversible single, say
                    pick = par[k];
                    why = "nearest-parallel";
                }
            }
        }

        String answer = CLASS_NAMES[classOf[idx[pick]]];
        if (outXY != null && outXY.length >= 2) {
            outXY[0] = px[pick];
            outXY[1] = py[pick];
        }
        if (lastAnswer != null && !lastAnswer.equals(answer)) {
            android.util.Log.d("RoadDbg", "CHANGE " + lastAnswer + " -> " + answer
                    + " | n=" + found + " hdg=" + Math.round(travelDeg) + " why=" + why
                    + " | nearest " + CLASS_NAMES[classOf[idx[nearest]]]
                    + " d=" + Math.round(dist[nearest] * 10f) / 10f
                    + " | picked d=" + Math.round(dist[pick] * 10f) / 10f);
        }
        lastAnswer = answer;
        return answer;
    }

    /**
     * Every road within {@code reach} of a point, measured to its segments, with the nearest
     * point on it and its direction there. A running line is where trains run; sidings,
     * loops and crossovers are not, and at a station they lie near enough to be mistaken for
     * the road under us, so they are dropped whenever a running line is in range. Nothing is
     * merged by this.
     *
     * @return how many were written into the arrays, which must all be the same length
     */
    private int gatherRoads(float x, float y, float reach, int[] idx, float[] dist,
                            float[] px, float[] py, float[] ux, float[] uy) {
        int cap = idx.length;
        int found = 0;
        int c0 = Math.max(0, (int) ((x - reach - originX - gridX0) / cell));
        int c1 = Math.min(cols - 1, (int) ((x + reach - originX - gridX0) / cell));
        int r0 = Math.max(0, (int) ((y - reach - originY - gridY0) / cell));
        int r1 = Math.min(rows - 1, (int) ((y + reach - originY - gridY0) / cell));
        stamp++;
        if (stamp == Integer.MAX_VALUE) {
            java.util.Arrays.fill(seen, 0);
            stamp = 1;
        }
        boolean runningSeen = false;
        for (int r = r0; r <= r1; r++) {
            for (int cc = c0; cc <= c1; cc++) {
                int ci = r * cols + cc;
                for (int k = cellStart[ci]; k < cellStart[ci + 1]; k++) {
                    int i = cellItems[k];
                    if (seen[i] == stamp) continue;
                    seen[i] = stamp;
                    if (classOf[i] == 0) continue;
                    int bx0 = bbox[i * 4], by0 = bbox[i * 4 + 1];
                    int bx1 = bbox[i * 4 + 2], by1 = bbox[i * 4 + 3];
                    if (originX + bx1 < x - reach || originX + bx0 > x + reach) continue;
                    if (originY + by1 < y - reach || originY + by0 > y + reach) continue;
                    int n = decode(i);
                    if (n < 1) continue;
                    float d = distanceTo(x, y, n);
                    if (d > reach) continue;
                    if (weightOf[i] >= 2) runningSeen = true;
                    if (found < cap) {
                        idx[found] = i;
                        dist[found] = d;
                        px[found] = nearestX;
                        py[found] = nearestY;
                        ux[found] = nearestUx;
                        uy[found] = nearestUy;
                        found++;
                    }
                }
            }
        }
        if (runningSeen) {
            int w = 0;
            for (int i = 0; i < found; i++) {
                if (weightOf[idx[i]] < 2) continue;
                idx[w] = idx[i];
                dist[w] = dist[i];
                px[w] = px[i];
                py[w] = py[i];
                ux[w] = ux[i];
                uy[w] = uy[i];
                w++;
            }
            found = w;
        }
        return found;
    }

    /** One road of the formation beside the train, as offered for calibration. */
    public static final class FormationRoad {
        /** The road's name, as the badge shows it. */
        public final String name;
        /** Sideways distance from the point asked about, positive to the left of travel. */
        public final float across;

        FormationRoad(String name, float across) {
            this.name = name;
            this.across = across;
        }
    }

    /**
     * The running lines alongside a point, in order from the leftmost to the rightmost as
     * seen facing the way we are going. Each road appears once, at its nearest record, and
     * each is measured sideways in its own direction so the order holds on curves. Empty
     * when there is no detail, no direction, or nothing in range.
     */
    public java.util.List<FormationRoad> formationAt(float x, float y, float travelDeg) {
        java.util.ArrayList<FormationRoad> out = new java.util.ArrayList<>();
        if (!loaded || Float.isNaN(travelDeg)) return out;
        int cap = 256;
        int[] idx = new int[cap];
        float[] dist = new float[cap];
        float[] px = new float[cap];
        float[] py = new float[cap];
        float[] ux = new float[cap];
        float[] uy = new float[cap];
        int found = gatherRoads(x, y, FORMATION_REACH, idx, dist, px, py, ux, uy);
        double t = Math.toRadians(travelDeg);
        float tx = (float) Math.sin(t), ty = (float) Math.cos(t);
        java.util.HashMap<String, float[]> byName = new java.util.HashMap<>();
        for (int i = 0; i < found; i++) {
            float dot = ux[i] * tx + uy[i] * ty;
            if (Math.abs(dot) < PARALLEL_COS) continue;
            float s = dot < 0 ? -1f : 1f;
            float left = s * (ux[i] * (py[i] - y) - uy[i] * (px[i] - x));
            String name = CLASS_NAMES[classOf[idx[i]]];
            float[] have = byName.get(name);
            if (have == null || dist[i] < have[1]) byName.put(name, new float[] {left, dist[i]});
        }
        for (java.util.Map.Entry<String, float[]> e : byName.entrySet()) {
            out.add(new FormationRoad(e.getKey(), e.getValue()[0]));
        }
        java.util.Collections.sort(out, (a, b) -> Float.compare(b.across, a.across));
        return out;
    }

    /**
     * Distance to the nearest piece of track carrying this road name, or NaN if there is
     * none within range. Used only to keep hold of a road that lay outside the search radius
     * on one fix; nothing is merged.
     */
    private float distanceToNamed(String name, float x, float y, float maxDist, float[] out) {
        if (!loaded) return Float.NaN;
        float best = Float.NaN;
        int c0 = Math.max(0, (int) ((x - maxDist - originX - gridX0) / cell));
        int c1 = Math.min(cols - 1, (int) ((x + maxDist - originX - gridX0) / cell));
        int r0 = Math.max(0, (int) ((y - maxDist - originY - gridY0) / cell));
        int r1 = Math.min(rows - 1, (int) ((y + maxDist - originY - gridY0) / cell));
        stamp++;
        if (stamp == Integer.MAX_VALUE) {
            java.util.Arrays.fill(seen, 0);
            stamp = 1;
        }
        for (int r = r0; r <= r1; r++) {
            for (int cc = c0; cc <= c1; cc++) {
                int ci = r * cols + cc;
                for (int k = cellStart[ci]; k < cellStart[ci + 1]; k++) {
                    int i = cellItems[k];
                    if (seen[i] == stamp) continue;
                    seen[i] = stamp;
                    if (classOf[i] == 0) continue;
                    if (!name.equals(CLASS_NAMES[classOf[i]])) continue;
                    int n = decode(i);
                    float d = distanceTo(x, y, n);
                    if (Float.isNaN(best) || d < best) {
                        best = d;
                        if (out != null && out.length >= 2) {
                            out[0] = nearestX;
                            out[1] = nearestY;
                        }
                    }
                }
            }
        }
        return best;
    }

    // ---------------------------------------------------------------- track graph
    //
    // The app routes on one line per ELR, which is why a route drawn from that data cuts
    // across a yard instead of following a road. The model itself is a link-node graph:
    // every track runs between two points, and pointwork is a node where three or four of
    // them meet. Building the same graph here means a route can only ever travel along a
    // track, and can only change track where the model says a point is.

    private int[] endA, endB;      // node at each end of every polyline
    private float[] nodeX, nodeY;
    private int nodeCount;
    private int[] adjStart, adjItems;   // node -> polylines touching it
    private boolean graphReady;
    private long lastRoadLogMs;
    /** The last road named, so a change of answer can be logged with its inputs. */
    private String lastAnswer;

    /** Build the node graph once: endpoints coincide where tracks meet, so they merge. */
    private void buildGraph() {
        if (graphReady) return;
        graphReady = true;
        java.util.HashMap<Long, Integer> ids = new java.util.HashMap<>(count * 2);
        int[] ax = new int[count], bx = new int[count];
        int nodes = 0;
        float[] nx = new float[count * 2], ny = new float[count * 2];
        for (int i = 0; i < count; i++) {
            int n = decode(i);
            if (n < 2) {
                ax[i] = bx[i] = -1;
                continue;
            }
            ax[i] = nodeFor(ids, nx, ny, nodes, xs[0], ys[0]);
            if (ax[i] == nodes) nodes++;
            bx[i] = nodeFor(ids, nx, ny, nodes, xs[n - 1], ys[n - 1]);
            if (bx[i] == nodes) nodes++;
        }
        endA = ax;
        endB = bx;
        nodeCount = nodes;
        nodeX = java.util.Arrays.copyOf(nx, nodes);
        nodeY = java.util.Arrays.copyOf(ny, nodes);

        // Ends that stop a few metres apart and face each other are the same piece of railway:
        // at Derby a running line stops and resumes 5.2 m further on with 0.1 m of sideways
        // error, and without this the graph has a hole there and the route goes round. Ends
        // merely alongside each other are left alone, so yard stubs stay stubs.
        mergeAlignedEnds();

        int[] degree = new int[nodeCount + 1];
        for (int i = 0; i < count; i++) {
            if (endA[i] < 0) continue;
            degree[endA[i]]++;
            if (endB[i] != endA[i]) degree[endB[i]]++;
        }
        adjStart = new int[nodeCount + 1];
        for (int i = 0; i < nodeCount; i++) adjStart[i + 1] = adjStart[i] + degree[i];
        adjItems = new int[adjStart[nodeCount]];
        int[] fill = java.util.Arrays.copyOf(adjStart, nodeCount);
        for (int i = 0; i < count; i++) {
            if (endA[i] < 0) continue;
            adjItems[fill[endA[i]]++] = i;
            if (endB[i] != endA[i]) adjItems[fill[endB[i]]++] = i;
        }
        // A refinement of the graph must never be able to bring the app down: if the
        // stitching fails for any reason, the route simply goes without it.
        // Off, deliberately. Joining loose ends let a route cross the gap at London Road
        // Junction, but a chain of those joins can revisit a node, and the walk back from the
        // destination then loops until the guard stops it - which discards the whole detailed
        // path and draws the route on the ELR centre line instead. Keeping the right-hand road
        // is worth more than bridging that gap, and the Derby route is fixed by the
        // direction-of-travel penalty in the plan, not by this.
        try {
            if (STITCH_LOOSE_ENDS) stitchLooseEnds();
        } catch (Throwable e) {
            stitchStart = null;
            stitchItems = null;
            stitchLen = null;
            stitchCount = 0;
            android.util.Log.w("TrackDetail", "loose ends not joined: " + e);
        }

        android.util.Log.d("TrackDetail", "track graph: " + nodeCount + " nodes, "
                + count + " links, " + mergedEnds + " ends merged, "
                + stitchCount + " joins across loose ends");
    }

    /** Joins between track ends that nearly meet, so a route can step across a small gap. */
    private static final boolean STITCH_LOOSE_ENDS = false;
    private int[] stitchStart, stitchItems;
    private float[] stitchLen;
    private int stitchCount;

    /** How many pairs of ends were treated as the same place. */
    private int mergedEnds;

    /**
     * Merge track ends that stop a few metres apart, face each other and lie in line.
     *
     * <p>Not the same as joining whatever is nearest: two running lines three metres apart are
     * parallel, not one line, and yard stubs end beside a track without being part of it. The
     * test is that the two ends point at each other, that the gap is almost entirely along the
     * track rather than across it, and that it is short.
     */
    private void mergeAlignedEnds() {
        int n = nodeCount;
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;

        // degree, and the one link at each loose end
        int[] deg = new int[n];
        int[] only = new int[n];
        java.util.Arrays.fill(only, -1);
        for (int i = 0; i < count; i++) {
            if (endA[i] < 0) continue;
            deg[endA[i]]++;
            only[endA[i]] = only[endA[i]] < 0 ? i : -2;
            if (endB[i] != endA[i]) {
                deg[endB[i]]++;
                only[endB[i]] = only[endB[i]] < 0 ? i : -2;
            }
        }
        // bucket loose ends on a 10 m grid and compare neighbouring cells
        java.util.HashMap<Long, java.util.ArrayList<Integer>> grid = new java.util.HashMap<>();
        for (int i = 0; i < n; i++) {
            if (deg[i] != 1 || only[i] < 0) continue;
            long key = ((long) Math.round(nodeX[i] / 10f) << 32)
                    ^ (Math.round(nodeY[i] / 10f) & 0xFFFFFFFFL);
            grid.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(i);
        }
        final float reach = 9f, sideways = 2.0f;
        for (java.util.Map.Entry<Long, java.util.ArrayList<Integer>> e : grid.entrySet()) {
            long key = e.getKey();
            int gx = (int) (key >> 32), gy = (int) (key & 0xFFFFFFFFL);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    java.util.ArrayList<Integer> other =
                            grid.get((((long) (gx + dx)) << 32) ^ ((gy + dy) & 0xFFFFFFFFL));
                    if (other == null) continue;
                    for (int a : e.getValue()) {
                        float ax, ay;
                        int la = only[a];
                        int na = decode(la);
                        if (na < 2) continue;
                        if (endA[la] == a) {
                            ax = xs[0] - xs[1];
                            ay = ys[0] - ys[1];
                        } else {
                            ax = xs[na - 1] - xs[na - 2];
                            ay = ys[na - 1] - ys[na - 2];
                        }
                        float al = (float) Math.hypot(ax, ay);
                        if (al < 0.5f) continue;
                        ax /= al;
                        ay /= al;
                        for (int b : other) {
                            if (b <= a) continue;
                            float ddx = nodeX[b] - nodeX[a], ddy = nodeY[b] - nodeY[a];
                            float d = (float) Math.hypot(ddx, ddy);
                            if (d > reach || d < 0.3f) continue;
                            int lb = only[b];
                            int nb = decode(lb);
                            if (nb < 2) continue;
                            float bx, by;
                            if (endA[lb] == b) {
                                bx = xs[0] - xs[1];
                                by = ys[0] - ys[1];
                            } else {
                                bx = xs[nb - 1] - xs[nb - 2];
                                by = ys[nb - 1] - ys[nb - 2];
                            }
                            float bl = (float) Math.hypot(bx, by);
                            if (bl < 0.5f) continue;
                            bx /= bl;
                            by /= bl;
                            // facing each other
                            if (ax * bx + ay * by > -0.5f) continue;
                            // and in line: the gap is along the track, not across it
                            float along = Math.abs(ddx * ax + ddy * ay);
                            float side = Math.abs(ddx * -ay + ddy * ax);
                            if (side > sideways || along < d - sideways) continue;
                            int ra = find(parent, a), rb = find(parent, b);
                            if (ra != rb) {
                                parent[ra] = rb;
                                mergedEnds++;
                            }
                        }
                    }
                }
            }
        }
        if (mergedEnds == 0) return;

        // renumber: merged nodes take the lowest id, and the arrays are rebuilt
        int[] remap = new int[n];
        java.util.Arrays.fill(remap, -1);
        int next = 0;
        for (int i = 0; i < n; i++) {
            int r = find(parent, i);
            if (remap[r] < 0) {
                remap[r] = next;
                nodeX[next] = nodeX[r];
                nodeY[next] = nodeY[r];
                next++;
            }
            remap[i] = remap[r];
        }
        for (int i = 0; i < count; i++) {
            if (endA[i] < 0) continue;
            endA[i] = remap[endA[i]];
            if (endB[i] != endA[i]) endB[i] = remap[endB[i]];
            else endB[i] = endA[i];
        }
        nodeCount = next;
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    /**
     * Join the ends of tracks that stop a few metres apart and face the same way.
     *
     * <p>The model's tracks end where their own survey ends, not where the railway does, so two
     * pieces of the same running line can stop twenty or thirty metres apart with nothing
     * between them. A route cannot cross that, and instead finds its way round - at Derby that
     * meant a loop through London Road Junction. Ends that lie within 35 m and point the same
     * way are joined here, at the cost of the gap itself, so the step is taken only when it
     * saves more than it costs.
     */
    private void stitchLooseEnds() {
        final float reach = 100f;      // see the alignment test below: long joins must be exact
        java.util.HashMap<Integer, Integer> onlyLink = new java.util.HashMap<>();
        java.util.HashMap<Integer, Integer> hits = new java.util.HashMap<>();
        for (int i = 0; i < count; i++) {
            if (endA[i] < 0) continue;
            bump(onlyLink, endA[i], i);
            if (endB[i] != endA[i]) bump(onlyLink, endB[i], i);
        }
        java.util.ArrayList<float[]> pairs = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, Integer> e : onlyLink.entrySet()) {
            int node = e.getKey();
            int link = e.getValue();
            if (link < 0) continue;             // more than one link: not a loose end
            int n = decode(link);
            if (n < 2) continue;
            float ox, oy;
            if (endA[link] == node) {
                ox = xs[0] - xs[1];
                oy = ys[0] - ys[1];
            } else {
                ox = xs[n - 1] - xs[n - 2];
                oy = ys[n - 1] - ys[n - 2];
            }
            float l = (float) Math.hypot(ox, oy);
            if (l < 0.5f) continue;
            ox /= l;
            oy /= l;
            for (java.util.Map.Entry<Integer, Integer> f : onlyLink.entrySet()) {
                int other = f.getKey();
                if (other <= node) continue;
                if (f.getValue() < 0) continue;     // not a loose end either
                float dx = nodeX[other] - nodeX[node];
                float dy = nodeY[other] - nodeY[node];
                float d = (float) Math.hypot(dx, dy);
                if (d > reach || d < 0.5f) continue;
                int n2 = decode(f.getValue());
                if (n2 < 2) continue;
                float ox2, oy2;
                if (endA[f.getValue()] == other) {
                    ox2 = xs[0] - xs[1];
                    oy2 = ys[0] - ys[1];
                } else {
                    ox2 = xs[n2 - 1] - xs[n2 - 2];
                    oy2 = ys[n2 - 1] - ys[n2 - 2];
                }
                float l2 = (float) Math.hypot(ox2, oy2);
                if (l2 < 0.5f) continue;
                ox2 /= l2;
                oy2 /= l2;
                // Facing each other and pointing the same way along the railway. A short gap
                // can be joined when the ends are roughly aligned; a longer one only when they
                // are all but exactly in line, because at Derby there are eleven loose ends
                // inside 300 m of London Road Junction and three pairs 60-90 m apart. Joining
                // the wrong two of those would put a route across the wrong tracks.
                float facing = ox * ox2 + oy * oy2;
                if (d <= 35f ? facing > -0.5f : facing > -0.85f) continue;
                float along = Math.abs((dx * ox + dy * oy));
                if (along < d * 0.5f) continue;      // not in line with the track
                pairs.add(new float[]{node, other, d});
            }
        }
        stitchCount = pairs.size();
        stitchStart = new int[nodeCount + 1];
        for (float[] p : pairs) {
            stitchStart[(int) p[0] + 1]++;
            stitchStart[(int) p[1] + 1]++;
        }
        for (int i = 0; i < nodeCount; i++) stitchStart[i + 1] += stitchStart[i];
        stitchItems = new int[stitchStart[nodeCount]];
        stitchLen = new float[stitchStart[nodeCount]];
        int[] fill = java.util.Arrays.copyOf(stitchStart, nodeCount);
        for (float[] p : pairs) {
            int a = (int) p[0], b = (int) p[1];
            stitchItems[fill[a]] = b;
            stitchLen[fill[a]] = p[2];
            fill[a]++;
            stitchItems[fill[b]] = a;
            stitchLen[fill[b]] = p[2];
            fill[b]++;
        }
    }

    private static void bump(java.util.HashMap<Integer, Integer> map, int key, int value) {
        Integer cur = map.get(key);
        if (cur == null) map.put(key, value);
        else if (cur != value) map.put(key, -1);      // more than one link: not a loose end
    }

    private int nodeFor(java.util.HashMap<Long, Integer> ids, float[] nx, float[] ny,
                        int used, float x, float y) {
        long key = (((long) Math.round(x / 2f)) << 32) ^ (Math.round(y / 2f) & 0xFFFFFFFFL);
        Integer id = ids.get(key);
        if (id != null) return id;
        int fresh = used;
        ids.put(key, fresh);
        if (fresh < nx.length) {
            nx[fresh] = x;
            ny[fresh] = y;
        }
        return fresh;
    }

    /** 1 for an up road, 2 for a down road, 3 for reversible, 0 when unknown. */
    /** The class index for a road name, or 0. */
    public static int classNamed(String name) {
        if (name == null) return 0;
        for (int i = 1; i < CLASS_NAMES.length; i++) {
            if (CLASS_NAMES[i].equals(name)) return i;
        }
        return 0;
    }

    /** 1 for an Up road, 2 for a Down road, 3 reversible, 0 unknown. */
    public static int directionOfClass(int cls) {
        return directionOf(cls);
    }

    private static int directionOf(int cls) {
        if (cls >= 1 && cls <= 9) return 1;
        if (cls >= 10 && cls <= 18) return 2;
        if (cls >= 19 && cls <= 27) return 3;
        return 0;
    }

    /** How far the nearest node is, whatever the answer. */
    private float nearestNodeDistance(float x, float y) {
        float best = Float.MAX_VALUE;
        for (int i = 0; i < nodeCount; i++) {
            float d = (float) Math.hypot(nodeX[i] - x, nodeY[i] - y);
            if (d < best) best = d;
        }
        return best == Float.MAX_VALUE ? -1f : best;
    }

    /** The node nearest a point, within maxDist, or -1. */
    private int nearestNode(float x, float y, float maxDist) {
        int best = -1;
        float bestD = maxDist;
        for (int i = 0; i < nodeCount; i++) {
            float d = (float) Math.hypot(nodeX[i] - x, nodeY[i] - y);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * A path along the tracks from one point to another, crossing only at pointwork.
     *
     * @return x,y pairs along the tracks, or null when either end is not near one
     */
    public float[] routePath(float sx, float sy, float gx, float gy) {
        return routePath(sx, sy, gx, gy, 0);
    }

    /**
     * A path along the tracks from one point to another, crossing only at pointwork.
     *
     * @param dirPref 1 to prefer up roads, 2 to prefer down roads, 0 for either. A road
     *                against the direction of travel is used only if nothing else connects.
     */
    public float[] routePath(float sx, float sy, float gx, float gy, int dirPref) {
        return routePath(sx, sy, gx, gy, dirPref, 0);
    }

    /**
     * The same, and preferring one particular road.
     *
     * <p>On a four-track railway the direction only narrows it to two roads - Up Fast and Up
     * Slow. The train is on one of them, and the other is a few metres across the formation, so
     * the road it is actually on is preferred over the other of the same direction. That keeps
     * the highlight on the third line across when the train is there, rather than pulling it to
     * whichever of the pair is shorter.
     *
     * @param classPref a road class from {@link #CLASS_NAMES}, or 0 for any
     */
    public float[] routePath(float sx, float sy, float gx, float gy, int dirPref, int classPref) {
        return routePath(new float[]{sx, sy}, gx, gy, dirPref, classPref);
    }

    /**
     * The same, allowed to start from any of several points.
     *
     * <p>The plan's first node is on the ELR network, which is not the same thing as being on
     * the detailed tracks: at Crewe it was 5.6 km from any of them, so the drawing gave up and
     * fell back to the centre line for the whole route. Several candidates are offered instead -
     * the train's own position first, then the first few nodes of the plan - and the search may
     * start at whichever of them is actually on a track.
     *
     * @param starts x,y pairs
     */
    /**
     * The two nodes of the track nearest a point, or null.
     *
     * <p>Looking for the nearest node was the wrong question: a point in the middle of a long
     * track is hundreds of metres from either of its ends, and the route then reported no start
     * and fell back to the centre line. The nearest track is found first, and its ends are what
     * the search is given.
     */
    private int[] nearestTrackEnds(float x, float y, float reach) {
        if (!loaded || endA == null) return null;
        int c0 = Math.max(0, (int) ((x - reach - originX - gridX0) / cell));
        int c1 = Math.min(cols - 1, (int) ((x + reach - originX - gridX0) / cell));
        int r0 = Math.max(0, (int) ((y - reach - originY - gridY0) / cell));
        int r1 = Math.min(rows - 1, (int) ((y + reach - originY - gridY0) / cell));
        if (c0 > c1 || r0 > r1) return null;
        float best = reach;
        int bestLink = -1;
        for (int r = r0; r <= r1; r++) {
            int rowBase = r * cols;
            for (int c = c0; c <= c1; c++) {
                int ci = rowBase + c;
                for (int k = cellStart[ci]; k < cellStart[ci + 1]; k++) {
                    int i = cellItems[k];
                    int n = decode(i);
                    if (n < 2) continue;
                    for (int j = 1; j < n; j++) {
                        float ax = xs[j - 1], ay = ys[j - 1];
                        float bx = xs[j], by = ys[j];
                        float dx = bx - ax, dy = by - ay;
                        float l2 = dx * dx + dy * dy;
                        float t = l2 <= 0 ? 0f
                                : ((x - ax) * dx + (y - ay) * dy) / l2;
                        t = Math.max(0f, Math.min(1f, t));
                        float d = (float) Math.hypot(x - (ax + t * dx), y - (ay + t * dy));
                        if (d < best) {
                            best = d;
                            bestLink = i;
                        }
                    }
                }
            }
        }
        if (bestLink < 0) return null;
        return new int[]{endA[bestLink], endB[bestLink], bestLink};
    }

    /** Index (in points) of the point nearest a place, between two bounds. */
    private static int closestIndex(java.util.ArrayList<Float> pts, float x, float y,
                                    int from, int to) {
        int best = -1;
        double bestD = Double.MAX_VALUE;
        for (int i = Math.max(0, from); i < Math.min(pts.size() / 2, to); i++) {
            double d = Math.hypot(pts.get(i * 2) - x, pts.get(i * 2 + 1) - y);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    /** The projection of a point onto a link, as {x, y}. */
    private float[] projectOn(int link, float x, float y) {
        int n = decode(link);
        if (n < 2) return null;
        float bestD = Float.MAX_VALUE, bestX = x, bestY = y;
        for (int j = 1; j < n; j++) {
            float ax = xs[j - 1], ay = ys[j - 1], bx = xs[j], by = ys[j];
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            float tt = l2 <= 0 ? 0f : ((x - ax) * dx + (y - ay) * dy) / l2;
            tt = Math.max(0f, Math.min(1f, tt));
            float px = ax + tt * dx, py = ay + tt * dy;
            float d = (float) Math.hypot(x - px, y - py);
            if (d < bestD) {
                bestD = d;
                bestX = px;
                bestY = py;
            }
        }
        return new float[]{bestX, bestY};
    }

    /** Points of a link from a projection towards one of its ends. */
    private void emitPartial(int link, float px, float py, boolean toFirst,
                             java.util.ArrayList<Float> out) {
        int n = decode(link);
        if (n < 2) return;
        out.add(px);
        out.add(py);
        if (toFirst) {
            for (int j = n - 1; j >= 0; j--) {
                if (Math.hypot(xs[j] - px, ys[j] - py) < 0.5f) continue;
                out.add(xs[j]);
                out.add(ys[j]);
            }
        } else {
            for (int j = 0; j < n; j++) {
                if (Math.hypot(xs[j] - px, ys[j] - py) < 0.5f) continue;
                out.add(xs[j]);
                out.add(ys[j]);
            }
        }
    }

    public float[] routePath(float[] starts, float gx, float gy, int dirPref, int classPref) {
        if (!loaded) return null;
        buildGraph();
        // Any node near the destination will do. Aiming at one particular node took the
        // route past the platform it should have ended at, out to the junction beyond, and
        // back in again to reach the node that happened to be closest.
        boolean[] isGoal = new boolean[nodeCount];
        boolean anyGoal = false;
        // The destination can be in the middle of a track as easily as at the end of one, so
        // the nearest track's ends are the target, not nearby nodes.
        int[] goalEnds = nearestTrackEnds(gx, gy, 400f);
        float[] goalPoint = null;
        if (goalEnds != null) {
            for (int i = 0; i < 2; i++) {
                if (goalEnds[i] >= 0) {
                    isGoal[goalEnds[i]] = true;
                    anyGoal = true;
                }
            }
            goalPoint = projectOn(goalEnds[2], gx, gy);
        }
        if (!anyGoal) {
            for (float reach : new float[]{120f, 200f, 400f}) {
                for (int i = 0; i < nodeCount; i++) {
                    if (Math.hypot(nodeX[i] - gx, nodeY[i] - gy) <= reach) {
                        isGoal[i] = true;
                        anyGoal = true;
                    }
                }
                if (anyGoal) break;
            }
        }
        if (!anyGoal) return null;

        // The route can start from a fix that is well off the line, so the window has to
        // be generous; it is only used to find the track to draw from.
        java.util.ArrayList<Integer> seeds = new java.util.ArrayList<>();
        java.util.ArrayList<Float> seedCost = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> seedLink = new java.util.ArrayList<>();
        float[] startPoint = null;
        java.util.ArrayList<float[]> seedPoint = new java.util.ArrayList<>();
        for (int i = 0; i + 1 < starts.length; i += 2) {
            int[] ends = nearestTrackEnds(starts[i], starts[i + 1], 400f);
            if (ends == null) continue;
            // Only the end nearest the point asked for. Offering both let the search start at
            // the far end of the track, so a route from Atherstone began miles up the line
            // towards Tamworth and ran in from there.
            // The end *behind* the start, so that the path out of it runs through the start
            // point and can be trimmed back to it. Taking the nearest end started routes at
            // whichever end happened to be closer, up to 6 km away.
            int pick = -1;
            float pickD = -1f;
            for (int k = 0; k < 2; k++) {
                int s = ends[k];
                if (s < 0 || isGoal[s]) continue;
                float toGoal = (float) Math.hypot(nodeX[s] - gx, nodeY[s] - gy);
                if (toGoal > pickD) {
                    pickD = toGoal;
                    pick = s;
                }
            }
            if (pick < 0) continue;
            float bestD = (float) Math.hypot(nodeX[pick] - starts[i], nodeY[pick] - starts[i + 1]);
            int at = seeds.indexOf(pick);
            if (at < 0) {
                seeds.add(pick);
                seedCost.add(bestD * 0.5f);      // a nudge: prefer the closer start
                seedLink.add(ends[2]);
                seedPoint.add(projectOn(ends[2], starts[i], starts[i + 1]));
                if (startPoint == null) {
                    startPoint = projectOn(ends[2], starts[i], starts[i + 1]);
                }
            } else if (bestD * 0.5f < seedCost.get(at)) {
                seedCost.set(at, bestD * 0.5f);
                seedLink.set(at, ends[2]);
                seedPoint.set(at, projectOn(ends[2], starts[i], starts[i + 1]));
            }
        }
        if (seeds.isEmpty()) {
            android.util.Log.d("TrackDetail", "route: no track within reach of any of "
                    + (starts.length / 2) + " start points");
            return null;
        }
        int goal = -1;

        int n = nodeCount;
        float[] best = new float[n];
        java.util.Arrays.fill(best, Float.MAX_VALUE);
        int[] cameBy = new int[n];
        java.util.Arrays.fill(cameBy, -1);
        boolean[] done = new boolean[n];
        int[] heapNodes = new int[n + 1];
        float[] heapCost = new float[n + 1];
        float heuristic = 1.6f;      // A* over a network: optimistic enough to stay fast
        int heapSize = 0;
        for (int i = 0; i < seeds.size(); i++) {
            int s = seeds.get(i);
            if (best[s] > seedCost.get(i)) best[s] = seedCost.get(i);
            heapNodes[heapSize] = s;
            heapCost[heapSize] = best[s] + (float) Math.hypot(nodeX[s] - gx, nodeY[s] - gy);
            heapSize++;
        }
        while (heapSize > 0) {
            // pop the cheapest
            int top = 0;
            for (int i = 1; i < heapSize; i++) if (heapCost[i] < heapCost[top]) top = i;
            int u = heapNodes[top];
            heapNodes[top] = heapNodes[--heapSize];
            heapCost[top] = heapCost[heapSize];
            if (isGoal[u]) {
                goal = u;            // the first point on the destination: stop here
                break;
            }
            if (done[u]) continue;
            done[u] = true;
            // a loose end joined to its neighbour: the step across a small gap
            if (stitchStart != null) {
                for (int k = stitchStart[u]; k < stitchStart[u + 1]; k++) {
                    int other = stitchItems[k];
                    if (other < 0 || done[other]) continue;
                    float len = stitchLen[k] * 2f;    // only when it saves more than it costs
                    if (classPref != 0) len *= 1.0f;
                    float trial = best[u] + len;
                    if (trial < best[other]) {
                        best[other] = trial;
                        cameBy[other] = -2 - k;       // a stitch, not a link
                        float cost = trial + (float) Math.hypot(nodeX[other] - gx,
                                nodeY[other] - gy) * heuristic;
                        if (heapSize >= heapNodes.length) {
                            heapNodes = java.util.Arrays.copyOf(heapNodes, heapSize * 2);
                            heapCost = java.util.Arrays.copyOf(heapCost, heapSize * 2);
                        }
                        heapNodes[heapSize] = other;
                        heapCost[heapSize] = cost;
                        heapSize++;
                    }
                }
            }
            for (int k = adjStart[u]; k < adjStart[u + 1]; k++) {
                int link = adjItems[k];
                int other = endA[link] == u ? endB[link] : endA[link];
                if (other < 0 || done[other]) continue;
                float len = (float) Math.hypot(nodeX[other] - nodeX[u],
                        nodeY[other] - nodeY[u]);
                if (classOf[link] == 0) len *= 1.5f;      // unclassified: avoid if possible
                if (weightOf[link] < 2) len *= 1.2f;      // sidings and loops: only if needed
                // A road against the direction of travel is wrong even where the track goes
                // the right way, so it costs several times more and is only used when there
                // is no other way through.
                if (dirPref != 0) {
                    int dir = directionOf(classOf[link]);
                    // Crossing to the other side of the railway is a last resort, not a
                    // saving: four times the length was not enough to stop a route at Derby
                    // changing to the Down Tamworth Slow when an Up path of 1.7 km existed.
                    if (dir != 0 && dir != 3 && dir != dirPref) len *= 25f;
                }
                // The road the train is on is preferred over the other road of the same
                // direction, but only gently: it must not outweigh keeping the right side.
                if (classPref != 0 && classOf[link] != classPref) len *= 1.4f;
                float trial = best[u] + len;
                if (trial < best[other]) {
                    best[other] = trial;
                    cameBy[other] = link;
                    float cost = trial + (float) Math.hypot(nodeX[other] - gx,
                            nodeY[other] - gy) * heuristic;
                    heapNodes[heapSize] = other;
                    heapCost[heapSize] = cost;
                    heapSize++;
                }
            }
        }
        if (goal < 0 || best[goal] == Float.MAX_VALUE) return null;

        // walk the links back, collecting each one's geometry in the right direction
        java.util.ArrayList<Integer> links = new java.util.ArrayList<>();
        int at = goal;
        int used = 0;
        // A stitch is a step between two nodes that are not joined by a track, and a chain of
        // them can revisit a node. Walking that chain without noticing ran the list up until
        // the app was out of memory, so a repeat means this path cannot be reconstructed and
        // the caller falls back to the plain node chain.
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        int guard = 0;
        while (cameBy[at] != -1) {
            if (!seen.add(at) || ++guard > nodeCount * 2) {
                android.util.Log.w("TrackDetail", "route reconstruction looped at node " + at);
                return null;
            }
            int came = cameBy[at];
            if (came < -1) {
                // a step across a loose end: remembered as -(index + 2)
                int k = -2 - came;
                links.add(-(k + 2));
                at = stitchItems[k];
                used++;
                continue;
            }
            if (came < 0) return null;
            links.add(came);
            at = endA[came] == at ? endB[came] : endA[came];
        }
        java.util.Collections.reverse(links);
        if (used > 0) {
            android.util.Log.d("TrackDetail", "route stepped across " + used
                    + " loose end" + (used == 1 ? "" : "s"));
        }

        java.util.ArrayList<Float> out = new java.util.ArrayList<>();

        int from = at;
        for (int link : links) {
            if (link < -1) {
                // the gap itself, drawn as a straight step between the two ends
                int k = -2 - link;
                int to = stitchItems[k];
                out.add(nodeX[from]);
                out.add(nodeY[from]);
                out.add(nodeX[to]);
                out.add(nodeY[to]);
                from = to;
                continue;
            }
            int nn = decode(link);
            boolean forward = endA[link] == from;
            for (int i = 0; i < nn; i++) {
                int idx = forward ? i : nn - 1 - i;
                out.add(xs[idx]);
                out.add(ys[idx]);
            }
            from = forward ? endB[link] : endA[link];
        }
        // Cut the path back to the point that was asked for at each end. The path was built
        // from (and to) a track end, so it overshoots by however far along the track that end
        // is; trimming loses the overshoot without ever drawing the line twice.
        if (startPoint != null) {
            int cut = closestIndex(out, startPoint[0], startPoint[1], 0, out.size() / 2);
            if (cut > 0) {
                for (int i = cut; i > 0; i--) {
                    out.remove(0);
                }
            }
        }
        if (goalPoint != null) {
            int half = Math.max(0, out.size() / 2);
            int cut = closestIndex(out, goalPoint[0], goalPoint[1], half, out.size());
            if (cut >= 0 && cut < out.size() / 2 - 1) {
                while (out.size() / 2 > cut + 1) {
                    out.remove(out.size() - 1);
                    out.remove(out.size() - 1);
                }
                out.add(goalPoint[0]);
                out.add(goalPoint[1]);
            }
        }
        float[] result = new float[out.size()];
        for (int i = 0; i < result.length; i++) result[i] = out.get(i);
        if (result.length < 4) return null;

        // what the drawn path actually is, so the choice can be checked rather than assumed
        int up = 0, down = 0, rev = 0, other = 0;
        float metres = 0f;
        for (int link : links) {
            switch (directionOf(classOf[link])) {
                case 1: up++; break;
                case 2: down++; break;
                case 3: rev++; break;
                default: other++; break;
            }
            int nn = decode(link);
            for (int i = 1; i < nn; i++) {
                metres += (float) Math.hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]);
            }
        }
        android.util.Log.d("TrackDetail", "route: " + links.size() + " links, "
                + Math.round(metres) + " m, up=" + up + " down=" + down + " rev=" + rev
                + " other=" + other + " pref=" + dirPref
                + " end=(" + Math.round(result[result.length - 2]) + ","
                + Math.round(result[result.length - 1]) + ")");
        return result;
    }

    /** Shortest distance from a point to the decoded polyline in the shared buffers. */
    /** True when another road, distinct from the best one, is within the margin. */
    private boolean ambiguousNear(float x, float y, float maxDist, float margin,
                                  float bestX, float bestY, float bestD, int bestClass) {
        float limit = Math.min(maxDist, bestD + margin);
        int c0 = Math.max(0, (int) ((x - limit - originX - gridX0) / cell));
        int c1 = Math.min(cols - 1, (int) ((x + limit - originX - gridX0) / cell));
        int r0 = Math.max(0, (int) ((y - limit - originY - gridY0) / cell));
        int r1 = Math.min(rows - 1, (int) ((y + limit - originY - gridY0) / cell));
        if (c0 > c1 || r0 > r1) return false;
        stamp++;
        if (stamp == Integer.MAX_VALUE) {
            java.util.Arrays.fill(seen, 0);
            stamp = 1;
        }
        for (int r = r0; r <= r1; r++) {
            for (int c = c0; c <= c1; c++) {
                int ci = r * cols + c;
                for (int k = cellStart[ci]; k < cellStart[ci + 1]; k++) {
                    int i = cellItems[k];
                    if (seen[i] == stamp) continue;
                    seen[i] = stamp;
                    if (classOf[i] == 0 || classOf[i] == bestClass) continue;
                    int n = decode(i);
                    for (int j = 0; j < n; j++) {
                        float d = (float) Math.hypot(xs[j] - x, ys[j] - y);
                        if (d > limit) continue;
                        // another road in a different place: this is the case to refuse
                        if ((float) Math.hypot(xs[j] - bestX, ys[j] - bestY) >= 1.0f) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    /** Set by {@link #distanceTo}: the nearest point on the polyline, and its direction there. */
    private float nearestX, nearestY, nearestUx, nearestUy;

    /**
     * Shortest distance from a point to the decoded polyline in the shared buffers, measured
     * to its segments. The vertices of a simplified straight can be hundreds of metres apart,
     * so the nearest vertex says almost nothing about how far away the track is.
     */
    private float distanceTo(float x, float y, int n) {
        float best = Float.MAX_VALUE;
        nearestUx = 0f;
        nearestUy = 0f;
        if (n == 1) {
            nearestX = xs[0];
            nearestY = ys[0];
            return (float) Math.hypot(xs[0] - x, ys[0] - y);
        }
        for (int j = 1; j < n; j++) {
            float ax = xs[j - 1], ay = ys[j - 1];
            float dx = xs[j] - ax, dy = ys[j] - ay;
            float l2 = dx * dx + dy * dy;
            float t = l2 <= 0f ? 0f : ((x - ax) * dx + (y - ay) * dy) / l2;
            t = Math.max(0f, Math.min(1f, t));
            float fx = ax + t * dx, fy = ay + t * dy;
            float d = (float) Math.hypot(x - fx, y - fy);
            if (d < best) {
                best = d;
                nearestX = fx;
                nearestY = fy;
                if (l2 > 0f) {
                    float l = (float) Math.sqrt(l2);
                    nearestUx = dx / l;
                    nearestUy = dy / l;
                }
            }
        }
        return best;
    }

    /** Decode one polyline into the shared buffers; returns the point count. */
    private int decode(int index) {
        int p = blobStart + offsets[index];
        int n = readInt(p);
        p += 4;
        if (n < 1) return 0;
        if (n > xs.length) {
            xs = new float[n];
            ys = new float[n];
        }
        int x = readInt(p);
        p += 4;
        int y = readInt(p);
        p += 4;
        float inv = 1f / unitsPerMetre;
        xs[0] = originX + x * inv;
        ys[0] = originY + y * inv;
        for (int i = 1; i < n; i++) {
            long vx = readVarint(p);
            int dx = (int) ((vx >>> 1) ^ -(vx & 1));
            p = varintEnd;
            long vy = readVarint(p);
            int dy = (int) ((vy >>> 1) ^ -(vy & 1));
            p = varintEnd;
            x += dx;
            y += dy;
            xs[i] = originX + x * inv;
            ys[i] = originY + y * inv;
        }
        return n;
    }

    private int varintEnd;

    private long readVarint(int p) {
        long result = 0L;
        int shift = 0;
        while (true) {
            int b = data[p++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
            if (shift > 63) break;
        }
        varintEnd = p;
        return result;
    }

    private int readInt(int p) {
        return (data[p] & 0xFF)
                | ((data[p + 1] & 0xFF) << 8)
                | ((data[p + 2] & 0xFF) << 16)
                | ((data[p + 3] & 0xFF) << 24);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}