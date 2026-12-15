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
    private RailData data;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // A null intent means Android restarted us after a kill. If a recording was running
        // when the process died, start it again by itself: the phone is in a pocket and the
        // driver will not notice a silent stop, so the only useful behaviour is to carry on.
        // The interrupted file is kept for recovery; the new session records into a new one.
        if (intent == null && !GpxSession.active()) {
            boolean wasRecording = getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getBoolean("recActive", false);
            if (!wasRecording) {
                Log.d(TAG, "restarted with no session; stopping");
                stopSelf();
                return START_NOT_STICKY;
            }
            Log.d(TAG, "restarted after a kill while recording: resuming");
            GpxSession fresh = GpxSession.reset();
            fresh.recorder.attach(this);
            fresh.start();
            startInForeground("Recording (resumed)");
            acquireLock();
            startLocationService(null);
            updateNotification("Recording (resumed)");
            return START_STICKY;
        }
        String action = intent == null ? ACTION_START : intent.getStringExtra("action");
        if (ACTION_SIM_FIX.equals(action)) {
            GpxSession sim = GpxSession.get();
            if (sim.recorder.isRecording() && data != null) {
                float x = intent.getFloatExtra("x", 0f), y = intent.getFloatExtra("y", 0f);
                Locator.Pos p = Locator.locateXY(data, x, y);
                sim.update(x, y, intent.getFloatExtra("speed", 0f), p,
                        System.currentTimeMillis());
            }
            return START_STICKY;
        }
        // Discard: stop, drop the working copy, and write no finished file - a file written
        // here was never filed, and then turned up as the NEXT recording's save.
        if (intent != null && ACTION_DISCARD.equals(action)) {
            GpxSession s = GpxSession.get();
            s.stop();
            s.recorder.clearWorkingCopy();
            s.recorder.publishState(this);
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
            // which stop this is, so the screen files this file and not an older one
            s.recorder.stopId = intent.getStringExtra("stopId");
            s.recorder.setDetails(intent.getStringExtra("headcode"),
                    intent.getStringExtra("loco1"), intent.getStringExtra("loco2"),
                    intent.getStringExtra("from"), intent.getStringExtra("to"));
            String base = baseNameFor(s);
            s.stop();
            s.finaliseToFiles(this, base);       // publishes the finished file's details
            s.recorder.clearWorkingCopy();
            // No publishState here: it would rewrite the state file and drop the final* keys
            // that finaliseToFiles has just written, leaving the screen waiting for a file
            // that exists.
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean("recActive", false).apply();
            RecordingWatchdog.cancel(this);      // nothing left to bring back
            updateNotification("Saved " + base);
            stopSelf();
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
        if (!gs.recorder.isRecording()) gs.start();
        gs.recorder.publishState(this);
        startInForeground("Recording");
        acquireLock();
        startLocationService(intent);
        return START_STICKY;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    /**
     * "20261205 2056 - Ardwick to Crewe - 3Q81 - 37425": the name the file is known by.
     * Built here because the service owns the recording, and the screen only asks for it.
     */
    private static String baseNameFor(GpxSession s) {
        java.text.SimpleDateFormat df =
                new java.text.SimpleDateFormat("yyyyMMdd HHmm", java.util.Locale.UK);
        String when = df.format(new java.util.Date(s.recorder.startMs()));
        String from = s.recorder.startPlace == null || s.recorder.startPlace.isEmpty()
                ? s.startPlaceName() : s.recorder.startPlace;
        String to = s.recorder.endPlace == null || s.recorder.endPlace.isEmpty()
                ? s.endPlaceName() : s.recorder.endPlace;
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
                    GpxSession.get().setData(data);
                    GpxSession.get().setJunctions(JunctionIndex.load(RecordingService.this, data));
                    GpxSession.get().setPlaces(PlaceIndex.load(RecordingService.this, data));
                    Log.d(TAG, "service loaded " + dataset
                            + " (" + data.wpts.size() + " waypoints)");
                } catch (Exception e) {
                    Log.d(TAG, "service could not load data: " + e.getMessage());
                }
            }, "rec-data").start();
        }
    }

    @Override
    public void onLocationChanged(Location loc) {
        GpxSession session = GpxSession.get();
        session.recorder.attach(this);          // so the working copy can be kept
        if (!session.recorder.isRecording() || data == null) return;

        double[] xy = Projection.toGrid(data.projection, loc.getLongitude(), loc.getLatitude());
        if (xy == null) return;
        float x = (float) xy[0], y = (float) xy[1];
        Locator.Pos pos = Locator.locateXY(data, x, y);
        float speed = loc.hasSpeed() ? loc.getSpeed() : 0f;

        // A pause left on by mistake must not cost the journey: movement above 7 mph
        // resumes by itself, whether the app is on screen or the phone is in a pocket.
        if (session.recorder.isPaused() && speed > AUTO_RESUME_MPS) {
            session.resume();
            updateNotification("Recording");
            Log.d(TAG, "auto-resumed at " + Math.round(speed * 2.2369f) + " mph");
        }
        // height, when the fix has one: kept for gradients later
        double ele = loc.hasAltitude() ? loc.getAltitude() : Double.NaN;
        session.update(x, y, speed, pos, System.currentTimeMillis(), ele);
        // Keep the screen's copy of the state current, once a second at most.
        long nowMs = System.currentTimeMillis();
        // The place names the stop dialog offers. They used to be worked out by the screen
        // at stop; now the recording lives here, nothing worked them out and the From and
        // To boxes came up empty. The start is named once, the end kept current.
        if (nowMs - lastPlaceMs > 15000L) {
            lastPlaceMs = nowMs;
            if (session.recorder.startPlace == null || session.recorder.startPlace.isEmpty()) {
                String sp = session.startPlaceName();
                if (sp != null && !sp.isEmpty()) session.recorder.startPlace = sp;
            }
            String ep = session.endPlaceName();
            if (ep != null && !ep.isEmpty()) session.recorder.endPlace = ep;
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
