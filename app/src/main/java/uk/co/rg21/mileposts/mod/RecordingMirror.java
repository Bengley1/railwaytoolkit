package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * What the screen knows about the recording, now that it is not in the same process.
 *
 * <p>The recorder used to be a singleton the activity could reach into. It is not any more:
 * {@link RecordingService} runs in its own process so that the map - which holds a quarter of
 * a gigabyte of imagery and is what the system kills - cannot take the recording down with it.
 * This is the screen's side of that divide: everything here is read from, or written to, a
 * small state record the service keeps up to date, and nothing here records anything.
 *
 * <p>Reading files is still direct. Both processes are the same app and the same user, so the
 * working copy and the finished file are in a directory both can see.
 */
public final class RecordingMirror {

    /** The shared record. Same name and file the service writes. */
    public static final String PREFS = "recording";

    private Context ctx;

    public RecordingMirror(Context c) {
        ctx = c;            // not the application context yet: this is built in the activity's
    }                       // constructor, before that exists

    /** The context to use, resolved the first time it is usable. */
    private Context app() {
        if (ctx == null) return null;
        try {
            Context a = ctx.getApplicationContext();
            if (a != null) ctx = a;
        } catch (Exception ignored) {
            // still constructing: the field is a plain Context until the activity exists
        }
        return ctx;
    }

    private SharedPreferences p() {
        return app().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * The state the service last published, read from its file.
     *
     * <p>Deliberately a file and not shared preferences: preferences are cached per process,
     * so the screen would read a snapshot from before the recording began and never see it
     * start.
     */
    private java.util.Properties state() {
        java.util.Properties pr = new java.util.Properties();
        Context c = app();
        if (c == null) return pr;
        java.io.File f = new java.io.File(c.getFilesDir(), GpxRecorder.STATE_FILE);
        if (!f.isFile()) return pr;
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            pr.load(in);
        } catch (Exception ignored) {
        }
        return pr;
    }

    private boolean flag(String key) {
        return "1".equals(state().getProperty(key, "0"));
    }

    private String text(String key) {
        return state().getProperty(key, "");
    }

    private long number(String key) {
        try {
            return Long.parseLong(state().getProperty(key, "0"));
        } catch (Exception e) {
            return 0L;
        }
    }

    public boolean isRecording() {
        return flag("recording");
    }

    public boolean isPaused() {
        return flag("paused");
    }

    public int pointCount() {
        return (int) number("points");
    }

    public long elapsedMs() {
        long start = number("startMs");
        if (start <= 0L) return 0L;
        long end = number("stopMs");
        return (end > start ? end : System.currentTimeMillis()) - start;
    }

    public float miles() {
        try {
            return Float.parseFloat(state().getProperty("miles", "0"));
        } catch (Exception e) {
            return 0f;
        }
    }

    public long startMs() {
        return number("startMs");
    }

    public String headcode() {
        return text("headcode");
    }

    public String loco1() {
        return text("loco1");
    }

    public String loco2() {
        return text("loco2");
    }

    public String startPlace() {
        return text("startPlace");
    }

    public String endPlace() {
        return text("endPlace");
    }

    /** True when the service has written a finished GPX and it has not been filed yet. */
    public boolean hasFinishedFile() {
        String path = text("finalGpxPath");
        return !path.isEmpty() && new java.io.File(path).isFile();
    }

    /** The stop the finished file answers, as sent with that stop; empty if none was. */
    public String finishedId() {
        return text("finalId");
    }

    public String finishedGpxPath() {
        return text("finalGpxPath");
    }

    public String finishedCsvPath() {
        return text("finalCsvPath");
    }

    public String finishedName() {
        return text("finalName");
    }

    public int finishedPoints() {
        return (int) number("finalPoints");
    }

    public float finishedMiles() {
        return (float) milesOf("finalMiles");
    }

    public long finishedStartedMs() {
        return number("finalStartedMs");
    }

    public long finishedEndedMs() {
        return number("finalEndedMs");
    }

    private double milesOf(String key) {
        try {
            return Double.parseDouble(state().getProperty(key, "0"));
        } catch (Exception e) {
            return 0d;
        }
    }

    /** Called by the screen once the finished file has been saved where it belongs. */
    public void clearFinished() {
        // Rewrite the state file without the finished-file keys, rather than editing
        // preferences the service cannot see and does not use.
        java.util.Properties pr = state();
        StringBuilder sb = new StringBuilder(512);
        for (String name : pr.stringPropertyNames()) {
            if (name.startsWith("final")) continue;
            sb.append(name).append('=').append(pr.getProperty(name, "")).append('\n');
        }
        GpxRecorder.writeStateFile(app(), sb.toString());
    }

    // ---- filing the finished file, which is the screen's job: it holds the folder grant --

