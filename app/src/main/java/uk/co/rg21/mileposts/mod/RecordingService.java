package uk.co.rg21.mileposts.mod;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * Keeps a GPX recording going while the screen is off.
 *
 * <p>Without this the activity stops asking for location updates the moment it is
 * backgrounded, so a recording made in a pocket would silently flatline. A foreground
 * service with its own location request and a wake lock is the only way Android lets a
 * journey be recorded while the phone is locked.
 *
 * <p>The service owns nothing but the plumbing: positions go into {@link GpxSession}, the
 * same object the screen writes to, so the file is continuous whichever was in front.
 */
public class RecordingService extends Service implements LocationListener {

    private static final String TAG = "GpxDbg";
    private static final String CHANNEL = "recording";
    private static final int NOTE_ID = 4711;

    public static final String ACTION_START = "uk.co.rg21.mileposts.mod.REC_START";
    public static final String ACTION_PAUSE = "uk.co.rg21.mileposts.mod.REC_PAUSE";
    public static final String ACTION_RESUME = "uk.co.rg21.mileposts.mod.REC_RESUME";
    public static final String ACTION_STOP = "uk.co.rg21.mileposts.mod.REC_STOP";
    /** Stop and throw the recording away: no file is written, nothing is handed over. */
    public static final String ACTION_DISCARD = "uk.co.rg21.mileposts.mod.REC_DISCARD";
    /** A fix from the route simulator, which runs in the screen's process. */
    public static final String ACTION_SIM_FIX = "uk.co.rg21.mileposts.mod.REC_SIMFIX";
    public static final String EXTRA_DATASET = "dataset";

    /** Movement above this resumes a paused recording (7 mph). */
    private static final float AUTO_RESUME_MPS = 3.13f;

