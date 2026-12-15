package uk.co.rg21.mileposts.mod;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.Process;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The app's own log, kept for the last twelve hours like a dashcam.
 *
 * <p>Android's log is shared by every app on the phone and on a busy phone holds only
 * minutes: by the morning after the recording was killed on 14 December, nothing of that
 * evening was left in it, so there was no way to say what happened. This keeps the app's
 * own lines in files of its own.
 *
 * <p>Each process (the map, and the recorder in its own) reads its own lines back from
 * logcat - an app may always read its own - and writes them to one file per hour:
 * {@code 20261214-21-recorder.log}. Files last written more than twelve hours ago are
 * deleted as new hours begin, so there is always the latest twelve hours and never more.
 *
 * <p>Also written, because logcat cannot carry them: a crash, straight to the file before
 * the process dies; and at every start, why Android ended the app's earlier processes -
 * killed for memory, by the battery manager, a crash, the user - which is the question the
 * shared log could not answer.
 */
public final class LogKeeper {

    private static final String TAG = "LogKeeper";
    /** How long the log is kept. */
    static final long KEEP_MS = 12L * 60L * 60L * 1000L;
    /** A runaway hour is cut short rather than filling the phone. */
    private static final long MAX_HOUR_BYTES = 40L * 1024L * 1024L;

    private static File dir;
    private static String proc;
    private static FileOutputStream out;
    private static String outHour;
    private static long outBytes;
    private static boolean capped;

    private LogKeeper() {
    }

