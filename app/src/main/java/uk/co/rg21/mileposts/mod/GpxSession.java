package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;

/**
 * The recording session, shared by the screen and the foreground service.
 *
 * <p>One place owns the journey: the track points, the places passed or called at, and the
 * ELRs run over with the mileage at each hand-over. The screen feeds it while it is in
 * front, the service feeds it when the phone is locked, and because both go through this
 * object the file is continuous either way.
 */
public final class GpxSession {

    private static final String TAG = "GpxDbg";
    private static final float STOPPED_MPS = 1.5f;
    /** A station counts as being at it within this distance - the same "bubble" the PIS uses. */
    private static final float STATION_BUBBLE_M = 200f;
    /** Junctions sit on the track, so they need a much tighter radius than a station. */
    private static final float JUNCTION_RADIUS_M = 75f;
    /** Speed at which the train has properly left, as opposed to someone walking. */
    private static final float MOVED_OFF_MPS = 3.0f;
    /** Displacement from where a stop began that means it was not a stop at all. */
    private static final float WALK_LIMIT_M = 45f;
    /**
     * Movement this large during a stand means the train itself went somewhere.
     *
     * <p>Set just above the longest walk from one cab to the other: changing ends carries
     * the phone the length of the train while the train stands still, and no train where
     * that happens in Britain is much over 250 m. Anything shorter reads a crew walk as
     * the train moving off.
     */
    private static final float MOVED_AWAY_M = 280f;
    /** How many fixes the speed median is taken over. */
    private static final int SPEED_MEDIAN_N = 32;
    /** The span the speed median is taken over. */
    private static final long SPEED_WINDOW_MS = 10000L;
    /** A place is only entered again after the train has gone this far past it. */
    private static final float EXIT_MARGIN_STATION = 450f;
    private static final float EXIT_MARGIN_JUNCTION = 300f;

    /** One ELR, from where we joined it to where we left. */
    public static final class Segment {
        public String line = "";
        public float fromDist, toDist;
        public long fromMs, toMs;
    }

    private static GpxSession current;

    public static GpxSession get() {
        if (current == null) current = new GpxSession();
        return current;
    }

    public static GpxSession reset() {
        current = new GpxSession();
        return current;
    }

    public static boolean active() {
        return current != null && current.recorder.isRecording();
    }

    public final GpxRecorder recorder = new GpxRecorder();

    private RailData data;
    private java.util.List<JunctionIndex.Junction> junctions;
    private final ArrayList<Segment> segments = new ArrayList<>();
    private Segment lastSegment;
    private final LinkedHashSet<String> placesSeen = new LinkedHashSet<>();

    /** Recent speeds with their times, for a median a single glitch cannot swing. */
    private final float[] recentSpeeds = new float[SPEED_MEDIAN_N];
    private final long[] recentSpeedAt = new long[SPEED_MEDIAN_N];
    private int recentSpeedCount, recentSpeedNext;
    /** The fixes of the current stand, so its marker can sit at their middle. */
    private final float[] stopFixX = new float[64];
    private final float[] stopFixY = new float[64];
    private int stopFixCount;

    /**
     * Push a speed and return the median of the last few seconds of them.
     *
     * <p>A window in time, not in samples: fixes arrive every two seconds under open sky
     * and every fifteen in a station, and a count-based median lagged badly where they
     * were sparse - it reported a stop as beginning just as the train was leaving.
     */
    private float medianSpeed(long timeMs, float v) {
        recentSpeeds[recentSpeedNext] = v;
        recentSpeedAt[recentSpeedNext] = timeMs;
        recentSpeedNext = (recentSpeedNext + 1) % SPEED_MEDIAN_N;
        if (recentSpeedCount < SPEED_MEDIAN_N) recentSpeedCount++;
        int n = 0;
        float[] copy = new float[recentSpeedCount];
        for (int i = 0; i < recentSpeedCount; i++) {
            int idx = (recentSpeedNext - 1 - i + SPEED_MEDIAN_N * 2) % SPEED_MEDIAN_N;
            if (timeMs - recentSpeedAt[idx] > SPEED_WINDOW_MS) break;
            copy[n++] = recentSpeeds[idx];
        }
        if (n == 0) return v;
        java.util.Arrays.sort(copy, 0, n);
        return copy[n / 2];
    }