    /** Holds whether a recording was running, so a restart after a kill can resume it. */
    static final String PREFS = "recording";
    private long lastPublishMs;
    private long lastPlaceMs;
    private LocationManager lm;
    private PowerManager.WakeLock lock;
    private volatile RailData data;
    /** The same gate and smoothing as the screen: recorded points are the journey itself. */
    private final FixFilter fixFilter = new FixFilter();

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // A null intent means Android restarted us after a kill. If a recording was running
        // when the process died, start it again by itself: the phone is in a pocket and the
        // driver will not notice a silent stop, so the only useful behaviour is to carry on.
        // The interrupted file is kept for recovery; the new session records into a new one.
        boolean wasRecording = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean("recActive", false);
        if (intent == null && !GpxSession.active()) {
            if (!wasRecording) {
                Log.d(TAG, "restarted with no session; stopping");
                stopSelf();
                return START_NOT_STICKY;
            }
            carryOnAfterKill("Android restarted the service", null);
            return START_STICKY;
        }
        String action = intent == null ? ACTION_START : intent.getStringExtra("action");
        // The watchdog, or the screen noticing the recorder has gone quiet, asking for the
        // recording to be brought back. Never a fresh start: with no recording wanted it
        // stands down, and with one alive it only confirms itself.
        if (intent != null && intent.getBooleanExtra(EXTRA_REVIVE, false)) {
            // started as a foreground service, so it must go foreground whatever it decides
            startInForeground("Recording");
            if (!wasRecording) {
                Log.d(TAG, "revive asked for with no recording wanted: standing down");
                if (!GpxSession.active()) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
                return START_NOT_STICKY;
            }
            if (!GpxSession.active() && !restoring) {
                carryOnAfterKill("revived by " + intent.getStringExtra(EXTRA_REVIVE_BY), null);
            } else {
                GpxSession.get().recorder.publishState(this);
            }
            return START_STICKY;
        }
        if (ACTION_SIM_FIX.equals(action)) {
            GpxSession sim = GpxSession.get();
            if (sim.recorder.isRecording() && data != null && !restoring) {
                float x = intent.getFloatExtra("x", 0f), y = intent.getFloatExtra("y", 0f);
                Locator.Pos p = Locator.locateXY(data, x, y);
                synchronized (sim) {
                    sim.update(x, y, intent.getFloatExtra("speed", 0f), p,
                            System.currentTimeMillis());
                }
            }
            return START_STICKY;
        }
        // Discard: stop, drop the working copy, and write no finished file - a file written
        // here was never filed, and then turned up as the NEXT recording's save.
        if (intent != null && ACTION_DISCARD.equals(action)) {
            GpxSession s = GpxSession.get();
            synchronized (s) {
                s.stop();
                s.recorder.attach(this);
                // keeps the copy if it holds a journey this process never saw
                s.recorder.clearWorkingCopy();
                s.recorder.publishState(this);
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean("recActive", false).apply();
            RecordingWatchdog.cancel(this);
            Log.d(TAG, "recording discarded");
            stopSelf();
            return START_NOT_STICKY;
        }
        // The details the driver confirmed in the finish dialog arrive with the stop.
        if (intent != null && ACTION_STOP.equals(action)) {
            GpxSession s = GpxSession.get();
            if (restoring) {
                // still reading the earlier part back in: save once that is done
                pendingStop = intent;
                Log.d(TAG, "stop asked for while restoring: will save when restored");
                return START_STICKY;
            }
            if (!s.recorder.isRecording() && wasRecording && hasEarlierCopy()) {
                // Android killed the recorder and nothing brought it back, so this process
                // has nothing - the journey is only on disk. Read it back, then save it.
                // Saving straight away wrote an empty file and deleted the journey.
                carryOnAfterKill("stop pressed after a kill", intent);
                return START_STICKY;
            }
            finishAndSave(intent);
            return START_NOT_STICKY;
        }
        if (action == null) action = ACTION_START;

        switch (action) {
            case ACTION_PAUSE:
                GpxSession.get().pause();
                updateNotification("Paused");
                return START_STICKY;
            case ACTION_RESUME:
                GpxSession.get().resume();
                updateNotification("Recording");
                return START_STICKY;
            case ACTION_STOP:
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putBoolean("recActive", false).apply();
                RecordingWatchdog.cancel(this);      // nothing left to bring back
                GpxSession.get().stop();
                stopSelf();
                return START_NOT_STICKY;
            default:
                break;
        }

        String ds = intent == null ? null : intent.getStringExtra(EXTRA_DATASET);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean("recActive", true)
                .putString("dataset", ds == null ? "linedata_gb.txt" : ds)
                .apply();
        RecordingWatchdog.arm(this);
        GpxSession gs = GpxSession.get();
        gs.recorder.attach(this);
        if (!gs.recorder.isRecording()) {
            gs.start();
            fixFilter.reset();
        }
        gs.recorder.publishState(this);
        startInForeground("Recording");
        acquireLock();
        startLocationService(intent);
        return START_STICKY;
    }

    /** Ask the service to bring a recording back if it has died; harmless if it has not. */
    public static final String EXTRA_REVIVE = "revive";
    public static final String EXTRA_REVIVE_BY = "reviveBy";

    /** True while an earlier copy is being read back in; fixes wait until it is done. */
    private volatile boolean restoring;
    /** The copy to read back once the line data is loaded. Volatile: set on the main thread,
     * read by the restore thread. */
    private volatile java.io.File pendingRestore;
    /** A stop that arrived while restoring, carried out when the restore finishes. */
    private volatile Intent pendingStop;

    /** Whether this recording's working copy is on disk to be read back. */
    private boolean hasEarlierCopy() {
        java.io.File live = new java.io.File(getFilesDir(), GpxRecorder.WORK_FILE);
        return live.isFile() && live.length() > 200;
    }

