package uk.co.rg21.mileposts.mod;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Records a journey as GPX.
 *
 * <p>Three kinds of information go into one file:
 *
 * <ul>
 *   <li><b>The track</b> - a point per fix with speed, so the whole run can be replayed and
 *       coloured by speed in tools that read the extension.</li>
 *   <li><b>Waypoints</b> - every station and junction passed, with the time, and for
 *       stations the arrival and departure where the train stopped. Crossings and tunnels
 *       are deliberately excluded: they are not what the recording is for.</li>
 *   <li><b>Stops</b> - anywhere the train came to a stand, however briefly, with its
 *       arrival and departure times.</li>
 * </ul>
 *
 * <p>Speed is written in the standard {@code <speed>} element, in metres per second, which
 * is what Garmin, Google Earth and most converters read. Units are not duplicated: a second
 * copy in mph cost about a quarter of the file and told nothing new.
 */
public final class GpxRecorder {

    private static final String TAG = "GpxDbg";
    /** Two marks with the same name are the same place only within this distance. */
    private static final float SAME_PLACE_M = 500f;
    private static final float STOPPED_MPS = 1.5f;
    /** Speed is averaged over this window, long enough to be stable at walking pace. */
    private static final long WINDOW_MS = 5000L;

    /** A point on the track. */
    public static final class Fix {
        public double lat, lon;
        public long timeMs;
        public float speedMps;
        /** Height above sea level, and whether the fix carried one at all. */
        public double ele;
        public boolean hasEle;
        Fix(double lat, double lon, long timeMs, float speedMps) {
            this.lat = lat; this.lon = lon; this.timeMs = timeMs; this.speedMps = speedMps;
        }
    }

    /** A named place passed, or a stop made. */
    public static final class Mark {
        public String kind;          // "station" | "junction" | "stop"
        public String name;
        public double lat, lon;
        public long arriveMs;
        public long departMs;
        /** True when the train actually stood at this place rather than passing through. */
        public boolean stopped;
        /** True when the arrival or departure is not worth recording, as at either end. */
        public boolean hideArrive, hideDepart;
        /** Every pass over this place, in order; one marker, many times. */
        public final ArrayList<Long> passes = new ArrayList<>();
        /** The speed at each of those passes, one for one with passes. */
        public final ArrayList<Float> passSpeeds = new ArrayList<>();
        Mark(String kind, String name, double lat, double lon, long at) {
            this.kind = kind; this.name = name; this.lat = lat; this.lon = lon;
            this.arriveMs = at; this.departMs = at;
        }
    }

    private final ArrayList<Fix> fixes = new ArrayList<>();
    private final ArrayList<Mark> marks = new ArrayList<>();
    private final ArrayList<String> log = new ArrayList<>();

    private boolean recording;
    private boolean paused;
    /** Distance covered since the recording began, in metres. */
    private double distanceM;
    /** Time actually recording, pauses excluded. */
    private long activeMs;
    private long runningSinceMs;
    private long startMs;
    private long endMs;

    /** When the recording stopped, or 0 while it is still running. */
    public long endMs() {
        return endMs;
    }


    private long pauseStartedMs;

    private Mark currentStop;
    private long stillSinceMs;

    public boolean isRecording() {
        return recording;
    }

    public boolean isPaused() {
        return paused;
    }

    /** Read-only view of the track, for the CSV. */
    public java.util.List<Fix> fixesView() {
        return fixes;
    }

    public int pointCount() {
        return fixes.size();
    }

    public long startMs() {
        return startMs;
    }

    /** Miles covered since the recording began. */
    public double miles() {
        return distanceM / 1609.344;
    }

    /** Time spent recording, with any pauses taken out. */
    public long elapsedMs() {
        long total = activeMs;
        if (recording && !paused && runningSinceMs > 0L) {
            total += System.currentTimeMillis() - runningSinceMs;
        }
        return total;
    }

    public String headcode = "";
    /** Where the run began and ended, in words, for the file name. */
    public String startPlace = "";
    public String endPlace = "";
    /** Set by the stop that finalises this recording, and handed back with its file. */
    public String stopId;
    public String loco1 = "";
    public String loco2 = "";

    // ------------------------------------------------------------------ control

    /**
     * Context for the working copy, so a recording survives the process being killed.
     * Held weakly: the recorder outlives screens.
     */
    private java.lang.ref.WeakReference<Context> appCtx;
    /** When the working copy was last written. */
    private long lastCheckpointMs;

    /** Name of the working copy, in app storage, rewritten while recording. */
    public static final String WORK_FILE = "recording-in-progress.gpx";

    /** Give the recorder a context so it can keep a working copy on disk. */
    public void attach(Context c) {
        appCtx = c == null ? null : new java.lang.ref.WeakReference<>(c.getApplicationContext());
    }

    private Context ctx() {
        return appCtx == null ? null : appCtx.get();
    }

    /**
     * Rewrite the working copy, at most once every fifteen seconds.
     *
     * <p>Until now the file was built once, when recording stopped, so anything that killed
     * the process lost the whole session - which is exactly what a night's recording was
     * lost to. Now the GPX being built is written out as it goes, so a kill costs seconds.
     * Written to a temporary name and renamed, so a kill mid-write cannot leave a truncated
     * file behind.
     */
    private void checkpoint() {
        if (replaying) return;      // the copy being replayed is the only copy until it ends
        long now = System.currentTimeMillis();
        if (now - lastCheckpointMs < 15000L) return;
        writeCheckpoint();
    }

