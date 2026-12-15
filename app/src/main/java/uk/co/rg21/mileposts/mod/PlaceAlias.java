package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Names the driver has given to places, remembered by position.
 *
 * <p>When a recording is saved with a From or To that differs from the automatic name, the
 * place it was given to is kept with that name. A later recording started or stopped within
 * 50 m of that place uses the driver's name instead of the automatic one.
 */
final class PlaceAlias {

    private static final String TAG = "PlaceAlias";
    private static final String FILE = "place_names.tsv";
    /** How close a place has to be to the remembered one to share its name. */
    private static final float WITHIN_M = 50f;

    private PlaceAlias() {
    }

    private static final class Entry {
        float x, y;
        String name;
    }

    /**
     * The remembered name for a place near the points given, or {@code automatic} if none.
     *
     * @param placeX placeY position of the named place the automatic name came from, or NaN
     * @param fixX   fixY   position the recording was at
     */
    static synchronized String nameAt(Context c, float placeX, float placeY, float fixX,
                                      float fixY, String automatic) {
        if (c == null) return automatic;
        Entry best = null;
        float bestD = WITHIN_M;
        for (Entry e : load(c)) {
            float d = Float.MAX_VALUE;
            if (!Float.isNaN(placeX) && !Float.isNaN(placeY)) {
                d = (float) Math.hypot(e.x - placeX, e.y - placeY);
            }
            if (!Float.isNaN(fixX) && !Float.isNaN(fixY)) {
                d = Math.min(d, (float) Math.hypot(e.x - fixX, e.y - fixY));
            }
            if (d <= bestD) {
                bestD = d;
                best = e;
            }
        }
        return best != null && best.name != null && !best.name.isEmpty()
                ? best.name : automatic;
    }

    /** Remember the driver's name for a place at (x, y), replacing any name within 50 m. */
    static synchronized void remember(Context c, float x, float y, String name) {
        if (c == null || Float.isNaN(x) || Float.isNaN(y) || name == null) return;
        String n = name.trim().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
        if (n.isEmpty()) return;
        java.util.ArrayList<Entry> kept = new java.util.ArrayList<>();
        boolean placed = false;
        for (Entry e : load(c)) {
            if (Math.hypot(e.x - x, e.y - y) <= WITHIN_M) {
                if (!placed) {
                    e.x = x;
                    e.y = y;
                    e.name = n;
                    kept.add(e);
                    placed = true;
                }
            } else {
                kept.add(e);
            }
        }
        if (!placed) {
            Entry e = new Entry();
            e.x = x;
            e.y = y;
            e.name = n;
            kept.add(e);
        }
        save(c, kept);
        Log.d(TAG, "remembered '" + n + "' at " + Math.round(x) + "," + Math.round(y));
    }

    private static java.util.ArrayList<Entry> load(Context c) {
        java.util.ArrayList<Entry> out = new java.util.ArrayList<>();
        File f = new File(c.getFilesDir(), FILE);
        if (!f.isFile()) return out;
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", -1);
                if (p.length < 3) continue;
                Entry e = new Entry();
                e.x = Float.parseFloat(p[0]);
                e.y = Float.parseFloat(p[1]);
                e.name = p[2];
                out.add(e);
            }
        } catch (Exception e) {
            Log.w(TAG, "could not read remembered names: " + e);
        }
        return out;
    }

    private static void save(Context c, java.util.ArrayList<Entry> list) {
        File dir = c.getFilesDir();
        File f = new File(dir, FILE);
        File tmp = new File(dir, FILE + ".tmp");
        try {
            StringBuilder sb = new StringBuilder();
            for (Entry e : list) {
                sb.append(String.format(java.util.Locale.UK, "%.2f\t%.2f\t%s%n",
                        e.x, e.y, e.name));
            }
            byte[] b = sb.toString().getBytes(StandardCharsets.UTF_8);
            Files.write(tmp.toPath(), b);
            if (!tmp.renameTo(f)) {
                Files.write(f.toPath(), b);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "could not save remembered names: " + e);
        }
    }
}