    /**
     * Android killed the recorder mid-journey: carry the same recording on.
     *
     * <p>This used to start a fresh recording and set the old one aside, to be offered back
     * only when the app was next opened with nothing recording - which, with the recording
     * running again, never happened. On 14 December that cost three hours of a four-hour
     * run: the save at the end held only the 20 minutes after the restart. Now the earlier
     * part is read back in and the recording continues as one, with a marked gap.
     *
     * @param stop a stop to carry out once restored, or null to keep recording
     */
    private void carryOnAfterKill(String why, Intent stop) {
        Log.w(TAG, "recording lost its process (" + why + "): carrying it on");
        GpxSession fresh = GpxSession.reset();
        fresh.recorder.attach(this);
        fresh.start();                                // moves the working copy aside
        fixFilter.reset();
        // Only the copy this start has just moved aside belongs to this recording. Any other
        // interrupted file is an earlier journey waiting to be recovered, and reading it back
        // in here would attach it to this recording.
        java.io.File earlier = fresh.recorder.lastKept;
        pendingRestore = earlier;
        pendingStop = stop;
        restoring = earlier != null;
        if (data != null) prepareSession(fresh);
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("recActive", true).apply();
        RecordingWatchdog.arm(this);
        startInForeground("Recording (restarted)");
        acquireLock();
        startLocationService(null);
        if (!restoring) {
            // nothing on disk to read back after all
            if (stop != null) finishAndSave(stop);
            pendingStop = null;
        } else if (data != null) {
            // line data already here (the process survived): restore on a thread anyway,
            // a long run is thousands of points
            new Thread(this::finishRestore, "rec-restore").start();
        }
        // otherwise the line data loader started above restores once it has loaded
    }

    /** Give the session the line data, junctions and places: a reset session has none. */
    private void prepareSession(GpxSession s) {
        if (data == null) return;
        s.setData(data);
        s.setJunctions(JunctionIndex.load(this, data));
        s.setPlaces(PlaceIndex.load(this, data));
    }

    /** Read the earlier copy back in, then carry out any stop that was waiting. */
    private void finishRestore() {
        GpxSession s = GpxSession.get();
        java.io.File earlier = pendingRestore;
        pendingRestore = null;
        if (earlier != null) {
            prepareSession(s);
            int n = s.restoreFrom(earlier);
            s.recorder.restartedAtMs = System.currentTimeMillis();
            // Only once the new working copy holds everything is the old one let go of.
            if (n > 0 && s.recorder.checkpointNow()
                    && GpxRecorder.countFixes(new java.io.File(getFilesDir(),
                    GpxRecorder.WORK_FILE)) >= n) {
                //noinspection ResultOfMethodCallIgnored
                earlier.delete();
            } else {
                Log.w(TAG, "restore of " + earlier.getName() + " incomplete (" + n
                        + " points): left in place for recovery");
            }
            s.recorder.publishState(this);
        }
        restoring = false;
        updateNotification("Recording (restarted at " + new java.text.SimpleDateFormat(
                "HH:mm", java.util.Locale.UK).format(new java.util.Date()) + ")");
        final Intent stop = pendingStop;
        pendingStop = null;
        if (stop != null) {
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(() -> finishAndSave(stop));
        }
    }

    /** Stop, write the finished files for the screen to file, and stand down. */
    private void finishAndSave(Intent intent) {
        GpxSession s = GpxSession.get();
        String base;
        synchronized (s) {
            s.recorder.attach(this);
            // which stop this is, so the screen files this file and not an older one
            s.recorder.stopId = intent.getStringExtra("stopId");
            rememberPlaceNames(s, intent.getStringExtra("from"), intent.getStringExtra("to"));
            s.recorder.setDetails(intent.getStringExtra("headcode"),
                    intent.getStringExtra("loco1"), intent.getStringExtra("loco2"),
                    intent.getStringExtra("from"), intent.getStringExtra("to"));
            base = baseNameFor(s);
            s.stop();
            // publishes the finished file's details; the working copy is only let go of
            // once that file exists, and even then never if it holds more than the file
            if (s.finaliseToFiles(this, base) != null) s.recorder.clearWorkingCopy();
        }
        // No publishState here: it would rewrite the state file and drop the final* keys
        // that finaliseToFiles has just written, leaving the screen waiting for a file
        // that exists.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean("recActive", false).apply();
        RecordingWatchdog.cancel(this);      // nothing left to bring back
        updateNotification("Saved " + base);
        stopSelf();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        heartbeat.postDelayed(beat, 60000L);
    }