    private void clearStopFixes() {
        stopFixCount = 0;
    }

    private void addStopFix(float x, float y) {
        if (stopFixCount < stopFixX.length) {
            stopFixX[stopFixCount] = x;
            stopFixY[stopFixCount] = y;
            stopFixCount++;
        }
    }

    /** Where the stand actually was: the middle of its fixes, not the first roaming one. */
    private float stopMedianX() {
        if (stopFixCount == 0) return stopAnchorX;
        float[] copy = java.util.Arrays.copyOf(stopFixX, stopFixCount);
        java.util.Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private float stopMedianY() {
        if (stopFixCount == 0) return stopAnchorY;
        float[] copy = java.util.Arrays.copyOf(stopFixY, stopFixCount);
        java.util.Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    /** Where the train stopped, so a station call can be closed when it moves again. */
    private String stoppedKind, stoppedName;
    private long stoppedSince;
    private boolean inStop;
    /** True while closing a stop because the recording itself is ending. */
    private boolean endingRecording;
    private boolean walking;
    private float stopAnchorX, stopAnchorY;
    /** Previous fix, so junction distance is measured to the track, not to a sample. */
    private float prevFixX = Float.NaN, prevFixY = Float.NaN;
    private long stoppedMarkTime;
    private final java.util.HashMap<String, Boolean> inside = new java.util.HashMap<>();
    /** The station bubble we are currently in, written on exit only if it was a pass. */
    private String stationKey = "";
    private String stationName = "";
    private float stationX, stationY;
    private long stationSince;
    private boolean stationStopped;
    private final java.util.HashMap<String, Integer> stopVisits = new java.util.HashMap<>();
    private java.util.List<PlaceIndex.Place> places;

    public float firstX = Float.NaN, firstY = Float.NaN;
    public float lastX = Float.NaN, lastY = Float.NaN;

    public void setData(RailData d) {
        data = d;
    }

    public void setJunctions(java.util.List<JunctionIndex.Junction> j) {
        junctions = j;
    }

    public void setPlaces(java.util.List<PlaceIndex.Place> p) {
        places = p;
    }

    public void start() {
        recorder.start();
        segments.clear();
        lastSegment = null;
        placesSeen.clear();
        stoppedKind = stoppedName = null;
        inStop = false;
        walking = false;
        stoppedSince = 0L;
        inside.clear();
        stopVisits.clear();
        prevFixX = prevFixY = Float.NaN;
        stationKey = "";
        stationStopped = false;
        firstX = firstY = lastX = lastY = Float.NaN;
        Log.d(TAG, "session started");
    }

    /**
     * Carry on a recording Android killed: feed its working copy back in, point by point.
     *
     * <p>Every fix goes through {@link #update} again with its own time, so the stations,
     * junctions, stops and ELR mileages are worked out exactly as they were the first time,
     * and the run continues as one recording instead of the part before the kill being set
     * aside where nobody would find it. Call after {@link #start()} and once the line data
     * is set; the caller deletes the old copy once the new one has been written.
     *
     * @return how many points were read back
     */
    public synchronized int restoreFrom(java.io.File earlier) {
        if (data == null || earlier == null) return 0;
        java.util.ArrayList<GpxRecorder.SavedFix> pts = GpxRecorder.readFixes(earlier);
        if (pts.isEmpty()) return 0;
        recorder.replaying = true;
        try {
            recorder.restoreStart(pts.get(0).timeMs);
            for (GpxRecorder.SavedFix p : pts) {
                if (p.newSegment) recorder.markBreak();      // an earlier restart's gap
                double[] xy = Projection.toGrid(data.projection, p.lon, p.lat);
                if (xy == null) continue;
                float x = (float) xy[0], y = (float) xy[1];
                update(x, y, p.speedMps, Locator.locateXY(data, x, y), p.timeMs, p.ele);
            }
        } finally {
            recorder.replaying = false;
        }
        recorder.markBreak();                                // and this one's
        Log.d(TAG, "restored " + pts.size() + " points from " + earlier.getName()
                + " -> " + recorder.pointCount() + " in the recording");
        return pts.size();
    }

    public void pause() {
        recorder.pause();
    }

    public void resume() {
        recorder.resume();
    }

    public void stop() {
        // A stop that ends the recording has no departure: the train did not leave, the
        // recording did. The stand still happened, though, so it is written with its
        // arrival and no departure - previously the final stop was lost entirely, because
        // stops are recorded on the way out and this one never moved off.
        long now = System.currentTimeMillis();
        endingRecording = true;
        if (inStop && !walking && now - stoppedSince > 3000L) recordStop(now);
        closeStop(now);
        closeSegment(now);
        endingRecording = false;
        recorder.stop();
        Log.d(TAG, "session stopped: " + recorder.pointCount() + " points, "
                + recorder.marksView().size() + " marks, " + segments.size() + " segments");
    }

    /**
     * One position, in dataset grid coordinates.
     *
     * Everything positional is derived here so the screen and the service cannot diverge:
     * the track point, the place passed, whether the train is standing at that place, and
     * which ELR it is on with the mileage at each change.
     */
    public void update(float x, float y, float speedMps, Locator.Pos pos, long timeMs) {
        update(x, y, speedMps, pos, timeMs, Double.NaN);
    }

    /** The same, with the height the fix reported (NaN when it carried none). */
    public void update(float x, float y, float speedMps, Locator.Pos pos, long timeMs,
                       double ele) {
        if (!recorder.isRecording() || recorder.isPaused()) return;
        if (Float.isNaN(firstX)) { firstX = x; firstY = y; }
        lastX = x;
        lastY = y;

        if (data != null) {
            double[] ll = Projection.toLatLon(data.projection, x, y);
            if (ll != null) recorder.addFix(ll[1], ll[0], timeMs, speedMps, ele);
            trackElr(pos, timeMs);
            trackPlace(x, y, timeMs, speedMps);
        } else {
            recorder.addFix(0, 0, timeMs, speedMps, ele);
        }
    }

    // ------------------------------------------------------------------ places

    /** Shortest distance from a point to a line segment, in metres. */
    private static float distanceToSegment(float px, float py,
                                           float ax, float ay, float bx, float by) {
        float dx = bx - ax, dy = by - ay;
        float len2 = dx * dx + dy * dy;
        if (len2 <= 0.0001f) return (float) Math.hypot(px - ax, py - ay);
        float t = ((px - ax) * dx + (py - ay) * dy) / len2;
        if (t < 0f) t = 0f;
        else if (t > 1f) t = 1f;
        return (float) Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
    }

    /**
     * Stations and junctions, and whether the train stopped at them.
     *
     * A place is entered when the fix comes within its radius, and only becomes eligible
     * again once the train has left a wider boundary. That is what separates two genuine
     * visits from jitter at one: a junction passed twice in ten minutes is two visits, so
     * long as the train actually went away in between.
     */
    private void trackPlace(float x, float y, long timeMs, float speedMps) {
        if (data == null) return;

        RailData.Wpt station = null;
        float stationD = STATION_BUBBLE_M;
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;
            float d = (float) Math.hypot(w.x - x, w.y - y);
            if (d < stationD) { stationD = d; station = w; }
        }
        // Measured to the line between the previous fix and this one: at line speed a
        // one-second sample is 56 m apart, so a point-only test can step clean over a
        // tight radius, and a loose one reaches across parallel tracks.
        JunctionIndex.Junction junction = null;
        float junctionD = JUNCTION_RADIUS_M;
        if (junctions != null) {
            for (JunctionIndex.Junction j : junctions) {
                float d = Float.isNaN(prevFixX)
                        ? (float) Math.hypot(j.x - x, j.y - y)
                        : distanceToSegment(j.x, j.y, prevFixX, prevFixY, x, y);
                if (d < junctionD) { junctionD = d; junction = j; }
            }
        }

        if (junction != null) {
            // Name AND position: two junctions can share a name and be miles apart, and
            // keying by name alone made the second one's entry clear the first one's.
            String key = "junction|" + junction.name + "@"
                    + Math.round(junction.x) + "," + Math.round(junction.y);
            if (enter(key)) {
                note("junction", junction.name, junction.x, junction.y, timeMs, speedMps);
            }
        }
        if (junction == null || junctionD > EXIT_MARGIN_JUNCTION) {
            leaveAllStarting("junction|");
        }
        prevFixX = x;
        prevFixY = y;

        // A station marker means "passed". A stop is its own numbered marker, so the
        // station is written on the way OUT, and only if the train never stood there -
        // otherwise the marker claimed a call that lasted as long as the whole visit,
        // which read as two hours at Crewe.
        if (station != null) {
            String key = clean(station.name);
            if (!key.equals(stationKey)) {
                stationKey = key;
                stationName = clean(station.name);
                stationX = station.x;
                stationY = station.y;
                stationSince = timeMs;
                stationStopped = inStop || speedMps <= STOPPED_MPS;
            }
        }
        if (station != null && stationD > EXIT_MARGIN_STATION && !stationKey.isEmpty()) {
            if (!stationStopped) {
                note("station", stationName, stationX, stationY, stationSince, speedMps);
            }
            stationKey = "";
        }
        if (stationKey.isEmpty() && station != null) {
            // still inside the bubble, nothing to close yet
        } else if (station == null && !stationKey.isEmpty()) {
            if (!stationStopped) {
                note("station", stationName, stationX, stationY, stationSince, speedMps);
            }
            stationKey = "";
        }

        String hereKind = station != null ? "station" : null;
        String hereName = station != null ? clean(station.name) : null;

        // Speed decides, and a median of the recent fixes decides, not one of them. Under
        // a station roof the position wanders - 121 m at York and 129 m at Manchester
        // Piccadilly while standing still for four minutes and twenty-one - and judging
        // "is it moving?" from that scatter threw both stops away. The speed comes from
        // Doppler and stays honest: it read 0.9 m/s median at York throughout.
        float medSpeed = medianSpeed(timeMs, speedMps);
        // Entering a stop is decided by the fix itself, so a stand is caught as it begins;
        // leaving it is decided by the median, so one glitch cannot end it.
        boolean slow = speedMps <= STOPPED_MPS;
        boolean gone = medSpeed >= MOVED_OFF_MPS;

        if (slow && !inStop) {
            if (!stationKey.isEmpty()) stationStopped = true;
            inStop = true;
            walking = false;
            stoppedSince = timeMs;
            stopAnchorX = x;
            stopAnchorY = y;
            clearStopFixes();
            stoppedKind = hereKind;
            stoppedName = hereName;
        } else if (inStop) {
            addStopFix(x, y);
            // A train really leaving would cover hundreds of metres. The allowance is far
            // above any wander a roof can produce and far below any real movement, so this
            // only catches a slow crawl being mistaken for a stand.
            float moved = (float) Math.hypot(x - stopAnchorX, y - stopAnchorY);
            if (moved > MOVED_AWAY_M && !walking) {
                android.util.Log.d(TAG, "not a stop: moved " + Math.round(moved)
                        + " m while slow");
                walking = true;
            }
            if (gone) {
                boolean stood = timeMs - stoppedSince > 3000L;
                if (!walking && stood) {
                    recordStop(timeMs);
                }
                inStop = false;
                walking = false;
            }
        }
    }

    /**
     * Write the stop marker, at the place the train actually stood.
     *
     * Named for the nearest known thing, in order of confidence: the station it stopped
     * in, a junction it stopped at, a town or village it stopped beside. The visit number
     * is always appended, so a train that stops at Stafford twice reads "Stafford (1)"
     * and "Stafford (2)" rather than the second becoming an unrelated "Near Stafford".
     */
    private void recordStop(long timeMs) {
        String base;
        if (!stationKey.isEmpty()) {
            base = stationName;                  // stopped inside a station's bubble
        } else if ("station".equals(stoppedKind) && stoppedName != null) {
            base = stoppedName;
        } else {
            base = nearestPlaceName(stopMedianX(), stopMedianY());
        }

        Integer n = stopVisits.get(base);
        int visit = (n == null ? 0 : n) + 1;
        stopVisits.put(base, visit);

        String name = base + " (" + visit + ")";
        // The middle of the stand, so the pin sits on the platform rather than wherever the
        // first roaming fix happened to be.
        double[] ll = Projection.toLatLon(data.projection, stopMedianX(), stopMedianY());
        if (ll != null) {
            int idx = recorder.addStop(name, ll[1], ll[0], stoppedSince, timeMs);
            if (endingRecording) recorder.hideDeparture(idx);
        }
    }

    /** Whether the train is entering a place it has not been in since leaving it. */
    private boolean enter(String key) {
        if (Boolean.TRUE.equals(inside.get(key))) return false;
        inside.put(key, true);
        return true;
    }

    /** Clear every entry with this key prefix - the train has left that place. */
    private void leaveAllStarting(String keyPrefix) {
        if (keyPrefix == null || keyPrefix.isEmpty()) return;
        inside.keySet().removeIf(k -> k.startsWith(keyPrefix));
    }

    /** Note a place; naming and timing only, the caller has decided it is a new visit. */
    private void note(String kind, String name, float gx, float gy, long timeMs) {
        note(kind, name, gx, gy, timeMs, Float.NaN);
    }

    /** The same, carrying the speed the train was doing, for the marker's detail line. */
    private void note(String kind, String name, float gx, float gy, long timeMs,
                      float speedMps) {
        double[] ll = Projection.toLatLon(data.projection, gx, gy);
        // The speed has to be handed on, not merely accepted: dropping it here left every
        // marker with no speed and the detail line permanently absent.
        if (ll != null) recorder.noteVisit(kind, name, ll[1], ll[0], timeMs, speedMps);
    }

    /** Nearest named thing to a stop: station, junction, then town or village. */
    private String nearestPlaceName(float x, float y) {
        if (data != null) {
            String best = null;
            float bestD = STATION_BUBBLE_M;
            for (RailData.Wpt w : data.wpts) {
                if (!"G01".equals(w.group)) continue;
                float d = (float) Math.hypot(w.x - x, w.y - y);
                if (d < bestD) { bestD = d; best = clean(w.name); }
            }
            if (best != null) return best;
        }
        if (junctions != null) {
            String best = null;
            float bestD = 600f;
            for (JunctionIndex.Junction j : junctions) {
                float d = (float) Math.hypot(j.x - x, j.y - y);
                if (d < bestD) { bestD = d; best = j.name; }
            }
            if (best != null) return best;
        }
        if (places != null) {
            String best = null;
            float bestD = 2500f;
            for (PlaceIndex.Place p : places) {
                float d = (float) Math.hypot(p.x - x, p.y - y);
                if (d < bestD) { bestD = d; best = p.name; }
            }
            if (best != null) return best;
        }
        return "Stop";
    }

    private void closeStop(long timeMs) {
        if (inStop && stoppedName != null) {
            recorder.departedFrom(stoppedKind, stoppedName, timeMs);
        }
        inStop = false;
        stoppedKind = stoppedName = null;
    }

    // ------------------------------------------------------------------ ELRs

    private void trackElr(Locator.Pos pos, long timeMs) {
        if (pos == null || !pos.valid) return;
        if (lastSegment == null || !lastSegment.line.equals(pos.line)) {
            closeSegment(timeMs);
            Segment s = new Segment();
            s.line = pos.line;
            s.fromDist = pos.dist;
            s.toDist = pos.dist;
            s.fromMs = timeMs;
            s.toMs = timeMs;
            segments.add(s);
            lastSegment = s;
            Log.d(TAG, "ELR " + s.line + " from " + s.fromDist);
        } else {
            lastSegment.toDist = pos.dist;
            lastSegment.toMs = timeMs;
        }
    }

    private void closeSegment(long timeMs) {
        if (lastSegment != null) lastSegment.toMs = timeMs;
    }

    public java.util.List<Segment> segmentsView() {
        return segments;
    }

    /**
     * Write the finished GPX and CSV into app storage and record where they are.
     *
     * <p>Filed here because the service owns the recording; the screen then copies them to
     * Drive or the chosen folder, which is the only place a folder permission lives.
     *
     * @return the base name, or null if it could not be written
     */
    public String finaliseToFiles(Context c, String baseName) {
        if (c == null || baseName == null || baseName.isEmpty()) return null;
        try {
            java.io.File dir = c.getFilesDir();
            java.io.File gpxFile = new java.io.File(dir, "final-" + baseName + ".gpx");
            String gpx = recorder.buildGpx(baseName);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(gpxFile)) {
                out.write(gpx.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            java.io.File csvFile = null;
            try {
                csvFile = writeCsv(c, "final-" + baseName);
            } catch (Exception ignored) {
            }
            // Published to the state file, which is how the screen learns the file is ready.
            recorder.publishFinal(c, gpxFile.getAbsolutePath(),
                    csvFile != null && csvFile.isFile() ? csvFile.getAbsolutePath() : "",
                    baseName + ".gpx");
            android.util.Log.d("GpxDbg", "finalised " + gpxFile.getName()
                    + " (" + gpx.length() + " bytes)");
            return baseName;
        } catch (Exception ex) {
            android.util.Log.w("GpxDbg", "finalise failed: " + ex);
            return null;
        }
    }

    // ------------------------------------------------------------------ CSV

    /** Same base name as the GPX, written beside the app's own files, not shared. */
    public File writeCsv(Context ctx, String baseName) throws Exception {
        File out = new File(ctx.getFilesDir(), baseName + ".csv");
        SimpleDateFormat date = new SimpleDateFormat("dd/MM/yyyy", Locale.UK);
        SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.UK);

        StringBuilder sb = new StringBuilder(16 * 1024);
        // the hand-off writes this as "final-<name>.csv"; the recording is called <name>
        String title = baseName.startsWith("final-") ? baseName.substring(6) : baseName;

        // One table throughout: one header and the same eleven columns in every row. The
        // recording's own details are the first rows, with the value in the Name column, and
        // an ELR stretch or a mark follows as rows of the same table. Every row has the same
        // number of columns, so a spreadsheet puts each kind of data in the same column all
        // the way down instead of moving it about.
        sb.append("Type,Name,ELR,Mileage,Date,Arrive,Depart,Stopped,Latitude,Longitude,"
                + "Elevation\n");
        csvRow(sb, "Recording", title);
        csvRow(sb, "Start", GpxRecorder.local(recorder.startMs()));
        csvRow(sb, "End", GpxRecorder.local(System.currentTimeMillis()));
        csvRow(sb, "Headcode", recorder.headcode);
        csvRow(sb, "Locomotive 1", recorder.loco1);
        csvRow(sb, "Locomotive 2", recorder.loco2);
        // the names the driver confirmed, falling back to the ones the app worked out
        String startPlace = recorder.startPlace == null || recorder.startPlace.isEmpty()
                ? startPlaceName() : recorder.startPlace;
        String endPlace = recorder.endPlace == null || recorder.endPlace.isEmpty()
                ? endPlaceName() : recorder.endPlace;
        csvRow(sb, "Start location", startPlace);
        csvRow(sb, "End location", endPlace);
        csvRow(sb, "Track points", String.valueOf(recorder.pointCount()));
        String gaps = recorder.gapNote().trim();
        if (!gaps.isEmpty()) csvRow(sb, "Note", gaps);

        for (Segment s : segments) {
            sb.append("ELR,").append(csv(s.line)).append(',')
              .append(csv(s.line)).append(',')
              .append(String.format(Locale.UK, "%.3f to %.3f", s.fromDist, s.toDist)).append(',')
              .append(csv(date.format(new Date(s.fromMs)))).append(',')
              .append(csv(time.format(new Date(s.fromMs)))).append(',')
              .append(csv(time.format(new Date(s.toMs)))).append(',')
              .append("NO,,,\n");
        }

        for (GpxRecorder.Mark m : recorder.marksView()) {
            sb.append(csv(m.kind)).append(',')
              .append(csv(m.name)).append(',')
              .append(",,")
              .append(csv(date.format(new Date(m.arriveMs)))).append(',')
              .append(csv(time.format(new Date(m.arriveMs)))).append(',')
              .append(m.stopped ? csv(time.format(new Date(m.departMs))) : "").append(',')
              .append(m.stopped ? "YES" : "NO").append(',')
              .append(String.format(Locale.UK, "%.6f", m.lat)).append(',')
              .append(String.format(Locale.UK, "%.6f", m.lon)).append(',')
              .append(elevation(recorder.elevationAt(m.arriveMs))).append('\n');
        }

        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        Log.d(TAG, "csv written " + out.getName() + " (" + sb.length() + " chars)");
        return out;
    }

    /** A metadata row of the one CSV table: kind and value, then the other columns empty. */
    private static void csvRow(StringBuilder sb, String type, String value) {
        sb.append(csv(type)).append(',').append(csv(value));
        for (int i = 2; i < 11; i++) sb.append(',');
        sb.append('\n');
    }

    /** Metres to one decimal for the CSV, or empty when the fix carried no height. */
    private static String elevation(double e) {
        return Double.isNaN(e) ? "" : String.format(Locale.UK, "%.1f", e);
    }

    /** The same CSV, written into a folder the user chose instead of app storage. */
    public android.net.Uri writeCsvToFolder(Context ctx, android.net.Uri treeUri,
                                            String baseName) throws Exception {
        File temp = new File(ctx.getCacheDir(), baseName + ".csv");
        writeCsv(ctx, baseName);                    // build it the one way, then copy
        File source = new File(ctx.getFilesDir(), baseName + ".csv");
        String text = new String(java.nio.file.Files.readAllBytes(source.toPath()),
                StandardCharsets.UTF_8);

        android.net.Uri created = null;
        Exception first = null;
        try {
            String treeDoc = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            android.net.Uri parent = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(treeUri, treeDoc);
            created = android.provider.DocumentsContract.createDocument(
                    ctx.getContentResolver(), parent, "text/csv", baseName + ".csv");
        } catch (Exception e) {
            first = e;
        }
        if (created == null) {
            try {
                created = android.provider.DocumentsContract.createDocument(
                        ctx.getContentResolver(), treeUri, "text/csv", baseName + ".csv");
            } catch (Exception e) {
                throw first != null ? first : e;
            }
        }
        if (created == null) throw new Exception("could not create the CSV in that folder");
        try (java.io.OutputStream out =
                     ctx.getContentResolver().openOutputStream(created, "wt")) {
            if (out != null) out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        source.delete();
        temp.delete();
        Log.d(TAG, "csv written to chosen folder " + created);
        return created;
    }

    public String startPlaceName() {
        return placeNameNear(firstX, firstY);
    }

    public String endPlaceName() {
        return placeNameNear(lastX, lastY);
    }

    /**
     * The nearest railway location: a station or a junction, whichever is closer, and never
     * a level crossing or other line-side feature. A name from the railway is what belongs
     * on the file, not the nearest village.
     */
    private String placeNameNear(float x, float y) {
        if (data == null || Float.isNaN(x) || Float.isNaN(y)) return "";
        String best = null;
        float bestD = 8000f;
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;
            float d = (float) Math.hypot(w.x - x, w.y - y);
            if (d < bestD) {
                bestD = d;
                best = clean(w.name);
            }
        }
        if (junctions != null) {
            for (JunctionIndex.Junction j : junctions) {
                float d = (float) Math.hypot(j.x - x, j.y - y);
                if (d < bestD) {
                    bestD = d;
                    best = j.name;
                }
            }
        }
        return best == null ? "" : best;
    }

    /**
     * Where the place named at (x, y) is: its grid position, or null if there is none.
     *
     * <p>The same choice {@link #placeNameNear} makes, so the remembered name can be filed
     * against the place itself rather than against one particular GPS fix.
     */
    public float[] placeCoordNear(float x, float y) {
        if (data == null || Float.isNaN(x) || Float.isNaN(y)) return null;
        float[] best = null;
        float bestD = 8000f;
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;
            float d = (float) Math.hypot(w.x - x, w.y - y);
            if (d < bestD) {
                bestD = d;
                best = new float[]{w.x, w.y};
            }
        }
        if (junctions != null) {
            for (JunctionIndex.Junction j : junctions) {
                float d = (float) Math.hypot(j.x - x, j.y - y);
                if (d < bestD) {
                    bestD = d;
                    best = new float[]{j.x, j.y};
                }
            }
        }
        return best;
    }

    private static String clean(String s) {
        if (s == null) return "";
        int i = s.indexOf(" [");
        return i > 0 ? s.substring(0, i) : s;
    }

    private static String csv(String s) {
        if (s == null) return "";
        return s.contains(",") || s.contains("\"")
                ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}
