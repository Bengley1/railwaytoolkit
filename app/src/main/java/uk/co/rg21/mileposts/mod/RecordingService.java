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
    public static final String EXTRA_DATASET = "dataset";

    /** Movement above this resumes a paused recording (7 mph). */
    private static final float AUTO_RESUME_MPS = 3.13f;

    /** Holds whether a recording was running, so a restart after a kill can resume it. */
    static final String PREFS = "recording";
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