    // ------------------------------------------------------------------ heartbeat

    private final android.os.Handler heartbeat =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile long lastFixMs;
    private volatile float lastFixAccM = -1f;

    /**
     * Once a minute, how the recorder and the phone are: for the rolling log, so the minutes
     * before a kill show what the phone was doing - battery, power saving, memory, GPS.
     */
    private final Runnable beat = new Runnable() {
        @Override
        public void run() {
            try {
                Log.i("RecBeat", status());
            } catch (Exception ignored) {
            }
            heartbeat.postDelayed(this, 60000L);
        }
    };

    private String status() {
        GpxSession s = GpxSession.get();
        StringBuilder sb = new StringBuilder();
        sb.append(s.recorder.isRecording() ? (s.recorder.isPaused() ? "paused" : "recording")
                : "not recording");
        sb.append(", ").append(s.recorder.pointCount()).append(" points, ")
          .append(String.format(java.util.Locale.UK, "%.1f mi", s.recorder.miles()));
        if (restoring) sb.append(", RESTORING");
        sb.append(", last fix ").append(lastFixMs == 0L ? "never"
                : ((System.currentTimeMillis() - lastFixMs) / 1000L) + " s ago");
        if (lastFixAccM >= 0f) sb.append(" ±").append(Math.round(lastFixAccM)).append(" m");
        sb.append(", data ").append(data == null ? "not loaded" : "loaded");
        try {
            android.content.Intent b = registerReceiver(null,
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int lvl = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                int plug = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
                int temp = b.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
                sb.append(", battery ").append(lvl * 100 / Math.max(1, scale)).append('%')
                  .append(plug != 0 ? " charging" : "")
                  .append(String.format(java.util.Locale.UK, " %.1f°C", temp / 10f));
            }
        } catch (Exception ignored) {
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            sb.append(", power saver ").append(pm.isPowerSaveMode() ? "ON" : "off");
            sb.append(", doze ").append(pm.isDeviceIdleMode() ? "ON" : "off");
            sb.append(", screen ").append(pm.isInteractive() ? "on" : "off");
            sb.append(", thermal ").append(pm.getCurrentThermalStatus());
        }
        sb.append(", wake lock ").append(lock != null && lock.isHeld() ? "held" : "NOT held");
        Runtime rt = Runtime.getRuntime();
        sb.append(", heap ").append((rt.totalMemory() - rt.freeMemory()) >> 20).append('/')
          .append(rt.maxMemory() >> 20).append(" MB");
        android.app.ActivityManager am =
                (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            sb.append(", phone free ").append(mi.availMem >> 20).append(" MB")
              .append(mi.lowMemory ? " LOW" : "");
        }
        return sb.toString();
    }

    /**
     * "20261205 2056 - Ardwick to Crewe - 3Q81 - 37425": the name the file is known by.
     * Built here because the service owns the recording, and the screen only asks for it.
     */
    /**
     * The automatic name for a place, or the name the driver gave that place before.
     * Matches on the place named (the station or junction) and on the fix position.
     */
    private String namedWithAlias(GpxSession s, float x, float y, String automatic) {
        float[] pc = s.placeCoordNear(x, y);
        float px = pc == null ? Float.NaN : pc[0];
        float py = pc == null ? Float.NaN : pc[1];
        return PlaceAlias.nameAt(this, px, py, x, y, automatic);
    }

