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
    /** How close a fix must be to a station or junction to count as being at it. */
    private static final float PLACE_RADIUS_M = 90f;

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
    private final ArrayList<Segment> segments = new ArrayList<>();
    private Segment lastSegment;
    private final LinkedHashSet<String> places = new LinkedHashSet<>();

    /** Where the train stopped, so a station call can be closed when it moves again. */
    private String stoppedKind, stoppedName;
    private long stoppedSince;
    private boolean inStop;

    public float firstX = Float.NaN, firstY = Float.NaN;
    public float lastX = Float.NaN, lastY = Float.NaN;

    public void setData(RailData d) {
        data = d;
    }

    public void start() {
        recorder.start();
        segments.clear();
        lastSegment = null;
        places.clear();
        stoppedKind = stoppedName = null;
        inStop = false;
        stoppedSince = 0L;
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

    private void trackPlace(float x, float y, long timeMs, float speedMps) {
        if (data == null) return;
        boolean stopped = speedMps <= STOPPED_MPS;

        if (stopped) {
            if (stoppedSince == 0L) stoppedSince = timeMs;
        } else {
            stoppedSince = 0L;
        }

        RailData.Wpt nearest = null;
        float bestD = PLACE_RADIUS_M;
        boolean nearestIsStation = false;
        for (RailData.Wpt w : data.wpts) {
            boolean station = "G01".equals(w.group);
            boolean junction = "G02".equals(w.group);
            if (!station && !junction) continue;         // no crossings, no tunnels
            float d = (float) Math.hypot(w.x - x, w.y - y);
            if (d < bestD) {
                bestD = d;
                nearest = w;
                nearestIsStation = station;
            }
        }

        if (nearest != null) {
            String kind = nearestIsStation ? "station" : "junction";
            String name = clean(nearest.name);
            String key = kind + "|" + name;
            if (places.add(key)) {
                double[] ll = Projection.toLatLon(data.projection, nearest.x, nearest.y);
                if (ll != null) recorder.notePlace(kind, name, ll[1], ll[0], timeMs);
            }
            // standing at a station is a call, not a pass; three seconds of stillness is
            // the same threshold the PIS uses before it announces arrival
            if (stopped && timeMs - stoppedSince > 3000L) {
                if (!inStop || !name.equals(stoppedName)) {
                    closeStop(timeMs);
                    inStop = true;
                    stoppedKind = kind;
                    stoppedName = name;
                    recorder.stoppedAt(kind, name, stoppedSince);
                }
            }
        }

        if (!stopped && inStop) {
            closeStop(timeMs);
        }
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
