package uk.co.rg21.mileposts.mod;

import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Per-way line speeds from OpenStreetMap (the data OpenRailwayMap draws).
 * Each track is a separate way, so the nearest way at a position identifies
 * which line the train is on geometrically.
 * Asset format:  mph<TAB>x,y;x,y;...
 * (c) OpenStreetMap contributors, ODbL.
 */
public final class MaxSpeeds {

    private static final int CELL = 400;

    private int[] speeds = new int[0];
    private float[][] xs = new float[0][];
    private float[][] ys = new float[0][];
    private final HashMap<Long, ArrayList<Integer>> cells = new HashMap<>();
    public boolean loaded;

    private static long cellKey(int cx, int cy) {
        return ((long) cx << 32) ^ (cy & 0xFFFFFFFFL);
    }

    public static MaxSpeeds load(AssetManager am, String asset) {
        MaxSpeeds m = new MaxSpeeds();
        ArrayList<Integer> sp = new ArrayList<>();
        ArrayList<float[]> ax = new ArrayList<>();
        ArrayList<float[]> ay = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(am.open(asset), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                int speed;
                try {
                    speed = Integer.parseInt(line.substring(0, tab).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                String[] pts = line.substring(tab + 1).split(";");
                if (pts.length < 2) continue;
                float[] px = new float[pts.length];
                float[] py = new float[pts.length];
                int n = 0;
                for (String s : pts) {
                    int comma = s.indexOf(',');
                    if (comma <= 0) continue;
                    try {
                        px[n] = Float.parseFloat(s.substring(0, comma));
                        py[n] = Float.parseFloat(s.substring(comma + 1));
                        n++;
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (n < 2) continue;
                sp.add(speed);
                ax.add(java.util.Arrays.copyOf(px, n));
                ay.add(java.util.Arrays.copyOf(py, n));
            }
            m.loaded = true;
        } catch (Exception e) {
            m.loaded = false;
            return m;
        }

        int count = sp.size();
        m.speeds = new int[count];
        m.xs = new float[count][];
        m.ys = new float[count][];
        for (int i = 0; i < count; i++) {
            m.speeds[i] = sp.get(i);
            m.xs[i] = ax.get(i);
            m.ys[i] = ay.get(i);
            // index by every cell the way's bounding box touches
            float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            for (float v : m.xs[i]) {
                if (v < minX) minX = v;
                if (v > maxX) maxX = v;
            }
            for (float v : m.ys[i]) {
                if (v < minY) minY = v;
                if (v > maxY) maxY = v;
            }
            int cx0 = (int) Math.floor(minX / CELL), cx1 = (int) Math.floor(maxX / CELL);
            int cy0 = (int) Math.floor(minY / CELL), cy1 = (int) Math.floor(maxY / CELL);
            for (int cx = cx0; cx <= cx1; cx++) {
                for (int cy = cy0; cy <= cy1; cy++) {
                    long k = cellKey(cx, cy);
                    ArrayList<Integer> list = m.cells.get(k);
                    if (list == null) {
                        list = new ArrayList<>(4);
                        m.cells.put(k, list);
                    }
                    list.add(i);
                }
            }
        }
        return m;
    }

    /** Speed of the nearest mapped track within maxDist metres, or -1. */
    public int at(float x, float y, float maxDist) {
        int cx = (int) Math.floor(x / CELL), cy = (int) Math.floor(y / CELL);
        int best = -1;
        float bestD = maxDist;
        for (int i = -1; i <= 1; i++) {
            for (int j = -1; j <= 1; j++) {
                ArrayList<Integer> list = cells.get(cellKey(cx + i, cy + j));
                if (list == null) continue;
                for (int idx : list) {
                    float d = distanceTo(idx, x, y);
                    if (d < bestD) {
                        bestD = d;
                        best = speeds[idx];
                    }
                }
            }
        }
        return best;
    }

    /**
     * Speeds of the tracks either side of a point, relative to a travel direction:
     * the first value is the way on the LEFT of travel, the second on the RIGHT.
     * That maps to slow/fast because the slow lines sit on the left in the
     * direction of travel. Returns {-1,-1} where nothing is mapped.
     */
    public int[] sides(float x, float y, float radius, float dirX, float dirY) {
        int left = -1, right = -1;
        float leftD = radius, rightD = radius;
        int cx = (int) Math.floor(x / CELL), cy = (int) Math.floor(y / CELL);
        for (int i = -1; i <= 1; i++) {
            for (int j = -1; j <= 1; j++) {
                ArrayList<Integer> list = cells.get(cellKey(cx + i, cy + j));
                if (list == null) continue;
                for (int idx : list) {
                    float[] near = closest(idx, x, y);
                    float d = near[0];
                    if (d > radius) continue;
                    float ox = near[1] - x, oy = near[2] - y;
                    float cross = dirX * oy - dirY * ox;
                    if (cross > 0f) {
                        if (d < leftD) { leftD = d; left = speeds[idx]; }
                    } else {
                        if (d < rightD) { rightD = d; right = speeds[idx]; }
                    }
                }
            }
        }
        return new int[]{left, right};
    }

    /**
     * {leftSpeed, rightSpeed, leftDistCm, rightDistCm} for the tracks either side of
     * the travel direction. Left of travel is the slow line, right is the fast line.
     * A side with nothing mapped reports speed -1 and distance -1.
     */
    public int[] pair(float x, float y, float radius, float dirX, float dirY) {
        int left = -1, right = -1;
        float leftD = radius, rightD = radius;
        int cx = (int) Math.floor(x / CELL), cy = (int) Math.floor(y / CELL);
        for (int i = -1; i <= 1; i++) {
            for (int j = -1; j <= 1; j++) {
                ArrayList<Integer> list = cells.get(cellKey(cx + i, cy + j));
                if (list == null) continue;
                for (int idx : list) {
                    float[] near = closest(idx, x, y);
                    float d = near[0];
                    if (d > radius) continue;
                    float ox = near[1] - x, oy = near[2] - y;
                    float cross = dirX * oy - dirY * ox;
                    if (cross > 0f) {
                        if (d < leftD) { leftD = d; left = speeds[idx]; }
                    } else {
                        if (d < rightD) { rightD = d; right = speeds[idx]; }
                    }
                }
            }
        }
        return new int[]{left, right,
                left < 0 ? -1 : Math.round(leftD * 100f),
                right < 0 ? -1 : Math.round(rightD * 100f)};
    }

    /** {distance, closestX, closestY} to one way. */
    private float[] closest(int idx, float px, float py) {
        float[] ax = xs[idx], ay = ys[idx];
        float best = Float.MAX_VALUE, bx = 0f, by = 0f;
        for (int k = 1; k < ax.length; k++) {
            float x1 = ax[k - 1], y1 = ay[k - 1], x2 = ax[k], y2 = ay[k];
            float dx = x2 - x1, dy = y2 - y1;
            float l2 = dx * dx + dy * dy;
            float t = l2 <= 0f ? 0f : ((px - x1) * dx + (py - y1) * dy) / l2;
            if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
            float qx = x1 + t * dx, qy = y1 + t * dy;
            float d = (float) Math.hypot(px - qx, py - qy);
            if (d < best) { best = d; bx = qx; by = qy; }
        }
        return new float[]{best, bx, by};
    }

    private float distanceTo(int idx, float px, float py) {
        float[] ax = xs[idx], ay = ys[idx];
        float best = Float.MAX_VALUE;
        for (int k = 1; k < ax.length; k++) {
            float x1 = ax[k - 1], y1 = ay[k - 1], x2 = ax[k], y2 = ay[k];
            float dx = x2 - x1, dy = y2 - y1;
            float l2 = dx * dx + dy * dy;
            float t = l2 <= 0f ? 0f : ((px - x1) * dx + (py - y1) * dy) / l2;
            if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
            float qx = x1 + t * dx, qy = y1 + t * dy;
            float d = (float) Math.hypot(px - qx, py - qy);
            if (d < best) best = d;
            if (d < 0.5f) break;
        }
        return best;
    }

    public int wayCount() {
        return speeds.length;
    }
}
