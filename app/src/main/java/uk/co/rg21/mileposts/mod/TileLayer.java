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
     * The tile cache. This has to stay modest: tiles are decoded natively, and running the
     * process out of memory does not raise an OutOfMemoryError that can be caught -
     * allocator failure aborts the process outright. At 16 bits a tile is about 131 kB, so
     * this is around 1,000 of them, which covers the view and its neighbourhood.
     */
    private static final int CACHE_BYTES = 128 * 1024 * 1024;
    /** Within this distance of the train, full detail; beyond it, the coarse level. */
    private static final float FINE_RADIUS_PX = 1500f;
    /** Levels down for the far field, where the tilt compresses the ground to nothing. */
    private static final int FAR_SHIFT = 0;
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
    private final LruCache<String, Bitmap> cache =
            new LruCache<String, Bitmap>(CACHE_BYTES) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };
    private final Set<String> pending = new HashSet<String>();
    private final ExecutorService pool = Executors.newFixedThreadPool(6);
    private final File dir;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private volatile Runnable onLoaded;
    private int lastZ = -1;
    private int lastDrawCount = 0;

    public TileLayer(File cacheDir) {
        dir = new File(cacheDir, "tiles");
        if (!dir.exists()) dir.mkdirs();
    }

    public void setOnLoaded(Runnable r) {
        onLoaded = r;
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
                false, 0f, 0f, 0f);
    }

    /**
     * @param tiltOn     drawn through the perspective tilt, where the view reaches far
     *                   beyond the screen rectangle in one direction
     * @param anchorSx   the train, in pre-tilt screen coordinates
     * @param anchorSy   the train, in pre-tilt screen coordinates
     * @param tiltRadius how far from the train the tilted view can reach, in pixels
     */
    public void draw(Canvas canvas, String projection, float centreX, float centreY,
                     float mpp, int w, int h, float anchorY, float reachScale,
                     boolean tiltOn, float anchorSx, float anchorSy, float tiltRadius) {
        if (mpp <= 0) return;

        // heading-up translates the canvas, so the world point at the centre of the
        // screen is anchorY*mpp north of centreY
        float fetchY = centreY + anchorY * mpp;
        // The visible area is the screen diagonal, but the anchor translate moves the
        // whole map away from the fetch centre: without adding |anchorY| the corners
        // in the direction of travel fall outside the fetched square and stay blank.
        float radius = (0.5f * (float) Math.hypot(w, h) + Math.abs(anchorY)) * 1.25f
                * Math.max(1f, reachScale);

        double[] nw = toLatLon(projection, centreX - radius * mpp, fetchY + radius * mpp);
        double[] se = toLatLon(projection, centreX + radius * mpp, fetchY - radius * mpp);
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
        for (int k = 4; k <= 5; k++) {
            int az = Math.max(3, z - k);
            double[] an = toLatLon(projection, centreX - aheadM, fetchY + aheadM);
            double[] as = toLatLon(projection, centreX + aheadM, fetchY - aheadM);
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
        int showRing = tiltOn ? (int) (tiltRadius / 256f) + 2 : maxRing;
        for (int r = 0; r <= maxRing && r <= showRing && queued < budget; r++) {
            if (r > nearRings && pendingNow >= 20) break;
            for (int dx = -r; dx <= r && queued < budget; dx++) {
                for (int dy = -r; dy <= r && queued < budget; dy++) {
                    if (Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    int tx = midTx + dx, ty = midTy + dy;
                    if (tx < x0 || tx > x1 || ty < y0 || ty > y1) continue;
                    int wShift = (r > 6) ? FAR_SHIFT : 0;
                    if (drawZ - wShift < 3) wShift = 0;
                    int lz = drawZ - wShift;
                    int lx = tx >> wShift, ly = ty >> wShift;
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
        // heading-up rotates the canvas, so a tile can appear on screen from as far out
        // as the screen diagonal - but no further. The old margin of one and a half
        // screen heights drew well over a thousand tiles a frame.
        float margin = 0.5f * (float) Math.hypot(w, h) + 120f;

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

                // Which tiles can be seen. Flat, that is the screen plus the rotation
                // margin. Tilted, it is a circle from the train: the projection reaches
                // thousands of pixels past the top of the screen, and testing against the
                // screen rectangle first is what cut the far field off and left the wedge.
                if (tiltOn) {
                    // distance to the tile itself, not to its centre: a tile that only
                    // clips the edge of the reach still covers part of the view, and
                    // testing the centre forced the reach to be half a tile wider than it
                    // needed to be, which is a lot of extra tiles at these zooms
                    float nx = Math.max(left, Math.min(anchorSx, right));
                    float ny = Math.max(top, Math.min(anchorSy, bottom));
                    if (Math.hypot(nx - anchorSx, ny - anchorSy) > tiltRadius) continue;
                } else if (right < -margin || left > w + margin
                        || bottom < -margin || top > h + margin) {
                    continue;
                }

                // Full detail only near the train. Further out the projection compresses
                // the ground so hard that a coarse tile is indistinguishable, and asking
                // for fine tiles across the whole far field was hundreds of them: the
                // working set did not fit, so tiles were evicted and re-fetched every
                // frame, which flickered the sharp ones in and out.
                float tcx = (tiltOn ? (left + right) / 2f : 0f);
                float tcy = (tiltOn ? (top + bottom) / 2f : 0f);
                float distToTrain = tiltOn ? (float) Math.hypot(tcx - anchorSx, tcy - anchorSy) : 0f;
                int wantShift = (tiltOn && distToTrain > FINE_RADIUS_PX) ? FAR_SHIFT : 0;
                if (drawZ - wantShift < 3) wantShift = 0;
                // One coarse tile covers a block of fine positions: draw it once, at the
                // first one encountered, rather than once per position. Testing for the
                // block corner skipped the strip at the edge of the loop, which is why the
                // wedges came back.
                if (wantShift > 0 && !drawnCoarse.add(key(drawZ - wantShift,
                        tx >> wantShift, ty >> wantShift))) {
                    continue;
                }
                int levelZ = drawZ - wantShift;
                int levelX = tx >> wantShift, levelY = ty >> wantShift;
                Bitmap bmp = cache.get(key(levelZ, levelX, levelY));
                // A missing tile falls back to its nearest cached ancestor, stretched to
                // fit the same square. That way there is never a hole in the imagery: the
                // coarse levels are few, cheap and stay in cache, so something is always
                // there to draw.
                int shift = wantShift;
                Bitmap draw = bmp;
                while (draw == null && shift < 6) {
                    shift++;
                    int az = drawZ - shift;
                    if (az < 3) break;
                    draw = cache.get(key(az, tx >> shift, ty >> shift));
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
                    + " requested=" + requested);
            if (drawZ == z) lastZ = z;
            lastDrawCount = drawn;
        }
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