    /**
     * A From or To the driver changed from the automatic name becomes the name for that
     * place from now on: remembered by its position, and used when a later recording starts
     * or ends within 50 m of it.
     */
    private void rememberPlaceNames(GpxSession s, String from, String to) {
        if (from != null && !from.isEmpty() && !from.equals(s.recorder.startPlace)
                && !Float.isNaN(s.firstX)) {
            float[] pc = s.placeCoordNear(s.firstX, s.firstY);
            if (pc != null) PlaceAlias.remember(this, pc[0], pc[1], from);
            else PlaceAlias.remember(this, s.firstX, s.firstY, from);
        }
        if (to != null && !to.isEmpty() && !to.equals(s.recorder.endPlace)
                && !Float.isNaN(s.lastX)) {
            float[] pc = s.placeCoordNear(s.lastX, s.lastY);
            if (pc != null) PlaceAlias.remember(this, pc[0], pc[1], to);
            else PlaceAlias.remember(this, s.lastX, s.lastY, to);
        }
    }

    private String baseNameFor(GpxSession s) {
        java.text.SimpleDateFormat df =
                new java.text.SimpleDateFormat("yyyyMMdd HHmm", java.util.Locale.UK);
        String when = df.format(new java.util.Date(s.recorder.startMs()));
        String from = s.recorder.startPlace == null || s.recorder.startPlace.isEmpty()
                ? namedWithAlias(s, s.firstX, s.firstY, s.startPlaceName())
                : s.recorder.startPlace;
        String to = s.recorder.endPlace == null || s.recorder.endPlace.isEmpty()
                ? namedWithAlias(s, s.lastX, s.lastY, s.endPlaceName())
                : s.recorder.endPlace;
        if (from == null || from.isEmpty()) from = "Start";
        if (to == null || to.isEmpty()) to = "End";
        String locos = s.recorder.loco1 == null ? "" : s.recorder.loco1;
        if (s.recorder.loco2 != null && !s.recorder.loco2.isEmpty()) {
            locos = locos.isEmpty() ? s.recorder.loco2 : locos + " + " + s.recorder.loco2;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(when).append(" - ").append(from).append(" to ").append(to);
        if (s.recorder.headcode != null && !s.recorder.headcode.isEmpty()) {
            sb.append(" - ").append(s.recorder.headcode);
        }
        if (!locos.isEmpty()) sb.append(" - ").append(locos);
        return sb.toString();
    }

    private void startLocationService(Intent intent) {
        if (lm == null) lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this);
            Log.d(TAG, "service listening for fixes");
        } catch (SecurityException e) {
            Log.d(TAG, "no location permission in service: " + e.getMessage());
        }

