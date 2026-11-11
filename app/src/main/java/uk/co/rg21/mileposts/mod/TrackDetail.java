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

    /** Receives one decoded polyline in dataset grid metres. */
    public interface Sink {
        void line(float[] xs, float[] ys, int n);
    }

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
                    if (n >= 2) sink.line(xs, ys, n);
                }
            }
        }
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
