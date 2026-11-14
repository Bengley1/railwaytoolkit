package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;

/**
 * One dataset, one fingerprint.
 *
 * <p>The map, the router, the recents and the recorded markers all read the same bundled
 * files - but each of them keeps something derived from those files: a junction list, a
 * name set, a cached summary of a recording. When the data changes, those derived copies
 * are what once made a renamed or deleted place keep its old name: the file had been
 * replaced, the thing that had already read it had not.
 *
 * <p>So the data files are hashed, the hash is kept, and a change is used to throw away
 * everything derived from them. The fingerprint is also shown in Settings, so it is
 * possible to say at a glance which dataset a phone is actually running.
 */
public final class Dataset {

    /** Files that make up the dataset the app draws, routes and names from. */
    private static final String[] FILES = {
            "linedata_gb.txt", "waypoints_gb.txt", "features_gb.txt", "places_gb.txt",
            "speeds_gb.txt", "maxspeed_gb.txt", "lineruns_gb.txt",
            "tiploc_junctions_gb.txt",
            // the track model is data too: a change to it must invalidate the same caches
            "trackdetail_gb.bin", "tracknodes_gb.bin", "mileageposts_gb.bin",
    };

    /** Where the fingerprint of the last run is kept. */
    static final String PREF = "datasetStamp";

    private static String memo;

    private Dataset() {
    }

    /** A short, stable fingerprint of the data files, computed once per process. */
    public static synchronized String stamp(Context ctx) {
        if (memo != null) return memo;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String name : FILES) {
                try (InputStream in = ctx.getAssets().open(name)) {
                    byte[] buf = new byte[1 << 16];
                    int n;
                    while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
                } catch (Exception missing) {
                    // a file that is not in this build contributes nothing, and says so by
                    // not being part of the hash rather than by breaking it
                    md.update((byte) 0x1F);
                }
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            memo = sb.toString();
        } catch (Exception e) {
            memo = "unknown";
        }
        return memo;
    }

    /**
     * Compare the dataset with the one last seen, discarding what was derived from it.
     *
     * @return a description of the change, or null when the data is the same as last run
     */
    public static String check(Context ctx, SharedPreferences prefs) {
        String now = stamp(ctx);
        String before = prefs.getString(PREF, null);
        if (now.equals(before)) return null;
        prefs.edit().putString(PREF, now).apply();
        if (before == null) return null;      // first run: nothing derived to discard

        // Everything that kept a copy of a name or a place goes: the summaries of the
        // recordings, which hold stop and station names, and the name set the statistics use
        // to recognise a stop.
        File dir = ctx.getFilesDir();
        File[] files = dir == null ? null : dir.listFiles();
        int dropped = 0;
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (n.startsWith("stats_cache") && n.endsWith(".txt") && f.delete()) dropped++;
            }
        }
        GpxLibrary.forgetNames();
        JunctionIndex.clear();
        PlaceIndex.clear();
        android.util.Log.d("DataDbg", "dataset changed " + before + " -> " + now
                + ", discarded " + dropped + " cached summar" + (dropped == 1 ? "y" : "ies"));
        return "Dataset changed (" + before + " -> " + now + "). Cached summaries and names "
                + "were discarded and will be rebuilt.";
    }
}