    /** Write the working copy now, whatever the time since the last one. */
    public boolean checkpointNow() {
        return writeCheckpoint();
    }

    private boolean writeCheckpoint() {
        Context c = ctx();
        if (c == null) return false;
        lastCheckpointMs = System.currentTimeMillis();
        try {
            String gpx = buildGpx("Recording in progress");
            java.io.File dir = c.getFilesDir();
            java.io.File tmp = new java.io.File(dir, WORK_FILE + ".tmp");
            java.io.File live = new java.io.File(dir, WORK_FILE);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(gpx.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(live)) {
                // rename can fail if the target exists on some storage; replace explicitly
                //noinspection ResultOfMethodCallIgnored
                live.delete();
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(live);
            }
            Log.d(TAG, "checkpoint: " + fixes.size() + " points, " + gpx.length() + " bytes");
            return live.isFile();
        } catch (Exception e) {
            Log.w(TAG, "checkpoint failed: " + e);
            return false;
        }
    }

    // ----- carrying on after Android kills the recorder ---------------------------

    /** True while an earlier copy is being fed back in: no checkpoints until it is all in. */
    boolean replaying;
    /** The working copy that start() moved aside, if there was one. */
    public java.io.File lastKept;
    /** When the recording was last brought back after a kill, or 0 if it never was. */
    public long restartedAtMs;
    /** Fix indices where a new track segment begins: the first fix after each restart. */
    private final ArrayList<Integer> breaks = new ArrayList<>();

    /** Begin a new track segment at the next fix: positions stopped here and carry on later. */
    public void markBreak() {
        if (fixes.isEmpty()) return;
        int at = fixes.size();
        if (breaks.isEmpty() || breaks.get(breaks.size() - 1) != at) breaks.add(at);
    }

    /** Take the start time from the earlier copy, so the run is timed from its real start. */
    void restoreStart(long ms) {
        if (ms <= 0L) return;
        startMs = ms;
        if (runningSinceMs > 0L) runningSinceMs = ms;
    }

    /** One track point read back from a file. */
    static final class SavedFix {
        double lat, lon, ele = Double.NaN;
        long timeMs;
        float speedMps;
        /** True for the first point of a track segment after the first. */
        boolean newSegment;
    }

    private static final java.util.regex.Pattern TRKPT = java.util.regex.Pattern.compile(
            "<trkpt lat=\"([-0-9.]+)\" lon=\"([-0-9.]+)\">(?:<ele>([-0-9.]+)</ele>)?"
                    + "<time>([^<]+)</time>(?:<extensions><speed>([-0-9.]+)</speed>)?");

