package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;

/**
 * Named junctions, from the feature file rather than the waypoint file.
 *
 * <p>The waypoints only carry ELR connections - "Connection to LEC4" and so on - which is
 * why a recording through Stafford showed none of the junctions it had actually passed.
 * The named junctions are in features_gb.txt as type J, with a name and a position, and
 * that is what a driver reading the file back expects to see.
 */
public final class JunctionIndex {

    public static final class Junction {
        public final String name;
        public final float x, y;
        Junction(String name, float x, float y) {
            this.name = name;
            this.x = x;
            this.y = y;
        }
    }

    private static ArrayList<Junction> cache;

    private JunctionIndex() {
    }

    /** Forget the list, for when the data it came from has been replaced. */
    public static synchronized void clear() {
        cache = null;
    }

    /** Junctions for the given dataset, loaded once per process. */
    public static synchronized ArrayList<Junction> load(Context ctx, RailData data) {
        if (cache != null) return cache;
        ArrayList<Junction> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                ctx.getAssets().open("features_gb.txt"), "ISO-8859-1"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("J\t")) continue;
                String[] f = line.split("\t");
                if (f.length < 4) continue;
                try {
                    double lat = Double.parseDouble(f[2]);
                    double lon = Double.parseDouble(f[3]);
                    double[] xy = Projection.toGrid(data.projection, lon, lat);
                    if (xy == null) continue;
                    // The feature file lists some junctions more than once, a few metres
                    // apart. Two markers for one place is what the recording must not do.
                    boolean duplicate = false;
                    for (Junction existing : out) {
                        if (existing.name.equalsIgnoreCase(f[1])
                                && Math.hypot(existing.x - xy[0], existing.y - xy[1]) < 400) {
                            duplicate = true;
                            break;
                        }
                    }
                    if (duplicate) continue;
                    out.add(new Junction(f[1], (float) xy[0], (float) xy[1]));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception e) {
            Log.d("GpxDbg", "junctions: " + e.getMessage());
        }
        cache = out;
        Log.d("GpxDbg", "junctions loaded: " + out.size());
        return out;
    }
}