    private String finishedGpxText() {
        String path = finishedGpxPath();
        if (path.isEmpty()) return null;
        try {
            return new String(java.nio.file.Files.readAllBytes(new java.io.File(path).toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Save the finished GPX into Downloads/Railway Toolkit. */
    public android.net.Uri saveFinishedToDownloads(String fileName) throws Exception {
        String gpx = finishedGpxText();
        if (gpx == null) throw new Exception("the finished recording is not ready");
        android.content.ContentValues v = new android.content.ContentValues();
        v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml");
        v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                android.os.Environment.DIRECTORY_DOWNLOADS + "/Railway Toolkit");
        android.net.Uri uri = app().getContentResolver().insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("could not create the file in Downloads");
        try (java.io.OutputStream out = app().getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new Exception("could not open " + uri);
            out.write(gpx.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return uri;
    }

    /** Save the finished GPX into a folder the user picked. */
    public android.net.Uri saveFinishedToFolder(android.net.Uri treeUri, String fileName)
            throws Exception {
        String gpx = finishedGpxText();
        if (gpx == null) throw new Exception("the finished recording is not ready");
        android.net.Uri created = null;
        Exception first = null;
        try {
            String treeDoc = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            android.net.Uri parent = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(treeUri, treeDoc);
            created = android.provider.DocumentsContract.createDocument(
                    app().getContentResolver(), parent, "application/gpx+xml", fileName);
        } catch (Exception e) {
            first = e;
        }
        if (created == null) {
            try {
                created = android.provider.DocumentsContract.createDocument(
                        app().getContentResolver(), treeUri, "application/gpx+xml", fileName);
            } catch (Exception e) {
                throw first != null ? first : e;
            }
        }
        if (created == null) throw new Exception("could not create the file in that folder");
        try (java.io.OutputStream out = app().getContentResolver().openOutputStream(created, "wt")) {
            if (out == null) throw new Exception("could not open " + created);
            out.write(gpx.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return created;
    }

    /** Save the finished CSV into a folder the user picked, from the copy in app storage. */
    public boolean saveFinishedCsvToFolder(android.net.Uri treeUri, String fileName)
            throws Exception {
        String path = finishedCsvPath();
        if (path.isEmpty()) return false;
        String text;
        try {
            text = new String(java.nio.file.Files.readAllBytes(new java.io.File(path).toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return false;
        }
        android.net.Uri created;
        try {
            String treeDoc = android.provider.DocumentsContract.getTreeDocumentId(treeUri);
            android.net.Uri parent = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(treeUri, treeDoc);
            created = android.provider.DocumentsContract.createDocument(
                    app().getContentResolver(), parent, "text/csv", fileName);
        } catch (Exception e) {
            created = android.provider.DocumentsContract.createDocument(
                    app().getContentResolver(), treeUri, "text/csv", fileName);
        }
        if (created == null) return false;
        try (java.io.OutputStream out = app().getContentResolver().openOutputStream(created, "wt")) {
            if (out == null) return false;
            out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return true;
    }

    /** Delete the finished files once they have been filed, and forget where they were. */
    public void clearFinishedFiles() {
        java.io.File g = new java.io.File(finishedGpxPath());
        java.io.File c = new java.io.File(finishedCsvPath());
        //noinspection ResultOfMethodCallIgnored
        g.delete();
        //noinspection ResultOfMethodCallIgnored
        c.delete();
        clearFinished();
    }

    /** Delete the working copy, once a recording is safely filed. */
    public void clearWorkingCopy() {
        java.io.File f = new java.io.File(app().getFilesDir(), GpxRecorder.WORK_FILE);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /**
     * Copy an interrupted recording into Downloads, if one was left behind.
     *
     * @return the name it was saved under, or null
     */
    public String recoverInterrupted() {
        return GpxRecorder.recoverToDownloads(app());
    }

    /**
     * Recover only copies left by an earlier run, while a recording is going: never the live
     * working copy, and nothing so new that a restarting recorder may be reading it back.
     */
    public String recoverLeftovers() {
        return GpxRecorder.recoverToDownloads(app(), false, 30L * 60L * 1000L);
    }

    /** When the recorder was last brought back after Android killed it, or 0. */
    public long restartedAtMs() {
        return number("restartedAtMs");
    }

    /** The last position time before that restart, or 0. */
    public long gapFromMs() {
        return number("gapFromMs");
    }

    /** How long ago the recorder last published its state, in ms (huge if never). */
    public long stateAgeMs() {
        Context c = app();
        if (c == null) return Long.MAX_VALUE;
        java.io.File f = new java.io.File(c.getFilesDir(), GpxRecorder.STATE_FILE);
        return f.isFile() ? System.currentTimeMillis() - f.lastModified() : Long.MAX_VALUE;
    }
}
