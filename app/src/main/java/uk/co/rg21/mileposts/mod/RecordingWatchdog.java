package uk.co.rg21.mileposts.mod;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

/**
 * Brings a recording back if the process is killed while it is running.
 *
 * <p>A foreground service is restartable by the system through {@code START_STICKY}, but that
 * is a request rather than a promise, and phones that manage memory aggressively - this one
 * certainly does - simply do not deliver it. A night's recording was lost that way: the
 * low-memory killer took the process at 00:51 and nothing brought it back, and the phone was
 * in a pocket so nobody noticed for an hour and a half.
 *
 * <p>So the recording re-arms its own alarm while it runs. Every few minutes the alarm fires
 * here, in whatever process is current - the app's if it survived, a fresh one if it did not.
 * If a recording should be running and is not, the service is started again and carries on
 * into a new session. The interrupted file stays where it is and is recovered separately, so
 * nothing is overwritten by the continuation.
 */
public final class RecordingWatchdog extends BroadcastReceiver {

    private static final String TAG = "RecDbg";
    /**
     * How often to look.
     *
     * <p>One minute, because at 125 mph five minutes is ten miles of railway. When the screen
     * is on, or the phone is charging, this is honoured closely. In Doze - which is where a
     * phone spends the night - Android coalesces these alarms to roughly one per nine minutes
     * per app, whatever is asked for, so the overnight case is bounded by that rather than by
     * this number. The alarm is a backstop; the real defence is that the process should not be
     * killed in the first place.
     */
    private static final long PERIOD_MS = 60 * 1000L;
    private static final int REQUEST = 4711;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        Log.d(TAG, "watchdog woke: " + action);

        boolean wanted = context.getSharedPreferences(RecordingService.PREFS, Context.MODE_PRIVATE)
                .getBoolean("recActive", false);
        if (!wanted) {
            Log.d(TAG, "watchdog: no recording wanted, standing down");
            cancel(context);
            return;
        }
        if (GpxSession.active() && GpxSession.get().recorder.isRecording()) {
            Log.d(TAG, "watchdog: recording alive, nothing to do");
            armIn(context, PERIOD_MS);
            return;
        }

        // The process is alive but not recording, or this is a fresh process after a kill:
        // ask the service to carry the same recording on, reading back what was on disk.
        Log.d(TAG, "watchdog: recording is missing - bringing it back");
        try {
            Intent start = new Intent(context, RecordingService.class)
                    .putExtra("action", RecordingService.ACTION_START)
                    .putExtra(RecordingService.EXTRA_REVIVE, true)
                    .putExtra(RecordingService.EXTRA_REVIVE_BY, "watchdog")
                    .putExtra(RecordingService.EXTRA_DATASET, datasetOf(context));
            context.startForegroundService(start);
        } catch (Exception e) {
            Log.w(TAG, "watchdog could not start the service: " + e);
        }
        armIn(context, PERIOD_MS);
    }

    /** The dataset the recording was started with, so a revived session loads the same one. */
    static String datasetOf(Context context) {
        return context.getSharedPreferences(RecordingService.PREFS, Context.MODE_PRIVATE)
                .getString("dataset", "linedata_gb.txt");
    }

    /** Start watching: called when a recording begins. */
    public static void arm(Context context) {
        armIn(context, PERIOD_MS);
        Log.d(TAG, "watchdog armed, every " + (PERIOD_MS / 60000) + " min");
    }

    private static void armIn(Context context, long delayMs) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long when = System.currentTimeMillis() + delayMs;
        PendingIntent pi = pending(context);
        // setAndAllowWhileIdle: inexact, but it fires in Doze, which is where a phone in a
        // pocket spends the night. Exact alarms would need a permission this app has no use
        // for - a few minutes of slop costs nothing here.
        try {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        } catch (Exception e) {
            Log.w(TAG, "watchdog could not arm: " + e);
        }
    }

    /** Stop watching: called when the recording is saved or discarded. */
    public static void cancel(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(pending(context));
        Log.d(TAG, "watchdog cancelled");
    }

    private static PendingIntent pending(Context context) {
        Intent i = new Intent(context, RecordingWatchdog.class)
                .setAction("uk.co.rg21.mileposts.mod.WATCHDOG");
        return PendingIntent.getBroadcast(context, REQUEST, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
