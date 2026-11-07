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
    private static final float JUNCTION_RADIUS_M = 150f;
    /** Speed at which the train has properly left, as opposed to someone walking. */
    private static final float MOVED_OFF_MPS = 3.0f;
    /** Displacement from where a stop began that means it was not a stop at all. */
    private static final float WALK_LIMIT_M = 45f;
    /** Revisiting a place within this window is the same visit, not a new one. */
    private static final long REVISIT_MS = 10L * 60L * 1000L;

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
    private final LinkedHashSet<String> places = new LinkedHashSet<>();

    /** Where the train stopped, so a station call can be closed when it moves again. */
    private String stoppedKind, stoppedName;
    private long stoppedSince;
    private boolean inStop;
    private boolean walking;
    private float stopAnchorX, stopAnchorY;
    private long stoppedMarkTime;
    private final java.util.HashMap<String, Long> lastVisit = new java.util.HashMap<>();

    public float firstX = Float.NaN, firstY = Float.NaN;
    public float lastX = Float.NaN, lastY = Float.NaN;

    public void setData(RailData d) {
        data = d;
    }

    public void setJunctions(java.util.List<JunctionIndex.Junction> j) {
        junctions = j;
    }

    public void start() {
        recorder.start();
        segments.clear();
        lastSegment = null;
        places.clear();
        stoppedKind = stoppedName = null;
        inStop = false;
        walking = false;
        stoppedSince = 0L;
        lastVisit.clear();
        firstX = firstY = lastX = lastY = Float.NaN;
        Log.d(TAG, "session started");
    }

    public void pause() {
        recorder.pause();
    }

    public void resume() {
        recorder.resume();
    }

    public void stop() {
        closeStop(System.currentTimeMillis());
        closeSegment(System.currentTimeMillis());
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
        if (!recorder.isRecording() || recorder.isPaused()) return;
        if (Float.isNaN(firstX)) { firstX = x; firstY = y; }
        lastX = x;
        lastY = y;

        if (data != null) {
            double[] ll = Projection.toLatLon(data.projection, x, y);
            if (ll != null) recorder.addFix(ll[1], ll[0], timeMs, speedMps);
            trackElr(pos, timeMs);
            trackPlace(x, y, timeMs, speedMps);
        } else {
            recorder.addFix(0, 0, timeMs, speedMps);
        }
    }

    // ------------------------------------------------------------------ places

    /**
     * Stations and junctions, and whether the train stopped at them.
     *
     * A station is a place the train calls at; a junction is a place it passes over. Both
     * get a timestamp, and both may be visited more than once on a trip, so a revisit more
     * than ten minutes after the last one is recorded as a new visit rather than folded
     * into the old.
     *
     * A stop is only a stop if the train stayed put: walking to the other end of the cab
     * moves the fix tens of metres at walking pace, which is why the displacement from
     * where the stop began is what decides, not speed alone.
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
        JunctionIndex.Junction junction = null;
        float junctionD = JUNCTION_RADIUS_M;
        if (junctions != null) {
            for (JunctionIndex.Junction j : junctions) {
                float d = (float) Math.hypot(j.x - x, j.y - y);
                if (d < junctionD) { junctionD = d; junction = j; }
            }
        }

        if (junction != null) {
            maybeNote("junction", junction.name, junction.x, junction.y, timeMs);
        }
        if (station != null) {
            maybeNote("station", clean(station.name), station.x, station.y, timeMs);
        }

        // Where are we standing, for the stop logic? A station bubble is a place; a
        // junction is a point on the track and not somewhere a train waits to reverse.
        String hereKind = station != null ? "station" : null;
        String hereName = station != null ? clean(station.name) : null;

        boolean slow = speedMps <= STOPPED_MPS;
        boolean gone = speedMps >= MOVED_OFF_MPS;

        if (slow && !inStop) {
            inStop = true;
            walking = false;
            stoppedSince = timeMs;
            stopAnchorX = x;
            stopAnchorY = y;
            stoppedKind = hereKind;
            stoppedName = hereName;
            stoppedMarkTime = timeMs;
        } else if (inStop) {
            float moved = (float) Math.hypot(x - stopAnchorX, y - stopAnchorY);
            if (moved > WALK_LIMIT_M) {
                // the fix has wandered - someone walking about the train, not a stop
                if (!walking) {
                    android.util.Log.d(TAG, "not a stop: moved " + Math.round(moved)
                            + " m while slow");
                }
                walking = true;
            }
            if (gone || moved > STATION_BUBBLE_M * 2) {
                long departed = timeMs;
                boolean stood = timeMs - stoppedSince > 3000L;
                if (!walking && stood) {
                    if ("station".equals(stoppedKind) && stoppedName != null) {
                        recorder.stoppedAt("station", stoppedName, stoppedSince);
                        recorder.departedFrom("station", stoppedName, departed);
                    } else {
                        // a stop away from any station: its own marker, named for where
                        // it happened so the file does not fill up with anonymous blobs
                        String label = nearestPlaceName(stopAnchorX, stopAnchorY);
                        int idx = recorder.addStop(label, stopAnchorX, stopAnchorY,
                                stoppedSince, departed);
                        if (idx < 0) {
                            // already stopped here recently: move the departure instead
                            recorder.departedFrom("stop", label, departed);
                        }
                    }
                }
                inStop = false;
                walking = false;
            }
        }
    }

    /** Note a place, unless it is the same visit we already have. */
    private void maybeNote(String kind, String name, float gx, float gy, long timeMs) {
        String key = kind + "|" + name;
        Long last = lastVisit.get(key);
        if (last != null && timeMs - last < REVISIT_MS) return;
        lastVisit.put(key, timeMs);
        double[] ll = Projection.toLatLon(data.projection, gx, gy);
        if (ll != null) recorder.notePlace(kind, name, ll[1], ll[0], timeMs);
    }

    /** Nearest named place to a stop, so the marker says something useful. */
    private String nearestPlaceName(float x, float y) {
        String best = "Stop";
        float bestD = 600f;
        if (junctions != null) {
            for (JunctionIndex.Junction j : junctions) {
                float d = (float) Math.hypot(j.x - x, j.y - y);
                if (d < bestD) { bestD = d; best = j.name; }
            }
        }
        if (data != null) {
            for (RailData.Wpt w : data.wpts) {
                if (!"G01".equals(w.group)) continue;
                float d = (float) Math.hypot(w.x - x, w.y - y);
                if (d < bestD) { bestD = d; best = clean(w.name); }
            }
        }
        return best.equals("Stop") ? "Stop" : "Near " + best;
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

    // ------------------------------------------------------------------ CSV

    /** Same base name as the GPX, written beside the app's own files, not shared. */
    public File writeCsv(Context ctx, String baseName) throws Exception {
        File out = new File(ctx.getFilesDir(), baseName + ".csv");
        SimpleDateFormat date = new SimpleDateFormat("dd/MM/yyyy", Locale.UK);
        SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.UK);

        StringBuilder sb = new StringBuilder(16 * 1024);
        sb.append("Recording,").append(csv(baseName)).append('\n');
        sb.append("Start,").append(csv(GpxRecorder.local(recorder.startMs()))).append('\n');
        sb.append("End,").append(csv(GpxRecorder.local(System.currentTimeMillis()))).append('\n');
        sb.append("Headcode,").append(csv(recorder.headcode)).append('\n');
        sb.append("Locomotive 1,").append(csv(recorder.loco1)).append('\n');
        sb.append("Locomotive 2,").append(csv(recorder.loco2)).append('\n');
        sb.append("Start location,").append(csv(startPlaceName())).append('\n');
        sb.append("End location,").append(csv(endPlaceName())).append('\n');
        sb.append("Track points,").append(recorder.pointCount()).append('\n');
        sb.append('\n');

        sb.append("Type,Name,ELR,Mileage,Date,Arrive,Depart,Stopped,Latitude,Longitude\n");

        for (Segment s : segments) {
            sb.append("ELR,").append(csv(s.line)).append(',')
              .append(csv(s.line)).append(',')
              .append(String.format(Locale.UK, "%.3f to %.3f", s.fromDist, s.toDist)).append(',')
              .append(csv(date.format(new Date(s.fromMs)))).append(',')
              .append(csv(time.format(new Date(s.fromMs)))).append(',')
              .append(csv(time.format(new Date(s.toMs)))).append(',')
              .append("NO,,\n");
        }

        for (GpxRecorder.Mark m : recorder.marksView()) {
            sb.append(csv(m.kind)).append(',')
              .append(csv(m.name)).append(',')
              .append(",,,")
              .append(csv(date.format(new Date(m.arriveMs)))).append(',')
              .append(csv(time.format(new Date(m.arriveMs)))).append(',')
              .append(m.stopped ? csv(time.format(new Date(m.departMs))) : "").append(',')
              .append(m.stopped ? "YES" : "NO").append(',')
              .append(String.format(Locale.UK, "%.6f", m.lat)).append(',')
              .append(String.format(Locale.UK, "%.6f", m.lon)).append('\n');
        }

        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        }
        Log.d(TAG, "csv written " + out.getName() + " (" + sb.length() + " chars)");
        return out;
    }

    public String startPlaceName() {
        return placeNameNear(firstX, firstY);
    }

    public String endPlaceName() {
        return placeNameNear(lastX, lastY);
    }

    private String placeNameNear(float x, float y) {
        if (data == null || Float.isNaN(x) || Float.isNaN(y)) return "";
        RailData.Wpt best = null;
        float bestD = 8000f;
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;
            float d = (float) Math.hypot(w.x - x, w.y - y);
            if (d < bestD) { bestD = d; best = w; }
        }
        return best == null ? "" : clean(best.name);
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