    /** Read the track points of a working copy this recorder wrote, in order. */
    static ArrayList<SavedFix> readFixes(java.io.File f) {
        ArrayList<SavedFix> out = new ArrayList<>();
        if (f == null || !f.isFile()) return out;
        String text;
        try {
            text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "could not read " + f.getName() + ": " + e);
            return out;
        }
        java.text.SimpleDateFormat iso =
                new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.UK);
        iso.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        int seg = 0;
        boolean pendingBreak = false;
        int nextSeg = text.indexOf("<trkseg>");
        java.util.regex.Matcher m = TRKPT.matcher(text);
        while (m.find()) {
            // every <trkseg> after the first one passed marks a restart
            while (nextSeg >= 0 && nextSeg < m.start()) {
                if (seg++ > 0) pendingBreak = true;
                nextSeg = text.indexOf("<trkseg>", nextSeg + 8);
            }
            try {
                SavedFix s = new SavedFix();
                s.lat = Double.parseDouble(m.group(1));
                s.lon = Double.parseDouble(m.group(2));
                if (m.group(3) != null) s.ele = Double.parseDouble(m.group(3));
                java.util.Date d = iso.parse(m.group(4));
                if (d == null) continue;
                s.timeMs = d.getTime();
                s.speedMps = m.group(5) == null ? 0f : Float.parseFloat(m.group(5));
                s.newSegment = pendingBreak && !out.isEmpty();
                pendingBreak = false;
                out.add(s);
            } catch (Exception ignored) {
                // one unreadable point is not a reason to drop the rest
            }
        }
        return out;
    }

    /** How many track points a file holds. */
    static int countFixes(java.io.File f) {
        if (f == null || !f.isFile()) return 0;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            int n = 0, i = 0;
            while ((i = text.indexOf("<trkpt ", i)) >= 0) { n++; i += 7; }
            return n;
        } catch (Exception e) {
            return Integer.MAX_VALUE;       // unreadable: treat it as precious, never delete
        }
    }

    // ----- state and finalising, for the process the screen is not in -------------

    /** The shared record the screen reads: same file, same keys, one writer. */
    private static final String STATE_PREFS = "recording";

    /**
     * The state file the screen reads.
     *
     * <p>Not shared preferences: those are cached per process, so what the service writes in
     * its own process is invisible to the screen's. That is why the pause and stop buttons
     * never appeared - the screen was reading a snapshot taken before the recording started,
     * and would have gone on doing so. A small file, rewritten atomically, has no such
     * problem.
     */
    public static final String STATE_FILE = "rec-state.txt";

    /** Publish what the recording is doing, so the screen does not need this object. */
    public void publishState(Context c) {
        if (c == null) return;
        // Keep any finished-file details that are already published: this runs once a second
        // while recording and once more at the end, and must never erase the hand-off.
        java.util.Properties kept = new java.util.Properties();
        java.io.File prior = new java.io.File(c.getFilesDir(), STATE_FILE);
        if (prior.isFile()) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(prior)) {
                kept.load(in);
            } catch (Exception ignored) {
            }
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append("recording=").append(isRecording() ? 1 : 0).append('\n');
        sb.append("paused=").append(isPaused() ? 1 : 0).append('\n');
        sb.append("points=").append(isRecording() ? pointCount() : 0).append('\n');
        sb.append("miles=").append(String.format(java.util.Locale.UK, "%.2f",
                isRecording() ? miles() : 0.0)).append('\n');
        sb.append("startMs=").append(isRecording() ? startMs : 0L).append('\n');
        sb.append("stopMs=").append(endMs).append('\n');
        sb.append("headcode=").append(oneLine(headcode)).append('\n');
        sb.append("loco1=").append(oneLine(loco1)).append('\n');
        sb.append("loco2=").append(oneLine(loco2)).append('\n');
        sb.append("startPlace=").append(oneLine(startPlace)).append('\n');
        sb.append("endPlace=").append(oneLine(endPlace)).append('\n');
        // so the screen can say the recorder was killed and brought back
        if (isRecording() && restartedAtMs > 0L) {
            sb.append("restartedAtMs=").append(restartedAtMs).append('\n');
            sb.append("gapFromMs=").append(lastGapFromMs()).append('\n');
        }
        // Not while a new recording runs, though: a hand-off still lying here then belongs
        // to an earlier run, and carried forward it was filed as this run's save.
        if (isRecording()) kept.clear();
        for (String name : new String[]{"finalId", "finalGpxPath", "finalCsvPath", "finalName",
                "finalPoints", "finalMiles", "finalStartedMs", "finalEndedMs"}) {
            String v = kept.getProperty(name);
            if (v != null && !v.isEmpty()) sb.append(name).append('=').append(v).append('\n');
        }
        writeStateFile(c, sb.toString());
    }

    /** Publish the state after the file has been written, including where it is. */
    public void publishFinal(Context c, String gpxPath, String csvPath, String fileName) {
        if (c == null) return;
        StringBuilder sb = new StringBuilder(640);
        sb.append("recording=0\npaused=0\npoints=0\nmiles=0.00\nstartMs=0\n");
        sb.append("stopMs=").append(endMs).append('\n');
        sb.append("headcode=").append(oneLine(headcode)).append('\n');
        sb.append("loco1=").append(oneLine(loco1)).append('\n');
        sb.append("loco2=").append(oneLine(loco2)).append('\n');
        sb.append("startPlace=").append(oneLine(startPlace)).append('\n');
        sb.append("endPlace=").append(oneLine(endPlace)).append('\n');
        sb.append("finalId=").append(oneLine(stopId)).append('\n');
        sb.append("finalGpxPath=").append(oneLine(gpxPath)).append('\n');
        sb.append("finalCsvPath=").append(oneLine(csvPath)).append('\n');
        sb.append("finalName=").append(oneLine(fileName)).append('\n');
        sb.append("finalPoints=").append(pointCount()).append('\n');
        sb.append("finalMiles=").append(String.format(java.util.Locale.UK, "%.2f", miles()))
          .append('\n');
        sb.append("finalStartedMs=").append(startMs).append('\n');
        sb.append("finalEndedMs=").append(endMs).append('\n');
        writeStateFile(c, sb.toString());
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ');
    }

    /** Write the state file: to a temporary name first, then rename, so it is never partial. */
    static void writeStateFile(Context c, String body) {
        try {
            java.io.File dir = c.getFilesDir();
            java.io.File tmp = new java.io.File(dir, STATE_FILE + ".tmp");
            java.io.File live = new java.io.File(dir, STATE_FILE);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(live)) {
                //noinspection ResultOfMethodCallIgnored
                live.delete();
                //noinspection ResultOfMethodCallIgnored
                tmp.renameTo(live);
            }
        } catch (Exception e) {
            Log.w(TAG, "state file: " + e);
        }
    }

    /** Fill in what the driver confirmed, before the file is written. Called in the service. */
    public void setDetails(String code, String l1, String l2, String from, String to) {
        if (code != null && !code.isEmpty()) headcode = code;
        if (l1 != null) loco1 = l1;
        if (l2 != null) loco2 = l2;
        if (from != null && !from.isEmpty()) startPlace = from;
        if (to != null && !to.isEmpty()) endPlace = to;
    }


    /** True when a working copy was left behind by an interrupted recording. */
    public static boolean hasRecoverable(Context c) {
        if (c == null) return false;
        java.io.File f = new java.io.File(c.getFilesDir(), WORK_FILE);
        return f.isFile() && f.length() > 200;
    }

    /**
     * Save the working copy left by an interrupted recording into Downloads and clear it.
     *
     * @return the name it was saved as, or null if there was nothing to recover
     */
    public static String recoverToDownloads(Context c) {
        return recoverToDownloads(c, true, 0L);
    }

    /**
     * The same, choosing what counts as left behind.
     *
     * @param includeLive also take the working copy itself; false while a recording runs,
     *                    when that copy is the one being written
     * @param minAgeMs    leave interrupted copies younger than this: a restarting recorder
     *                    may be about to read one back in
     */
    public static String recoverToDownloads(Context c, boolean includeLive, long minAgeMs) {
        if (c == null) return null;
        // Interrupted sessions first, then any live working copy: each becomes its own file,
        // because a night split across two recordings is better than a night lost.
        java.io.File dir = c.getFilesDir();
        java.io.File[] kept = dir.listFiles((d, name) ->
                name.startsWith("interrupted-") && name.endsWith(".gpx"));
        String last = null;
        if (kept != null) {
            java.util.Arrays.sort(kept);
            for (java.io.File k : kept) {
                if (System.currentTimeMillis() - k.lastModified() < minAgeMs) continue;
                String saved = copyToDownloads(c, k, "Recovered-" + nameStamp(k) + ".gpx");
                if (saved != null) last = saved;
            }
        }
        if (!includeLive) return last;
        java.io.File f = new java.io.File(dir, WORK_FILE);
        if (!f.isFile() || f.length() <= 200) return last;
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.UK)
                .format(new java.util.Date(f.lastModified()));
        String name = "Recovered-" + stamp + ".gpx";
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Railway Toolkit");
            Uri uri = c.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            try (OutputStream out = c.getContentResolver().openOutputStream(uri);
                 java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                if (out == null) return null;
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            Log.d(TAG, "recovered interrupted recording as " + name);
            return name;
        } catch (Exception e) {
            Log.w(TAG, "recovery failed: " + e);
            return null;
        }
    }

    private static String nameStamp(java.io.File f) {
        return new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.UK)
                .format(new java.util.Date(f.lastModified()));
    }

    /** Copy one working file into Downloads under the given name; returns the name or null. */
    private static String copyToDownloads(Context c, java.io.File from, String name) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Railway Toolkit");
            Uri uri = c.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return null;
            try (OutputStream out = c.getContentResolver().openOutputStream(uri);
                 java.io.FileInputStream in = new java.io.FileInputStream(from)) {
                if (out == null) return null;
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            //noinspection ResultOfMethodCallIgnored
            from.delete();
            Log.d(TAG, "recovered " + from.getName() + " as " + name);
            return name;
        } catch (Exception e) {
            Log.w(TAG, "recovery of " + from.getName() + " failed: " + e);
            return null;
        }
    }

    public void start() {
        // An earlier session that was killed left its working copy behind. Move it out of the
        // way before this one starts checkpointing over it, or the first checkpoint would
        // destroy the very recording we are trying to save.
        Context c0 = ctx();
        lastKept = null;
        if (c0 != null) {
            java.io.File live = new java.io.File(c0.getFilesDir(), WORK_FILE);
            if (live.isFile() && live.length() > 200) {
                java.io.File kept = new java.io.File(c0.getFilesDir(),
                        "interrupted-" + live.lastModified() + ".gpx");
                if (live.renameTo(kept)) {
                    lastKept = kept;
                    Log.d(TAG, "kept interrupted recording as " + kept.getName());
                }
            }
        }
        breaks.clear();
        restartedAtMs = 0L;
        replaying = false;
        // The same recorder serves every recording in the service's process, so the last
        // run's details must not carry into this one's file.
        headcode = "";
        loco1 = "";
        loco2 = "";
        startPlace = "";
        endPlace = "";
        stopId = null;
        fixes.clear();
        marks.clear();
        log.clear();
        recording = true;
        paused = false;
        distanceM = 0;
        activeMs = 0;
        runningSinceMs = System.currentTimeMillis();
        startMs = System.currentTimeMillis();
        endMs = 0L;
        currentStop = null;
        stillSinceMs = 0L;
        Log.d(TAG, "recording started");
    }

    public void pause() {
        if (!recording || paused) return;
        paused = true;
        if (runningSinceMs > 0L) {
            activeMs += System.currentTimeMillis() - runningSinceMs;
            runningSinceMs = 0L;
        }
        pauseStartedMs = System.currentTimeMillis();
        closeStop(pauseStartedMs);
        Log.d(TAG, "paused at " + fixes.size() + " points");
    }

    public void resume() {
        if (!recording || !paused) return;
        paused = false;
        runningSinceMs = System.currentTimeMillis();
        Log.d(TAG, "resumed");
    }

    /**
     * Remove the working copy: the recording has been saved properly.
     *
     * <p>Only if it holds nothing this recorder does not. When Android had killed the
     * recorder, the copy on disk was the whole journey and the recorder held nothing, and
     * deleting it here lost the run. A copy with more points than the recorder is moved
     * aside instead, and comes back as a recovered file next time the app opens.
     */
    public void clearWorkingCopy() {
        Context c = ctx();
        if (c == null) return;
        java.io.File live = new java.io.File(c.getFilesDir(), WORK_FILE);
        if (!live.isFile()) return;
        int onDisk = countFixes(live);
        if (onDisk > fixes.size()) {
            java.io.File kept = new java.io.File(c.getFilesDir(),
                    "interrupted-" + live.lastModified() + ".gpx");
            boolean moved = live.renameTo(kept);
            Log.w(TAG, "working copy has " + onDisk + " points, recorder " + fixes.size()
                    + ": kept, not deleted (" + (moved ? kept.getName() : "rename failed") + ")");
            return;
        }
        if (live.delete()) {
            Log.d(TAG, "working copy cleared");
        }
    }

    public void stop() {
        if (!recording) return;
        if (runningSinceMs > 0L) {
            activeMs += System.currentTimeMillis() - runningSinceMs;
            runningSinceMs = 0L;
        }
        recording = false;
        paused = false;
        endMs = System.currentTimeMillis();
        closeStop(endMs);
        Log.d(TAG, "stopped: " + fixes.size() + " points, " + marks.size() + " marks");
    }

    // ------------------------------------------------------------------ input

    /**
     * One position, already converted to lat/lon. Ignored while paused.
     *
     * Speed is measured from the track - distance between accepted fixes over the time
     * between them - rather than taken from whatever the app was displaying. In a
     * simulation the displayed speed is a target the position does not necessarily follow,
     * so tagging it produced a file whose speeds disagreed with its own geometry: 53 mph
     * average on a track that had covered 1.2 km in 65 seconds.
     */
    public void addFix(double lat, double lon, long timeMs, float reportedMps) {
        addFix(lat, lon, timeMs, reportedMps, Double.NaN);
    }

    /**
     * The same, with the height the fix reported.
     *
     * <p>Elevation is kept so gradients can be worked out later: the line data carries no
     * heights, and a recorded track is the cheapest source of them. A fix with no height
     * still records, and simply carries no {@code <ele>}.
     */
    public void addFix(double lat, double lon, long timeMs, float reportedMps, double ele) {
        if (!recording || paused) return;

        // One point per second, or sooner if the train has covered 25 m. At the app's 5 Hz
        // update rate most points shared a timestamp once written to whole seconds, and a
        // zero interval is what made Google Earth's profile show impossible speeds.
        if (!fixes.isEmpty()) {
            Fix last = fixes.get(fixes.size() - 1);
            double d = Math.hypot((lat - last.lat) * 111320,
                    (lon - last.lon) * 111320 * Math.cos(Math.toRadians(lat)));
            if (timeMs - last.timeMs < 1000L && d < 25.0) return;
        }

        // Speed over a five-second window, not point to point: a single fix's jitter is
        // metres per second noise when the interval is a fraction of a second.
        float measured = reportedMps;
        if (!fixes.isEmpty()) {
            double distance = 0;
            int j = fixes.size() - 1;
            while (j >= 0 && fixes.get(j).timeMs > timeMs - WINDOW_MS) {
                if (j > 0) {
                    Fix a = fixes.get(j - 1), b = fixes.get(j);
                    distance += Math.hypot((b.lat - a.lat) * 111320,
                            (b.lon - a.lon) * 111320 * Math.cos(Math.toRadians(b.lat)));
                }
                j--;
            }
            long span = Math.max(1L, timeMs - fixes.get(Math.max(0, j)).timeMs);
            if (j > 0 || span >= 1000L) {
                measured = (float) (distance / (span / 1000.0));
            }
            if (measured > 90f) measured = 90f;     // faster than any train: a glitch
        }

        if (!fixes.isEmpty()) {
            Fix prev = fixes.get(fixes.size() - 1);
            double step = Math.hypot((lat - prev.lat) * 111320,
                    (lon - prev.lon) * 111320 * Math.cos(Math.toRadians(lat)));
            if (step < 500) distanceM += step;      // a jump is not distance covered
        }
        Fix f = new Fix(lat, lon, timeMs, measured);
        if (!Double.isNaN(ele) && ele > -400 && ele < 4000) {
            f.ele = ele;
            f.hasEle = true;
        }
        fixes.add(f);
        checkpoint();
        // Stops are the session's business now: it knows the place name and counts visits.
        // This used to add a second, unnamed "Stop" marker for every stand.
    }

    /** Where the train came to a stand and moved off again. */
    private void trackStop(double lat, double lon, long timeMs, float speedMps) {
        if (speedMps <= STOPPED_MPS) {
            if (currentStop == null) {
                if (stillSinceMs == 0L) stillSinceMs = timeMs;
                // three seconds of stillness is a stop, not a pause in the data
                if (timeMs - stillSinceMs > 3000L) {
                    currentStop = new Mark("stop", "Stop", lat, lon, stillSinceMs);
                    marks.add(currentStop);
                }
            } else {
                currentStop.departMs = timeMs;
            }
        } else {
            if (currentStop != null) {
                currentStop.departMs = timeMs;
                currentStop = null;
            }
            stillSinceMs = 0L;
        }
    }

    /**
     * A stop away from any station.
     *
     * @return the index of the new mark, or -1 when one already exists there recently, in
     *         which case the caller should extend its departure instead
     */
    public int addStop(String name, double lat, double lon, long arriveMs, long departMs) {
        Mark m = new Mark("stop", name, lat, lon, arriveMs);
        m.stopped = true;
        m.departMs = departMs;
        // The recording began here, so there is no arrival to speak of
        m.hideArrive = arriveMs - startMs < 3000L;
        marks.add(m);
        log.add("stop " + name + " at " + iso(arriveMs));
        return marks.size() - 1;
    }

    /** A stop that ends the recording has no departure to report. */
    public void hideDeparture(int index) {
        if (index >= 0 && index < marks.size()) marks.get(index).hideDepart = true;
    }

    /** A station or junction passed or called at. */
    public void notePlace(String kind, String name, double lat, double lon, long timeMs) {
        notePlace(kind, name, lat, lon, timeMs, Float.NaN);
    }

    /** The same, with the speed the train was doing as it went by. */
    public void notePlace(String kind, String name, double lat, double lon, long timeMs,
                          float speedMps) {
        if (!recording || paused) return;
        // No time window here: whether this is a fresh visit is decided by the session,
        // which knows where the train is. A junction can legitimately be passed twice
        // within ten minutes, and suppressing the second would be wrong.
        Mark m = new Mark(kind, name, lat, lon, timeMs);
        m.departMs = timeMs;
        m.passes.add(timeMs);
        m.passSpeeds.add(speedMps);
        marks.add(m);
        log.add(kind + " " + name + " at " + iso(timeMs));
    }

    /**
     * Note a pass over a place, merging into its existing marker.
     *
     * A junction passed three times is one place with three times, not three markers on
     * the same spot - which is what a map full of identical pins looked like.
     */
    public void noteVisit(String kind, String name, double lat, double lon, long timeMs) {
        noteVisit(kind, name, lat, lon, timeMs, Float.NaN);
    }

    /** The same, with the speed the train was doing as it went by. */
    public void noteVisit(String kind, String name, double lat, double lon, long timeMs,
                          float speedMps) {
        if (!recording || paused) return;
        for (int i = marks.size() - 1; i >= 0; i--) {
            Mark m = marks.get(i);
            if (!m.kind.equals(kind) || !m.name.equals(name)) continue;
            // Same name AND the same place. North Stafford Junction exists twice, once near
            // Crewe and once near Derby; merging on the name alone put both passes on the
            // first one and left the second with nothing.
            double apart = Math.hypot((m.lat - lat) * 111320,
                    (m.lon - lon) * 111320 * Math.cos(Math.toRadians(lat)));
            if (apart > SAME_PLACE_M) continue;
            m.passes.add(timeMs);
            m.passSpeeds.add(speedMps);
            m.departMs = Math.max(m.departMs, timeMs);
            log.add(kind + " " + name + " again at " + iso(timeMs));
            return;
        }
        Mark m = new Mark(kind, name, lat, lon, timeMs);
        m.departMs = timeMs;
        m.passes.add(timeMs);
        m.passSpeeds.add(speedMps);
        marks.add(m);
        log.add(kind + " " + name + " at " + iso(timeMs));
    }

    /**
     * The train came to a stand at a place we have already noted.
     *
     * A station is not "passed" merely because the train went by it: if it stopped, the
     * mark needs an arrival and a departure, which is what a driver reading the file back
     * wants to see. This is the PIS rule applied to the recording - the same "is the train
     * actually at a stand here" question, answered from speed rather than from coincidence.
     */
    public void stoppedAt(String kind, String name, long timeMs) {
        for (int i = marks.size() - 1; i >= 0; i--) {
            Mark m = marks.get(i);
            if (!m.kind.equals(kind) || !m.name.equals(name)) continue;
            if (timeMs - m.arriveMs > 6L * 60L * 1000L) break;      // an earlier visit
            if (!m.stopped) {
                m.stopped = true;
                m.arriveMs = timeMs;                                // arrival is the stop
                m.departMs = timeMs;
                log.add(kind + " " + name + " stopped at " + iso(timeMs));
            }
            return;
        }
    }

    /** The train moved off from a place it had stopped at. */
    public void departedFrom(String kind, String name, long timeMs) {
        for (int i = marks.size() - 1; i >= 0; i--) {
            Mark m = marks.get(i);
            if (!m.kind.equals(kind) || !m.name.equals(name)) continue;
            if (timeMs - m.arriveMs > 6L * 60L * 1000L) break;
            if (m.stopped) m.departMs = timeMs;
            return;
        }
    }

    /** Read-only view of the marks, for the CSV and for the caller's bookkeeping. */
    public java.util.List<Mark> marksView() {
        return marks;
    }

    /**
     * Elevation of the fix nearest a time, in metres, or NaN if no nearby fix had one.
     * Marks carry no height of their own, but each happens at a fix, so this gives the CSV
     * an elevation for the place.
     */
    public double elevationAt(long timeMs) {
        Fix best = null;
        long bestD = Long.MAX_VALUE;
        for (Fix f : fixes) {
            if (!f.hasEle) continue;
            long d = Math.abs(f.timeMs - timeMs);
            if (d < bestD) {
                bestD = d;
                best = f;
            }
        }
        return best == null || bestD > 30000L ? Double.NaN : best.ele;
    }

    public boolean isEmpty() {
        return fixes.isEmpty();
    }

    // ------------------------------------------------------------------ output

    /** Stamp a stop's departure onto the station mark it happened at, if there is one. */
    private void closeStop(long timeMs) {
        if (currentStop != null) {
            currentStop.departMs = timeMs;
            currentStop = null;
        }
        stillSinceMs = 0L;
    }

    public String buildGpx(String name) {
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<gpx version=\"1.1\" creator=\"Railway Toolkit\"\n");
        sb.append("     xmlns=\"http://www.topografix.com/GPX/1/1\"\n");
        sb.append("     xmlns:rg21=\"https://rg21.co.uk/gpx/1\"\n");
        sb.append("     xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n");
        sb.append("     xsi:schemaLocation=\"http://www.topografix.com/GPX/1/1 ")
          .append("http://www.topografix.com/GPX/1/1/gpx.xsd\">\n");

        sb.append("  <metadata>\n");
        sb.append("    <name>").append(esc(name)).append("</name>\n");
        sb.append("    <time>").append(iso(startMs)).append("</time>\n");
        sb.append("    <desc>").append(esc(description())).append("</desc>\n");
        sb.append("    <extensions>\n");
        sb.append("      <rg21:headcode>").append(esc(headcode)).append("</rg21:headcode>\n");
        sb.append("      <rg21:loco1>").append(esc(loco1)).append("</rg21:loco1>\n");
        sb.append("      <rg21:loco2>").append(esc(loco2)).append("</rg21:loco2>\n");
        sb.append("      <rg21:started>").append(local(startMs)).append("</rg21:started>\n");
        sb.append("      <rg21:ended>").append(local(endMs == 0L ? startMs : endMs))
          .append("</rg21:ended>\n");
        sb.append("    </extensions>\n");
        sb.append("  </metadata>\n");

        // waypoints: stations, junctions, stops
        for (Mark m : marks) {
            sb.append("  <wpt lat=\"").append(coord(m.lat)).append("\" lon=\"")
              .append(coord(m.lon)).append("\">\n");
            String label = m.name;
            sb.append("    <name>").append(esc(label)).append("</name>\n");
            sb.append("    <desc>").append(esc(markDescription(m))).append("</desc>\n");
            if (m.kind.equals("station") && m.departMs > m.arriveMs + 3000L) {
                sb.append("    <time>").append(iso(m.arriveMs)).append("</time>\n");
            } else {
                sb.append("    <time>").append(iso(m.arriveMs)).append("</time>\n");
            }
            sb.append("    <sym>").append(symbolFor(m.kind)).append("</sym>\n");
            sb.append("    <extensions>\n");
            sb.append("      <rg21:kind>").append(m.kind).append("</rg21:kind>\n");
            sb.append("      <rg21:arrive>").append(local(m.arriveMs)).append("</rg21:arrive>\n");
            if (m.departMs > m.arriveMs) {
                sb.append("      <rg21:depart>").append(local(m.departMs)).append("</rg21:depart>\n");
            }
            sb.append("    </extensions>\n");
            sb.append("  </wpt>\n");
        }

        sb.append("  <trk>\n    <name>").append(esc(name)).append("</name>\n    <trkseg>\n");
        // One line per point, and one speed element. The mph copy was a duplicate that
        // nothing read, and the multi-line indentation cost about as much again as the
        // data: 222 bytes a point against 126 in a file from another recorder covering the
        // same route. Speed stays in metres per second, which is the GPX standard and what
        // Google Earth uses; anything wanting mph can convert.
        // A restart closes one segment and opens the next, so the gap is not drawn as a
        // straight line and the file itself records where positions stopped.
        int nextBreak = 0;
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            while (nextBreak < breaks.size() && breaks.get(nextBreak) <= i) {
                if (breaks.get(nextBreak) == i && i > 0) {
                    sb.append("    </trkseg>\n    <trkseg>\n");
                }
                nextBreak++;
            }
            sb.append("<trkpt lat=\"").append(coord(f.lat)).append("\" lon=\"")
              .append(coord(f.lon)).append("\">");
            if (f.hasEle) {
                sb.append("<ele>")
                  .append(String.format(java.util.Locale.UK, "%.1f", f.ele))
                  .append("</ele>");
            }
            sb.append("<time>").append(iso(f.timeMs)).append("</time>")
              .append("<extensions><speed>").append(num(f.speedMps))
              .append("</speed></extensions>")
              .append("</trkpt>\n");
        }
        sb.append("    </trkseg>\n  </trk>\n");
        sb.append("</gpx>\n");
        return sb.toString();
    }

    private String markDescription(Mark m) {
        StringBuilder sb = new StringBuilder();
        if ("stop".equals(m.kind)) {
            // The times say it stopped, so the word is not needed: a marker has both ends,
            // one of them at the ends of the recording, or neither.
            sb.append(m.name);
            if (!m.hideArrive) {
                sb.append(" — arrived ").append(exact(m.arriveMs));
            }
            if (!m.hideDepart) {
                sb.append(m.hideArrive ? " — departed " : ", departed ")
                  .append(exact(m.departMs));
            }
            return sb.toString();
        }
        sb.append(m.name).append(m.stopped ? " — called" : " — passed");
        if (m.passes.size() > 1) {
            sb.append(" ").append(m.passes.size()).append(" times: ");
            for (int i = 0; i < m.passes.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(exact(m.passes.get(i)));
                // Each pass carries the speed it was made at. Listing one speed for the
                // place said nothing about the other passes: a junction gone through at 60
                // and again at 15 showed only the later figure.
                String at = passSpeed(m, i);
                if (at != null) sb.append(" (").append(at).append(")");
            }
        } else {
            long t = m.passes.isEmpty() ? m.arriveMs : m.passes.get(0);
            sb.append(" ").append(exact(t));
            String at = passSpeed(m, 0);
            if (at != null) sb.append(" (").append(at).append(")");
        }
        return sb.toString();
    }

    /** The speed at one pass, or null when there is none to report for it. */
    private String passSpeed(Mark m, int index) {
        if (m.stopped || index < 0 || index >= m.passSpeeds.size()) return null;
        Float v = m.passSpeeds.get(index);
        if (v == null || v.isNaN() || v <= 0f) return null;
        return String.format(java.util.Locale.UK, "%.1f mph", v * 2.2369363f);
    }

    /** A time to the second, as the event actually happened. */
    private String exact(long ms) {
        return new java.text.SimpleDateFormat("dd/MM/yyyy HH:mm:ss", java.util.Locale.UK)
                .format(new java.util.Date(ms));
    }

    private String description() {
        StringBuilder sb = new StringBuilder();
        if (!headcode.isEmpty()) sb.append("Headcode ").append(headcode).append(". ");
        if (!loco1.isEmpty() || !loco2.isEmpty()) {
            sb.append("Locomotives ");
            sb.append(loco1);
            if (!loco2.isEmpty()) sb.append(", ").append(loco2);
            sb.append(". ");
        }
        sb.append("Recorded ").append(local(startMs));
        if (endMs > 0L) sb.append(" to ").append(local(endMs));
        sb.append(". ").append(fixes.size()).append(" points.");
        sb.append(gapNote());
        return sb.toString();
    }

    /**
     * " Android stopped the recorder: no positions from 21:54:50 to 21:59:04." for each
     * restart, or "" when there were none. Also used for the CSV.
     */
    public String gapNote() {
        StringBuilder sb = new StringBuilder();
        java.text.SimpleDateFormat t =
                new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.UK);
        for (int b : breaks) {
            if (b <= 0 || b > fixes.size()) continue;
            String from = t.format(new java.util.Date(fixes.get(b - 1).timeMs));
            String to = b < fixes.size() ? t.format(new java.util.Date(fixes.get(b).timeMs)) : null;
            sb.append(" Android stopped the recorder: no positions from ").append(from);
            sb.append(to == null ? " until it restarted." : " to " + to + ".");
        }
        return sb.toString();
    }

    /** Time of the last fix before the latest restart, or 0. */
    long lastGapFromMs() {
        if (breaks.isEmpty()) return 0L;
        int b = breaks.get(breaks.size() - 1);
        return b > 0 && b <= fixes.size() ? fixes.get(b - 1).timeMs : 0L;
    }

    private static String symbolFor(String kind) {
        if ("station".equals(kind)) return "Railway Station";
        if ("junction".equals(kind)) return "Junction";
        return "Flag, Blue";
    }

    /** Save into the phone's Downloads folder and return the Uri for sharing. */
    public Uri saveToDownloads(Context ctx, String fileName) throws Exception {
        String gpx = buildGpx(fileName.replace(".gpx", ""));
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Railway Toolkit");
        Uri uri = ctx.getContentResolver()
                .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("could not create file in Downloads");
        try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new Exception("could not open " + uri);
            out.write(gpx.getBytes(StandardCharsets.UTF_8));
        }
        Log.d(TAG, "saved " + uri + " (" + gpx.length() + " bytes)");
        return uri;
    }

    /**
     * Save into a folder the user picked, rather than the public Downloads folder.
     *
     * A tree URI from the folder picker is a persistable permission, so the choice
     * survives restarts; the file is created inside that tree and written through the
     * content resolver the same way the Downloads copy is.
     */
    public Uri saveToFolder(Context ctx, Uri treeUri, String fileName) throws Exception {
        String gpx = buildGpx(fileName.replace(".gpx", ""));

        // Passing the tree URI straight to createDocument works for ordinary folders and
        // fails with "Invalid URI" for providers whose document ids are themselves encoded
        // - Google Drive's ids look like "acc=1;doc=encoded=...". Building the document URI
        // for the tree's root first is the documented way, and works for both.
        Uri created = null;
        Exception first = null;
        try {
            String treeDoc = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            Uri parent = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(treeUri, treeDoc);
            created = android.provider.DocumentsContract.createDocument(
                    ctx.getContentResolver(), parent, "application/gpx+xml", fileName);
        } catch (Exception e) {
            first = e;
        }
        if (created == null) {
            try {
                created = android.provider.DocumentsContract.createDocument(
                        ctx.getContentResolver(), treeUri, "application/gpx+xml", fileName);
            } catch (Exception e) {
                throw first != null ? first : e;
            }
        }
        if (created == null) throw new Exception("could not create the file in that folder");
        try (OutputStream out = ctx.getContentResolver().openOutputStream(created, "wt")) {
            if (out == null) throw new Exception("could not open " + created);
            out.write(gpx.getBytes(StandardCharsets.UTF_8));
        }
        Log.d(TAG, "saved to chosen folder " + created + " (" + gpx.length() + " bytes)");
        return created;
    }

    // ------------------------------------------------------------------ helpers

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String coord(double d) {
        return String.format(Locale.UK, "%.7f", d);
    }

    private static String num(float f) {
        return String.format(Locale.UK, "%.2f", f);
    }

    /** ISO 8601 in UTC, which is what GPX requires. */
    static String iso(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.UK);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    /** Local time as the user asked for it: dd/MM/yyyy HH:mm. */
    static String local(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.UK);
        return f.format(new Date(ms));
    }
}