        if (data == null) {
            String file = intent == null ? null : intent.getStringExtra(EXTRA_DATASET);
            if (file == null) file = "linedata_gb.txt";
            final String dataset = file;
            new Thread(() -> {
                try {
                    data = RailData.load(RecordingService.this, dataset);
                    prepareSession(GpxSession.get());
                    Log.d(TAG, "service loaded " + dataset
                            + " (" + data.wpts.size() + " waypoints)");
                } catch (Exception e) {
                    Log.d(TAG, "service could not load data: " + e.getMessage());
                }
                // A recording carried on after a kill is read back in now the data is here.
                // If the data would not load, the earlier copy stays on disk for recovery.
                if (restoring) {
                    if (data != null) {
                        finishRestore();
                    } else {
                        restoring = false;
                        final Intent stop = pendingStop;
                        pendingStop = null;
                        if (stop != null) {
                            new android.os.Handler(android.os.Looper.getMainLooper())
                                    .post(() -> finishAndSave(stop));
                        }
                    }
                }
            }, "rec-data").start();
        }
    }

    @Override
    public void onLocationChanged(Location loc) {
        lastFixMs = System.currentTimeMillis();
        lastFixAccM = loc.hasAccuracy() ? loc.getAccuracy() : -1f;
        GpxSession session = GpxSession.get();
        session.recorder.attach(this);          // so the working copy can be kept
        if (!session.recorder.isRecording() || data == null || restoring) return;

        double[] xy = Projection.toGrid(data.projection, loc.getLongitude(), loc.getLatitude());
        if (xy == null) return;
        float x = (float) xy[0], y = (float) xy[1];
        float speed = loc.hasSpeed() ? loc.getSpeed() : 0f;
        // The same gate and smoothing as the screen: a noisy fix recorded is a kink in the
        // GPX that nothing later can remove.
        float[] kept = fixFilter.accept(x, y,
                loc.hasAccuracy() ? loc.getAccuracy() : Float.NaN, speed,
                android.os.SystemClock.elapsedRealtime());
        if (kept == null) return;
        x = kept[0];
        y = kept[1];
        Locator.Pos pos = Locator.locateXY(data, x, y);

        // A pause left on by mistake must not cost the journey: movement above 7 mph
        // resumes by itself, whether the app is on screen or the phone is in a pocket.
        if (session.recorder.isPaused() && speed > AUTO_RESUME_MPS) {
            session.resume();
            updateNotification("Recording");
            Log.d(TAG, "auto-resumed at " + Math.round(speed * 2.2369f) + " mph");
        }
        // height, when the fix has one: kept for gradients later
        double ele = loc.hasAltitude() ? loc.getAltitude() : Double.NaN;
        synchronized (session) {
            session.update(x, y, speed, pos, System.currentTimeMillis(), ele);
        }
        // Keep the screen's copy of the state current, once a second at most.
        long nowMs = System.currentTimeMillis();
        // The place names the stop dialog offers. They used to be worked out by the screen
        // at stop; now the recording lives here, nothing worked them out and the From and
        // To boxes came up empty. The start is named once, the end kept current.
        if (nowMs - lastPlaceMs > 15000L) {
            lastPlaceMs = nowMs;
            if (session.recorder.startPlace == null || session.recorder.startPlace.isEmpty()) {
                String sp = session.startPlaceName();
                if (sp != null && !sp.isEmpty()) {
                    session.recorder.startPlace =
                            namedWithAlias(session, session.firstX, session.firstY, sp);
                }
            }
            String ep = session.endPlaceName();
            if (ep != null && !ep.isEmpty()) {
                session.recorder.endPlace =
                        namedWithAlias(session, session.lastX, session.lastY, ep);
            }
        }
        if (nowMs - lastPublishMs > 1000L) {
            lastPublishMs = nowMs;
            session.recorder.publishState(this);
        }
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    @Override
    public void onStatusChanged(String provider, int status, android.os.Bundle extras) {
    }

    // ------------------------------------------------------------------ plumbing

    private void startInForeground(String text) {
        Notification n = build(text);
        try {
            startForeground(NOTE_ID, n);
        } catch (Exception e) {
            Log.d(TAG, "startForeground failed: " + e.getMessage());
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTE_ID, build(text));
    }

    private Notification build(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Recording journey")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setOngoing(true)
                .setContentIntent(pi);

        GpxSession s = GpxSession.get();
        b.addAction(new Notification.Action.Builder(null, "Pause",
                serviceIntent(ACTION_PAUSE)).build());
        b.addAction(new Notification.Action.Builder(null, "Stop",
                serviceIntent(ACTION_STOP)).build());
        return b.build();
    }

    private PendingIntent serviceIntent(String action) {
        Intent i = new Intent(this, RecordingService.class).putExtra("action", action);
        return PendingIntent.getService(this, action.hashCode(), i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel c = new NotificationChannel(CHANNEL, "Journey recording",
                NotificationManager.IMPORTANCE_LOW);
        c.setDescription("Shown while a GPX recording is running");
        nm.createNotificationChannel(c);
    }

    private void acquireLock() {
        if (lock != null && lock.isHeld()) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "railwaytoolkit:recording");
        lock.setReferenceCounted(false);
        lock.acquire(6 * 60 * 60 * 1000L);      // a long run, then released by the system
        Log.d(TAG, "wake lock held");
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        heartbeat.removeCallbacks(beat);
        Log.i("RecBeat", "service destroyed: " + status());
        if (lm != null) {
            try {
                lm.removeUpdates(this);
            } catch (Exception ignored) {
            }
        }
        if (lock != null && lock.isHeld()) lock.release();
        Log.d(TAG, "service destroyed");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
