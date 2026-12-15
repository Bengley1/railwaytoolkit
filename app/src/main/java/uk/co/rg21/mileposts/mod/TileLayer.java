package uk.co.rg21.mileposts.mod;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Satellite imagery background. Tiles come from Esri World Imagery over Web
 * Mercator; they are cached in memory and on disk so panning is cheap.
 */
public final class TileLayer {

    private static final String URL_FMT =
            "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery"
                    + "/MapServer/tile/%d/%d/%d";
    public static final String ATTRIBUTION = "Imagery \u00a9 Esri, Maxar, Earthstar Geographics";

    // The tilted view holds far more tiles than a flat one: the ground ahead is
    // compressed into a thin band at the top but still needs real tiles. With the old
    // 1024-entry cache the visible set no longer fitted, so tiles were evicted and
    // re-requested every frame, which showed up as constant flicker.
    /**
     * The memory cache is a share of the heap rather than a fixed size. 128 MB was nearly
     * all of this phone's Java heap (138 MB), which is what the low-memory killer reacted
     * to; half the heap, capped at 64 MB, still holds the visible tilted view - a few
     * hundred tiles at the close zooms - while leaving room for everything else. Tiles
     * evicted here are still on disk and are read back from there.
     */
    private static final long MIN_CACHE_BYTES = 24L * 1024 * 1024;
    private static final long MAX_CACHE_BYTES = 64L * 1024 * 1024;
    /** Disk cache cap; least-recently-read tiles are deleted beyond it. */
    private static final long DISK_CAP_BYTES = 1024L * 1024 * 1024;
    /** New tiles written before the disk size is checked again. */
    private static final int PRUNE_EVERY_WRITES = 50;
    /** Within this distance of the train, full detail; beyond it, the coarse level. */
    /** Levels down for the far field, where the tilt compresses the ground to nothing. */
    /**
     * Imagery has no alpha worth keeping, and 16-bit halves the cost of every tile. At the
     * close zooms the tilted view wants several hundred at once, and 32-bit tiles did not
     * fit the budget: they were evicted while still on screen and re-fetched, which is
     * what flickered.
     */
    private static final BitmapFactory.Options TILE_OPTS = new BitmapFactory.Options();
    static {
        TILE_OPTS.inPreferredConfig = Bitmap.Config.RGB_565;
    }
    private final int cacheBytes;
    private final LruCache<String, Bitmap> cache;
    private final Set<String> pending = new HashSet<String>();
    private final ExecutorService pool = Executors.newFixedThreadPool(6);
    private final File dir;
    private final java.util.concurrent.atomic.AtomicBoolean pruning =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicInteger writesSincePrune =
            new java.util.concurrent.atomic.AtomicInteger();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private volatile Runnable onLoaded;
    /** The canvas transform for this frame (tilt and rotation), for working out tile screen size. */
    private final android.graphics.Matrix viewMatrix = new android.graphics.Matrix();
    private int lastZ = -1;
    private int lastDrawCount = 0;