    /** Where the hourly files are: app storage on the shared card, readable over USB. */
    public static File dir(Context c) {
        File d = c.getExternalFilesDir("logs");
        if (d == null) d = new File(c.getFilesDir(), "logs");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    /** Start keeping this process's log. Called once per process, from {@link App}. */
    public static synchronized void start(Context c, String processName) {
        if (dir != null) return;
        dir = dir(c);
        proc = processName;
        prune();
        writeLine(stamp() + " ==== " + proc + " started, pid " + Process.myPid() + " - "
                + about(c));
        installCrashWriter();
        recordExitReasons(c);
        Thread t = new Thread(LogKeeper::pump, "log-keeper");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    /** Copy this process's logcat lines into the hourly files, for as long as it lives. */
    private static void pump() {
        while (true) {
            java.lang.Process p = null;
            try {
                // Everything this process logs, less the phone's JPEG decoder, which writes a
                // line for every map tile drawn: 14,000 lines in half a minute of panning,
                // enough to fill an hour's allowance in minutes and say nothing.
                p = Runtime.getRuntime().exec(new String[]{
                        "logcat", "-v", "threadtime", "--pid=" + Process.myPid(),
                        "*:V", "SkJpegCodec:S", "JpegXmCodec:S"});
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        p.getInputStream(), StandardCharsets.UTF_8), 16384)) {
                    String line;
                    while ((line = r.readLine()) != null) writeLine(line);
                }
            } catch (Exception e) {
                writeLine(stamp() + " ---- log reader stopped: " + e + "; restarting");
            } finally {
                if (p != null) p.destroy();
            }
            // logcat ended (it should not): wait a little and read again from now
            try {
                Thread.sleep(5000L);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    /** Append one line to this hour's file, starting a new file when the hour turns. */
    static synchronized void writeLine(String line) {
        if (dir == null) return;
        try {
            String hour = new SimpleDateFormat("yyyyMMdd-HH", Locale.UK).format(new Date());
            if (!hour.equals(outHour)) {
                if (out != null) out.close();
                File f = new File(dir, hour + "-" + proc + ".log");
                outBytes = f.length();
                out = new FileOutputStream(f, true);
                outHour = hour;
                capped = false;
                prune();
            }
            if (capped) return;
            if (outBytes > MAX_HOUR_BYTES) {
                capped = true;
                line = stamp() + " ---- over " + (MAX_HOUR_BYTES >> 20) + " MB this hour: the rest of the"
                        + " hour is not kept";
            }
            byte[] b = (line + "\n").getBytes(StandardCharsets.UTF_8);
            out.write(b);
            out.flush();          // a kill can come at any moment: nothing held back
            outBytes += b.length;
        } catch (Exception ignored) {
            // the log must never be the thing that breaks the app
        }
    }

    /** Delete files last written more than twelve hours ago. */
    private static void prune() {
        File[] files = dir == null ? null : dir.listFiles((d, n) -> n.endsWith(".log"));
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - KEEP_MS;
        for (File f : files) {
            if (f.lastModified() < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /** Write a crash's whole stack to the file before the process goes. */
    private static void installCrashWriter() {
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                writeLine(stamp() + " CRASH in " + proc + " thread \"" + thread.getName()
                        + "\":\n" + sw);
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, e);
        });
    }

    /**
     * Why Android ended this app's processes, for each end not yet written down.
     *
     * <p>Android keeps these for each app; here each one is written to the log once, in the
     * process that starts next, with the time it happened.
     */
    private static void recordExitReasons(Context c) {
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            List<ApplicationExitInfo> exits =
                    am.getHistoricalProcessExitReasons(c.getPackageName(), 0, 20);
            android.content.SharedPreferences sp =
                    c.getSharedPreferences("logkeeper-" + proc, Context.MODE_PRIVATE);
            long seen = sp.getLong("lastExitSeen", 0L);
            long newest = seen;
            ArrayList<ApplicationExitInfo> fresh = new ArrayList<>();
            for (ApplicationExitInfo x : exits) {
                if (x.getTimestamp() > seen) fresh.add(x);
                if (x.getTimestamp() > newest) newest = x.getTimestamp();
            }
            fresh.sort((a, b) -> Long.compare(a.getTimestamp(), b.getTimestamp()));
            SimpleDateFormat f = new SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.UK);
            for (ApplicationExitInfo x : fresh) {
                writeLine(stamp() + " EXIT " + x.getProcessName() + " (pid " + x.getPid()
                        + ") ended " + f.format(new Date(x.getTimestamp()))
                        + ": " + reasonName(x.getReason())
                        + (x.getDescription() == null ? "" : " - " + x.getDescription())
                        + "; status " + x.getStatus()
                        + ", importance " + x.getImportance()
                        + ", memory " + (x.getPss() / 1024) + " MB pss / "
                        + (x.getRss() / 1024) + " MB rss");
            }
            if (newest > seen) sp.edit().putLong("lastExitSeen", newest).apply();
        } catch (Exception e) {
            writeLine(stamp() + " exit reasons unavailable: " + e);
        }
    }

