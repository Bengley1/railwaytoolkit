package uk.co.rg21.mileposts.mod;

import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Point layers from the track model: mileage posts, and the nodes where tracks meet.
 *
 * <p>Both are small enough to hold as plain arrays. A mileage post carries its value in miles
 * (or chains), which is the authoritative figure the chainage readout is judged against; a
 * node carries its valency, the number of tracks that meet there, which is what makes it
 * pointwork worth marking.
 */
public final class TrackPoints {

    private float[] x, y, value;
    private byte[] flag;
    private int count;
    private boolean loaded;

    public boolean load(AssetManager assets, String name) {
        try (InputStream in = assets.open(name)) {
            byte[] data = readAll(in);
            if (data.length < 20) return false;
            int originX = readInt(data, 8), originY = readInt(data, 12);
            count = readInt(data, 16);
            // long arithmetic: a corrupted count must not overflow into a passing check
            if (count <= 0 || 20L + (long) count * 13L > data.length) return false;
            x = new float[count];
            y = new float[count];
            value = new float[count];
            flag = new byte[count];
            int p = 20;
            for (int i = 0; i < count; i++) {
                x[i] = originX + readInt(data, p);
                y[i] = originY + readInt(data, p + 4);
                value[i] = Float.intBitsToFloat(readInt(data, p + 8));
                flag[i] = data[p + 12];
                p += 13;
            }
            loaded = true;
            android.util.Log.d("TrackPoints", name + ": " + count + " points");
            return true;
        } catch (IOException e) {
            android.util.Log.w("TrackPoints", "no " + name + ": " + e);
            return false;
        }
    }

    public boolean isLoaded() {
        return loaded;
    }

    public int count() {
        return count;
    }

    public float x(int i) {
        return x[i];
    }

    public float y(int i) {
        return y[i];
    }

    /** Miles for a mileage post, tracks meeting for a node. */
    public float value(int i) {
        return value[i];
    }

    /** 1 for a mileage post in miles, 0 for chains or a node. */
    public int flag(int i) {
        return flag[i];
    }

    private static int readInt(byte[] d, int p) {
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8)
                | ((d[p + 2] & 0xFF) << 16) | ((d[p + 3] & 0xFF) << 24);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 19);
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
