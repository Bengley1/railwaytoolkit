package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;

/**
 * Towns and villages near the railway, for naming stops in the middle of nowhere.
 *
 * <p>A stop well away from any station, junction or ELR connection still needs a name a
 * driver recognises. These come from places_gb.txt, which the map already uses for its
 * place labels, so a stop between junctions reads "Near Madeley" rather than "Stop".
 */
public final class PlaceIndex {

    public static final class Place {
        public final String name;
        public final float x, y;
        Place(String name, float x, float y) {
            this.name = name;
            this.x = x;
            this.y = y;
        }
    }

    private static ArrayList<Place> cache;

    private PlaceIndex() {
    }

    /** Forget the list, for when the data it came from has been replaced. */
    public static synchronized void clear() {
        cache = null;
    }

    public static synchronized ArrayList<Place> load(Context ctx, RailData data) {
        if (cache != null) return cache;
        ArrayList<Place> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                ctx.getAssets().open("places_gb.txt"), "ISO-8859-1"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("#")) continue;
                String[] f = line.split("\t");
                if (f.length < 4) continue;
                try {
                    double lat = Double.parseDouble(f[2]);
                    double lon = Double.parseDouble(f[3]);
                    double[] xy = Projection.toGrid(data.projection, lon, lat);
                    if (xy == null) continue;
                    out.add(new Place(f[1], (float) xy[0], (float) xy[1]));
                } catch (NumberFormatException ignored) {
                }
            }
        } catch (Exception e) {
            Log.d("GpxDbg", "places: " + e.getMessage());
        }
        cache = out;
        Log.d("GpxDbg", "places loaded: " + out.size());
        return out;
    }
}