    static String reasonName(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_ANR: return "ANR (not responding)";
            case ApplicationExitInfo.REASON_CRASH: return "crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "native crash";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "dependency died";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE:
                return "killed for excessive resource use";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "exited itself";
            case ApplicationExitInfo.REASON_FREEZER: return "frozen by the system";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "failed to start";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "killed for low memory";
            case ApplicationExitInfo.REASON_OTHER: return "killed by the system (other)";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "permission changed";
            case ApplicationExitInfo.REASON_SIGNALED: return "killed by a signal";
            case ApplicationExitInfo.REASON_USER_REQUESTED:
                return "stopped by the user (swiped away or force-stopped)";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "user stopped";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "package state changed";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED: return "app updated";
            default: return "reason " + r;
        }
    }

    /** One line on the phone and its power state, so each start shows what it ran under. */
    private static String about(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(", Android ").append(Build.VERSION.RELEASE);
        try {
            long built = c.getPackageManager()
                    .getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
            sb.append(", app installed ")
              .append(new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.UK).format(new Date(built)));
        } catch (Exception ignored) {
        }
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                sb.append(", battery optimisation ")
                  .append(pm.isIgnoringBatteryOptimizations(c.getPackageName())
                          ? "off for this app" : "ON for this app");
                sb.append(", power saver ").append(pm.isPowerSaveMode() ? "on" : "off");
            }
        } catch (Exception ignored) {
        }
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && am.isBackgroundRestricted()) sb.append(", BACKGROUND RESTRICTED");
        } catch (Exception ignored) {
        }
        return sb.toString();
    }

    private static String stamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.UK).format(new Date());
    }

    // ------------------------------------------------------------------ saving a copy

    /**
     * Save the last twelve hours into Downloads/Railway Toolkit as one file, the map's and
     * the recorder's lines interleaved by time.
     *
     * @return the name saved as
     */
    public static String saveCopy(Context c) throws Exception {
        File[] files = dir(c).listFiles((d, n) -> n.endsWith(".log"));
        if (files == null || files.length == 0) throw new Exception("no log has been kept yet");
        Arrays.sort(files);             // by hour, then process
        String name = "RailwayToolkit-log-"
                + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.UK).format(new Date()) + ".txt";
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Railway Toolkit");
        Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("could not create the file in Downloads");
        try (OutputStream os = c.getContentResolver().openOutputStream(uri)) {
            if (os == null) throw new Exception("could not open the file in Downloads");
            int i = 0;
            while (i < files.length) {
                // all the files for one hour, merged by time
                String hour = files[i].getName().substring(0, 11);
                ArrayList<File> group = new ArrayList<>();
                while (i < files.length && files[i].getName().startsWith(hour)) {
                    group.add(files[i++]);
                }
                writeMerged(group, os);
            }
        }
        return name;
    }

    /**
     * One hourly file, read an entry at a time: a timed line and any untimed lines following it.
     * Kept streaming so a long log can be saved without holding all of it in memory.
     */
    private static final class HourFile {
        final BufferedReader r;
        final String label;
        String lastTime = "";
        String lookahead;
        long seq;

        HourFile(File f) throws Exception {
            String name = f.getName();
            label = name.substring(12, name.length() - 4);
            r = java.nio.file.Files.newBufferedReader(f.toPath(), StandardCharsets.UTF_8);
        }

        /** {sortKey, text}, or null at the end of the file. */
        String[] next() throws Exception {
            String key = null;
            StringBuilder text = null;
            while (true) {
                String line = lookahead != null ? lookahead : r.readLine();
                lookahead = null;
                if (line == null) break;
                boolean timed = line.length() > 18 && Character.isDigit(line.charAt(0))
                        && line.charAt(2) == '-' && line.charAt(5) == ' ';
                if (timed) {
                    if (key != null) {
                        lookahead = line;            // belongs to the next entry
                        break;
                    }
                    lastTime = line.substring(0, 18);
                    key = lastTime + String.format(Locale.UK, "%012d", seq++);
                    text = new StringBuilder("[").append(label).append("] ").append(line);
                } else {
                    if (key == null) {
                        key = lastTime + String.format(Locale.UK, "%012d", seq++);
                        text = new StringBuilder("[").append(label).append("] ").append(line);
                    } else {
                        text.append('\n').append(line);
                    }
                }
            }
            return key == null ? null : new String[]{key, text.toString()};
        }

        void close() {
            try {
                r.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Interleave one hour's files by their timestamps; untimed lines stay with the last entry
     * of the file they came from. Streamed: one entry from each file is held at a time, so the
     * size of the log does not matter to the memory it takes.
     */
    private static void writeMerged(List<File> group, OutputStream os) throws Exception {
        HourFile[] files = new HourFile[group.size()];
        String[][] cur = new String[files.length][];
        try {
            for (int i = 0; i < files.length; i++) {
                files[i] = new HourFile(group.get(i));
                cur[i] = files[i].next();
            }
            while (true) {
                int best = -1;
                for (int i = 0; i < files.length; i++) {
                    if (cur[i] != null && (best < 0
                            || cur[i][0].compareTo(cur[best][0]) < 0)) {
                        best = i;
                    }
                }
                if (best < 0) break;
                os.write((cur[best][1] + "\n").getBytes(StandardCharsets.UTF_8));
                cur[best] = files[best].next();
            }
        } finally {
            for (HourFile h : files) {
                if (h != null) h.close();
            }
        }
    }
}