    public TileLayer(File cacheDir) {
        dir = new File(cacheDir, "tiles");
        if (!dir.exists()) dir.mkdirs();
        long heap = Runtime.getRuntime().maxMemory();
        cacheBytes = (int) Math.max(MIN_CACHE_BYTES, Math.min(MAX_CACHE_BYTES, heap / 2));
        cache = new LruCache<String, Bitmap>(cacheBytes) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount();
            }
        };
        android.util.Log.d("Tiles", "memory cache " + (cacheBytes >> 20) + " MB (heap "
                + (heap >> 20) + " MB), disk cap " + (DISK_CAP_BYTES >> 20) + " MB");
        pruneDiskIfNeeded();
    }

    public void setOnLoaded(Runnable r) {
        onLoaded = r;
    }

    /** Drop everything: the imagery cannot be seen while the phone is in a pocket. */
    public void clear() {
        cache.evictAll();
    }

    /**
     * Shrink the cache towards a byte budget, evicting least-recently-used tiles.
     *
     * <p>{@link LruCache} only evicts on insert, so asking the system for memory back means
     * filling it to the new size; a value of zero clears it.
     */
    public void trimTo(int bytes) {
        cache.resize(bytes <= 0 ? 1 : bytes);
    }

    /** Let the cache grow back to its budget after a low-memory trim. */
    public void restoreMemory() {
        if (cache.maxSize() < cacheBytes) cache.resize(cacheBytes);
    }

    /**
     * Keep the disk cache under its cap, dropping the least recently read tiles.
     *
     * <p>Nothing used to delete these, so the folder grew with every journey. Deletion runs
     * in the download pool, never on the drawing thread, and only one pass runs at a time.
     */
    private void pruneDiskIfNeeded() {
        if (!pruning.compareAndSet(false, true)) return;
        try {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        pruneDisk();
                    } finally {
                        pruning.set(false);
                    }
                }
            });
        } catch (Exception e) {
            pruning.set(false);
        }
    }

    /** A tile file's size and time, taken once so sorting cannot see them change. */
    private static final class DiskEntry {
        final File file;
        final long at, len;
        DiskEntry(File f) { file = f; at = f.lastModified(); len = f.length(); }
    }

    private void pruneDisk() {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        java.util.ArrayList<DiskEntry> list = new java.util.ArrayList<>(files.length);
        long total = 0;
        for (File f : files) {
            DiskEntry e = new DiskEntry(f);
            list.add(e);
            total += e.len;
        }
        if (total <= DISK_CAP_BYTES) return;
        // A tile being read or written has its timestamp changed by another thread; sorting
        // on the live value made the comparator inconsistent and TimSort threw.
        list.sort((a, b) -> Long.compare(a.at, b.at));
        long target = DISK_CAP_BYTES * 8 / 10;
        int removed = 0;
        for (DiskEntry e : list) {
            if (total <= target) break;
            if (e.file.delete()) {
                total -= e.len;
                removed++;
            }
        }
        android.util.Log.d("Tiles", "disk cache " + (total >> 20) + " MB after pruning "
                + removed + " tiles");
    }

    public void draw(Canvas canvas, String projection, float centreX, float centreY,
                     float mpp, int w, int h, float anchorY) {
        draw(canvas, projection, centreX, centreY, mpp, w, h, anchorY, 1f);
    }

    /**
     * @param reachScale &gt;1 when the map is drawn through a perspective tilt, because
     *                   the tilted view shows much more ground ahead than the flat
     *                   screen rectangle covers.
     */
    public void draw(Canvas canvas, String projection, float centreX, float centreY,
                     float mpp, int w, int h, float anchorY, float reachScale) {
        draw(canvas, projection, centreX, centreY, mpp, w, h, anchorY, reachScale,
                false, 0f, 0f, 0f, 0f);
    }

    /**
     * @param tiltOn     drawn through the perspective tilt, where the view reaches far
     *                   beyond the screen rectangle in one direction
     * @param boxMinX    the area the screen covers on the flat map, in screen pixels
     * @param boxMinY    ditto
     * @param boxMaxX    ditto
     * @param boxMaxY    ditto
     */
    public void draw(Canvas canvas, String projection, float centreX, float centreY,
                     float mpp, int w, int h, float anchorY, float reachScale,
                     boolean tiltOn, float boxMinX, float boxMinY,
                     float boxMaxX, float boxMaxY) {
        if (mpp <= 0) return;
        // Tiles are drawn in flat screen coordinates and the canvas transform (tilt, rotation,
        // heading offset) is what compresses the far field. Reading it here tells us how many
        // pixels each tile will actually occupy.
        canvas.getMatrix(viewMatrix);

        // The area to draw. Tilted, it is the box the view actually covers, handed down
        // from the transform itself; flat, it is the screen plus a margin for the rotation.
        float margin = 0.5f * (float) Math.hypot(w, h) + 120f;
        float minPx, minPy, maxPx, maxPy;
        if (tiltOn) {
            minPx = boxMinX - 300f;
            maxPx = boxMaxX + 300f;
            minPy = boxMinY - 300f;
            maxPy = boxMaxY + 300f;
        } else {
            minPx = -margin;
            maxPx = w + margin;
            minPy = -margin;
            maxPy = h + margin;
        }

        double[] nw = toLatLon(projection,
                centreX + (minPx - w / 2f) * mpp, centreY - (minPy - h / 2f) * mpp);
        double[] se = toLatLon(projection,
                centreX + (maxPx - w / 2f) * mpp, centreY - (maxPy - h / 2f) * mpp);
        if (nw == null || se == null) return;

        double lat = (nw[0] + se[0]) / 2;
        double groundRes = 156543.03392 * Math.cos(Math.toRadians(lat));
        // Zoom with hysteresis. The latitude of the centre moves as the train moves, so
        // the ideal zoom drifts; snapping to the nearest level each frame made every tile
        // switch level and back, which read as the whole background flickering.
        float ideal = (float) (Math.log(groundRes / mpp) / Math.log(2));
        int z;
        if (lastZ < 0 || Math.abs(ideal - lastZ) > 0.66f) {
            z = (int) Math.round(ideal);
        } else {
            z = lastZ;
        }
        z = Math.max(3, Math.min(19, z));

        int drawZ = z;

        int x0 = lon2tile(Math.min(nw[1], se[1]), drawZ) - 1;
        int x1 = lon2tile(Math.max(nw[1], se[1]), drawZ) + 1;
        int y0 = lat2tile(Math.max(nw[0], se[0]), drawZ) - 1;
        int y1 = lat2tile(Math.min(nw[0], se[0]), drawZ) + 1;
        int maxTile = (1 << drawZ) - 1;
        x0 = Math.max(0, x0);
        y0 = Math.max(0, y0);
        x1 = Math.min(maxTile, x1);
        y1 = Math.min(maxTile, y1);

        // A coarse layer over the ground ahead. The tilted view reaches miles up the line,
        // and a fine tile out there has nothing to fall back on unless a coarse level
        // exists underneath it - which is the black at the top of the screen. Four and
        // five levels down covers two and a half miles in a few dozen tiles, and it caches
        // well.
        float aheadM = 2.5f * 1609.34f;
        float midY = (minPy + maxPy) / 2f;
        float midWorldY = centreY - (midY - h / 2f) * mpp;
        for (int k = 4; k <= 5; k++) {
            int az = Math.max(3, z - k);
            double[] an = toLatLon(projection, centreX - aheadM, midWorldY + aheadM);
            double[] as = toLatLon(projection, centreX + aheadM, midWorldY - aheadM);
            if (an == null || as == null) continue;
            int ax0 = lon2tile(Math.min(an[1], as[1]), az) - 1;
            int ax1 = lon2tile(Math.max(an[1], as[1]), az) + 1;
            int ay0 = lat2tile(Math.max(an[0], as[0]), az) - 1;
            int ay1 = lat2tile(Math.min(an[0], as[0]), az) + 1;
            int n = 0;
            for (int tx = ax0; tx <= ax1 && n < 36; tx++) {
                for (int ty = ay0; ty <= ay1 && n < 36; ty++) {
                    if (cache.get(key(az, tx, ty)) == null
                            && !pending.contains(key(az, tx, ty))) {
                        request(az, tx, ty);
                        n++;
                    }
                }
            }
        }

        // Fetch from the train outwards. At close zoom the tilted view spans hundreds of
        // tiles, and queueing them in raster order left the ones under the train - the
        // ones being looked at - at the back of the queue, so the view sat on stretched
        // coarse tiles while its own detail was fetched last.
        int midTx = (x0 + x1) / 2, midTy = (y0 + y1) / 2;
        int maxRing = Math.max(x1 - midTx, midTy - y0) + Math.max(midTx - x0, y1 - midTy);
        // The fetch queue is deliberately small. It used to take two hundred a frame, which
        // put several hundred fine tiles in flight at a close zoom: the connection could
        // not drain them, so nothing arrived and the view sat on stretched coarse tiles.
        int budget = 10;
        synchronized (pending) {
            if (pending.size() >= 110) budget = 0;
        }
        // Near tiles first, and only when the queue is draining do the far ones get asked
        // for: at a close zoom the tilt can see several hundred tiles ahead, and asking for
        // all of them at once is what starved the ones under the train.
        int pendingNow;
        synchronized (pending) {
            pendingNow = pending.size();
        }
        int nearRings = 6;                      // about 1,500 px at 256 px a tile
        int queued = 0;
        // never queue anything the view could not show anyway
        float reachPx = Math.max(Math.max(Math.abs(minPx - w / 2f), Math.abs(maxPx - w / 2f)),
                Math.max(Math.abs(minPy - h / 2f), Math.abs(maxPy - h / 2f)));
        int showRing = (int) (reachPx / 256f) + 2;
        for (int r = 0; r <= maxRing && r <= showRing && queued < budget; r++) {
            if (r > nearRings && pendingNow >= 20) break;
            for (int dx = -r; dx <= r && queued < budget; dx++) {
                for (int dy = -r; dy <= r && queued < budget; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    int tx = midTx + dx, ty = midTy + dy;
                    if (tx < x0 || tx > x1 || ty < y0 || ty > y1) continue;
                    // A tile compressed to fewer than half its pixels on screen does not
                    // need its own level: the ancestor that still covers those pixels is
                    // requested instead, shared by all the fine tiles in it.
                    float[] sb = screenBox(viewMatrix, projection, drawZ, tx, ty,
                            centreX, centreY, mpp, w, h);
                    if (sb == null) continue;
                    // Only tiles that will actually be seen: the flat bounding box of the
                    // tilted view is far larger than the screen itself, and asking for all
                    // of it filled the cache with tiles nobody can see.
                    if (sb[2] < -8f || sb[0] > w + 8f || sb[3] < -8f || sb[1] > h + 8f) continue;
                    int s = shiftFor(Math.max(sb[2] - sb[0], sb[3] - sb[1]));
                    int lz = drawZ - s, lx = tx, ly = ty;
                    if (s > 0) {
                        lx = tx >> s;
                        ly = ty >> s;
                        if (lz < 3) {
                            lz = drawZ;
                            lx = tx;
                            ly = ty;
                        }
                    }
                    if (cache.get(key(lz, lx, ly)) != null) continue;
                    if (pending.contains(key(lz, lx, ly))) continue;
                    request(lz, lx, ly);
                    queued++;
                }
            }
        }

        int drawn = 0;
        int requested = queued;
        java.util.HashSet<String> drawnCoarse = new java.util.HashSet<>();
        int fineCount = 0, coarseCount = 0;

        for (int tx = x0; tx <= x1; tx++) {
            for (int ty = y0; ty <= y1; ty++) {
                // all four corners: the grid projection skews a tile slightly, and
                // drawing it as an axis-aligned rectangle made neighbouring tiles
                // disagree by a few pixels (visible as kinks in straight roads)
                double[] tl = tileToLatLon(tx, ty, drawZ);
                double[] tr = tileToLatLon(tx + 1, ty, drawZ);
                double[] br = tileToLatLon(tx + 1, ty + 1, drawZ);
                double[] bl = tileToLatLon(tx, ty + 1, drawZ);
                float[] p0 = toScreen(projection, tl[1], tl[0], centreX, centreY, mpp, w, h);
                float[] p1 = toScreen(projection, tr[1], tr[0], centreX, centreY, mpp, w, h);
                float[] p2 = toScreen(projection, br[1], br[0], centreX, centreY, mpp, w, h);
                float[] p3 = toScreen(projection, bl[1], bl[0], centreX, centreY, mpp, w, h);
                if (p0 == null || p1 == null || p2 == null || p3 == null) continue;

                float left = Math.min(Math.min(p0[0], p1[0]), Math.min(p2[0], p3[0]));
                float right = Math.max(Math.max(p0[0], p1[0]), Math.max(p2[0], p3[0]));
                float top = Math.min(Math.min(p0[1], p1[1]), Math.min(p2[1], p3[1]));
                float bottom = Math.max(Math.max(p0[1], p1[1]), Math.max(p2[1], p3[1]));

                // the area that can be seen, worked out from the transform itself
                if (right < minPx || left > maxPx || bottom < minPy || top > maxPy) continue;

                // What the canvas transform (tilt and rotation) does to this tile's quad:
                // if it misses the screen, drawing and requesting it is wasted.
                float[] mb = mappedBox(viewMatrix, p0, p1, p2, p3);
                if (mb[2] < -8f || mb[0] > w + 8f || mb[3] < -8f || mb[1] > h + 8f) continue;
                // A far-field tile may be squeezed to a few pixels by the tilt, so its own
                // level has more detail than can be seen. Start at the nearest coarser level
                // that still covers those pixels; a missing ancestor falls back further
                // upwards, so there is never a hole in the imagery.
                int shift = shiftFor(Math.max(mb[2] - mb[0], mb[3] - mb[1]));
                if (shift == 0) fineCount++; else coarseCount++;
                Bitmap draw = null;
                while (draw == null && shift < 6) {
                    int az = drawZ - shift;
                    if (az < 3) break;
                    draw = cache.get(key(az, tx >> shift, ty >> shift));
                    if (draw == null) shift++;
                }
                if (draw == null) continue;
                float[] src;
                if (shift == 0) {
                    src = new float[]{0f, 0f, draw.getWidth(), 0f, draw.getWidth(),
                            draw.getHeight(), 0f, draw.getHeight()};
                } else {
                    float fw = draw.getWidth() / (float) (1 << shift);
                    float fh = draw.getHeight() / (float) (1 << shift);
                    float ox = (tx - ((tx >> shift) << shift)) * fw;
                    float oy = (ty - ((ty >> shift) << shift)) * fh;
                    src = new float[]{ox, oy, ox + fw, oy, ox + fw, oy + fh, ox, oy + fh};
                }
                float[] dst = {p0[0], p0[1], p1[0], p1[1], p2[0], p2[1], p3[0], p3[1]};
                Matrix m = new Matrix();
                m.setPolyToPoly(src, 0, dst, 0, 4);
                canvas.drawBitmap(draw, m, paint);
                drawn++;
            }
        }

        // only take the new level once it is the one being drawn, so the transition waits
        // for tiles instead of blanking the map
        if (z != lastZ || Math.abs(drawn - lastDrawCount) > 6) {
            android.util.Log.d("Tiles", "z=" + drawZ + " drawn=" + drawn
                    + " fine=" + fineCount + " coarse=" + coarseCount
                    + " cacheK=" + (cache.size() / 1024) + " maxK=" + (cache.maxSize() / 1024)
                    + " requested=" + requested);
            if (drawZ == z) lastZ = z;
            lastDrawCount = drawn;
        }
    }

    /**
     * How many levels down a tile can be drawn at and still cover the pixels it occupies.
     * 0 when the tile is shown at 128 px or more, rising to 5 for a few pixels.
     */
    private static int shiftFor(float screenPx) {
        if (!(screenPx > 0f) || screenPx >= 128f) return 0;
        int s = 0;
        float size = 256f;
        while (s < 5 && size / 2f >= screenPx) {
            size /= 2f;
            s++;
        }
        return s;
    }

    /** Bounding box {minX, minY, maxX, maxY} of a tile's quad after the canvas transform. */
    private static float[] mappedBox(android.graphics.Matrix vm, float[] p0, float[] p1,
                                     float[] p2, float[] p3) {
        float[] pts = {p0[0], p0[1], p1[0], p1[1], p2[0], p2[1], p3[0], p3[1]};
        vm.mapPoints(pts);
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < 8; i += 2) {
            if (pts[i] < minX) minX = pts[i];
            if (pts[i] > maxX) maxX = pts[i];
            if (pts[i + 1] < minY) minY = pts[i + 1];
            if (pts[i + 1] > maxY) maxY = pts[i + 1];
        }
        return new float[]{minX, minY, maxX, maxY};
    }

    /** The same, worked out from the tile's geography (used before the tile is drawn). */
    private float[] screenBox(android.graphics.Matrix vm, String projection, int z, int tx,
                              int ty, float centreX, float centreY, float mpp, int w, int h) {
        double[] tl = tileToLatLon(tx, ty, z);
        double[] tr = tileToLatLon(tx + 1, ty, z);
        double[] br = tileToLatLon(tx + 1, ty + 1, z);
        double[] bl = tileToLatLon(tx, ty + 1, z);
        float[] p0 = toScreen(projection, tl[1], tl[0], centreX, centreY, mpp, w, h);
        float[] p1 = toScreen(projection, tr[1], tr[0], centreX, centreY, mpp, w, h);
        float[] p2 = toScreen(projection, br[1], br[0], centreX, centreY, mpp, w, h);
        float[] p3 = toScreen(projection, bl[1], bl[0], centreX, centreY, mpp, w, h);
        if (p0 == null || p1 == null || p2 == null || p3 == null) return null;
        return mappedBox(vm, p0, p1, p2, p3);
    }

    private static String key(int z, int x, int y) {
        return z + "/" + x + "/" + y;
    }

    /** Index of a tile at {@code fromZ} expressed at {@code toZ} (halving or doubling). */
    private static int tileAt(int i, int fromZ, int toZ) {
        if (toZ > fromZ) return i << (toZ - fromZ);
        return i >> (fromZ - toZ);
    }

    private void request(final int z, final int tx, final int ty) {
        final String k = key(z, tx, ty);
        synchronized (pending) {
            if (pending.contains(k)) return;
            pending.add(k);
        }
        pool.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bmp = null;
                File f = new File(dir, k.replace('/', '_') + ".png");
                if (f.exists()) {
                    bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), TILE_OPTS);
                    if (bmp != null) {
                        //noinspection ResultOfMethodCallIgnored
                        f.setLastModified(System.currentTimeMillis());   // recently used
                    }
                }
                if (bmp == null) {
                    try {
                        HttpURLConnection c = (HttpURLConnection) new URL(
                                String.format(Locale.US, URL_FMT, z, ty, tx)).openConnection();
                        c.setConnectTimeout(10000);
                        c.setReadTimeout(15000);
                        c.setRequestProperty("User-Agent", "RailwayToolkit/0.1");
                        InputStream in = c.getInputStream();
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                        in.close();
                        byte[] data = bos.toByteArray();
                        bmp = BitmapFactory.decodeByteArray(data, 0, data.length, TILE_OPTS);
                        if (bmp != null) {
                            try {
                                FileOutputStream out = new FileOutputStream(f);
                                out.write(data);
                                out.close();
                                //noinspection ResultOfMethodCallIgnored
                                f.setLastModified(System.currentTimeMillis());
                                if (writesSincePrune.incrementAndGet() >= PRUNE_EVERY_WRITES) {
                                    writesSincePrune.set(0);
                                    pruneDiskIfNeeded();
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    } catch (Exception e) {
                        android.util.Log.d("Tiles", "fetch failed " + k + " " + e);
                    }
                }
                synchronized (pending) {
                    pending.remove(k);
                }
                if (bmp != null) {
                    cache.put(k, bmp);
                    Runnable r = onLoaded;
                    if (r != null) r.run();
                }
            }
        });
    }

    // --- Web Mercator helpers -------------------------------------------------
    private static int lon2tile(double lon, int z) {
        return (int) Math.floor((lon + 180.0) / 360.0 * (1 << z));
    }

    private static int lat2tile(double lat, int z) {
        double r = Math.toRadians(lat);
        return (int) Math.floor((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * (1 << z));
    }

    private static double[] tileToLatLon(int x, int y, int z) {
        double n = (double) (1 << z);
        double lon = x / n * 360.0 - 180.0;
        double lat = Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y / n))));
        return new double[]{lat, lon};
    }

    private static float[] toScreen(String projection, double lon, double lat,
                                    float centreX, float centreY, float mpp,
                                    int w, int h) {
        double[] g = Projection.toGrid(projection, lon, lat);
        if (g == null) return null;
        // grid +Y is north and screen Y grows downward
        return new float[]{(float) ((g[0] - centreX) / mpp + w / 2f),
                (float) (h / 2f - (g[1] - centreY) / mpp)};
    }

    /** Numeric inverse of the grid projection, good to a few centimetres. */
    private static double[] toLatLon(String projection, float x, float y) {
        double lat = 52.5, lon = -1.8;
        for (int i = 0; i < 40; i++) {
            double[] g = Projection.toGrid(projection, lon, lat);
            if (g == null) return null;
            double dx = x - g[0];
            double dy = y - g[1];
            if (Math.abs(dx) < 0.2 && Math.abs(dy) < 0.2) break;
            lat += dy / 111320.0;
            lon += dx / (111320.0 * Math.cos(Math.toRadians(lat)));
        }
        return new double[]{lat, lon};
    }
}
