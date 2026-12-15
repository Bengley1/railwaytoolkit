package uk.co.rg21.mileposts.mod;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads the recordings the app has saved and totals them up.
 *
 * <p>Looks where the app writes: the folder chosen in Settings if there is one, otherwise
 * the Downloads folder. Nothing is cached between runs - the files are the record, and a
 * total derived from them cannot drift from them.
 */
public final class GpxLibrary {

    private static final String TAG = "StatsDbg";

    /** One saved recording, as far as the statistics are concerned. */
    public static final class Recording {
        public String name = "";
        public String headcode = "";
        public String loco1 = "";
        public String loco2 = "";
        public long startMs, endMs;
        public int points;
        public double km;
        /** Fastest average over a mile of track: stable, and what a limit is about. */
        public double maxSustainedMps;
        /** Fastest over ten seconds: the peak, before noise is averaged out. */
        public double maxPeakMps;
        public double movingSeconds;
        public long longestStopSeconds;
        public String longestStopName = "";
        public int stops;
        public final Set<String> stations = new HashSet<>();
        public final Set<String> junctions = new HashSet<>();
        /** Distance each listed locomotive drove: they change ends at a reversal. */
        public final java.util.Map<String, Double> locoKm = new java.util.LinkedHashMap<>();
        public final List<String> stationVisits = new ArrayList<>();
        public final List<String> junctionVisits = new ArrayList<>();
        public String file;
        /** Where the file lives, so it can be opened, rewritten or removed. */
        public String uri;
        /** The folder the file was listed in, so a rename writes it back there. Not cached. */
        public transient String parentUri;
        /** Size and modification time: together they say whether the file changed. */
        public long size, modified;

        public double hours() {
            return (endMs - startMs) / 3600000.0;
        }

        public double sustainedMph() {
            return maxSustainedMps * 2.2369363;
        }

        public double peakMph() {
            return maxPeakMps * 2.2369363;
        }
    }

    /** Everything the page shows, computed once from the list. */
    public static final class Totals {
        public int files;
        public int unreadable;
        public double km, hours, points;
        public double maxMph, maxPeakMph, maxAvgMph;
        public String maxMphName = "", maxPeakName = "", longestName = "", farthestName = "";

        public final Map<String, Integer> stationVisits = new LinkedHashMap<>();
        public final Map<String, Integer> junctionVisits = new LinkedHashMap<>();
        public final Map<String, Integer> locoCounts = new LinkedHashMap<>();
        public final Map<String, Double> kmByLoco = new LinkedHashMap<>();
        public final Map<String, Integer> runsByLoco = new LinkedHashMap<>();
        public final Map<String, Integer> headcodes = new LinkedHashMap<>();
        public final Map<String, Double> kmByMonth = new java.util.TreeMap<>();
        public final Map<String, Integer> routes = new LinkedHashMap<>();

        public int uniqueStations, uniqueJunctions, stops;
        public long longestStopSeconds;
        public String longestStopName = "";
        public String longestStopRecording = "";
        public long totalSeconds;
    }

    /** Where the scan looked, and what it found there - errors included. */
    public static final class Scan {
        public final List<Recording> recordings = new ArrayList<>();
        public String source = "";
        public String note = "";
        public int folders;
        public int listed;
        public int cached, parsed;
        public final List<String> unreadable = new ArrayList<>();
        /** Files the cache knows about that the folder did not list this time. */
        public final List<String> missing = new ArrayList<>();
    }

    private static java.util.Map<String, Recording> cache = new java.util.HashMap<>();

    /** The cached summary of a file, when its size and modification time still match. */
    private static Recording cached(String file, long size, long modified) {
        // A cache entry is not consumed by being used. Removing it here meant the second
        // look at the folder - the one that catches a provider's stale listing - found an
        // empty cache and parsed every file again, which is exactly what the cache exists to
        // avoid. Stale entries need no pruning here: the cache is reloaded for each scan and
        // saved from the files that scan actually found.
        return cache.get(Cache.key(file, size, modified));
    }

    private static java.util.Set<String> stationNames;

    /** Forget the names, for when the data they came from has been replaced. */
    static synchronized void forgetNames() {
        stationNames = null;
    }

    /**
     * Station names from the app's own data, so a stop recorded as "Crewe (1)" can be
     * recognised as a visit to Crewe rather than as an anonymous stop.
     */
    private static synchronized java.util.Set<String> stationNames() {
        if (stationNames != null) return stationNames;
        java.util.Set<String> names = new HashSet<>();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        appContext().getAssets().open("waypoints_gb.txt"), "ISO-8859-1"))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t");
                if (f.length < 6 || !"G01".equals(f[5])) continue;
                names.add(f[2].replaceAll("\\s*\\[[A-Z0-9]+\\]\\s*$", "").trim());
            }
        } catch (Exception e) {
            Log.d(TAG, "station names unavailable: " + e.getMessage());
        }
        stationNames = names;
        return names;
    }

    private static Context appCtx;
    private static Context appContext() { return appCtx; }

    private GpxLibrary() {
    }

    // ------------------------------------------------------------------ finding

    /** Every GPX the app has written, wherever Settings sends them. */
    public static Scan scan(Context ctx, SharedPreferences prefs) {
        appCtx = ctx.getApplicationContext();
        Scan s = new Scan();
        cache = Cache.load(ctx);
        String folder = prefs.getString("gpxFolderUri", "");
        String label = prefs.getString("gpxFolderName", "");
        if (folder != null && !folder.isEmpty()) {
            s.source = (label == null || label.isEmpty()) ? "chosen folder" : label;
            try {
                Uri tree = Uri.parse(folder);
                if (!DocumentsContract.isTreeUri(tree)) {
                    s.note = "The saved folder permission is no longer valid. "
                            + "Choose the folder again in Settings.";
                } else {
                    readTree(ctx, tree, s, 0);
                    // A cloud provider can answer the first query from a listing it has not
                    // refreshed yet, so ask again a moment later and take anything new. This
                    // is cheap: only names and sizes are fetched, and parsed files are cached.
                    Scan second = new Scan();
                    try {
                        Thread.sleep(600L);
                    } catch (InterruptedException ignored) {
                    }
                    readTree(ctx, tree, second, 0);
                    java.util.Set<String> have = new java.util.HashSet<>();
                    for (Recording r : s.recordings) have.add(r.file);
                    int added = 0;
                    for (Recording r : second.recordings) {
                        if (have.add(r.file)) {
                            s.recordings.add(r);
                            s.cached += 1;
                            added++;
                        }
                    }
                    s.listed = Math.max(s.listed, second.listed);
                    if (added > 0) {
                        Log.d(TAG, "second listing added " + added + " file(s)");
                    }
                }
            } catch (Exception e) {
                s.note = "Could not read that folder: " + e.getMessage();
                Log.d(TAG, "tree read failed: " + e);
            }
        } else {
            s.source = "Downloads/Railway Toolkit";
            readDownloads(ctx, s);
        }
        if (s.recordings.isEmpty() && s.note.isEmpty()) {
            s.note = "No .gpx files in " + s.source + " (" + s.folders
                    + " folder" + (s.folders == 1 ? "" : "s") + " searched).";
        }
        // Files the cache knows but the folder did not list: either deleted, or the provider
        // is still serving a stale listing. Saying so is better than showing a list that is
        // quietly out of date.
        java.util.Set<String> listed = new java.util.HashSet<>();
        for (Recording r : s.recordings) listed.add(r.file);
        for (Recording r : cache.values()) {
            if (r.file != null && !listed.contains(r.file) && s.missing.size() < 5) {
                s.missing.add(r.file);
            }
        }
        if (!s.missing.isEmpty() && s.note.isEmpty()) {
            s.note = "Some recordings known to the app are not in the folder any more. "
                    + "If one has just been renamed or replaced, the folder may not have "
                    + "caught up yet - pull to refresh it in the Drive app, then Refresh here.";
        }
        if (!s.unreadable.isEmpty()) {
            // do not keep a summary of a file that could not be read this time
            java.util.Set<String> bad = new java.util.HashSet<>(s.unreadable);
            s.recordings.removeIf(r -> bad.contains(r.file));
        }
        Cache.save(ctx, s.recordings);
        Log.d(TAG, "scan " + s.source + ": " + s.recordings.size() + " files ("
                + s.cached + " cached, " + s.parsed + " read), " + s.folders
                + " folders, note=" + s.note);
        return s;
    }

    /** Kept for callers that only want the list. */
    public static List<Recording> load(Context ctx, SharedPreferences prefs) {
        return scan(ctx, prefs).recordings;
    }

    /**
     * Read a chosen folder, and one level beneath it.
     *
     * <p>Providers answer a query on the tree document's id with that folder's children, so
     * that is what gets queried - not the tree URI itself, which some providers reject.
     * Subfolders are followed one deep: a user who files recordings by month should not find
     * the page empty.
     */
    private static void readTree(Context ctx, Uri tree, Scan s, int depth) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        String treeDoc = DocumentsContract.getTreeDocumentId(tree);
        s.folders++;
        readChildren(cr, tree, treeDoc, s, depth);
    }

    /** The children of one folder, and one level of folders inside it. */
    private static void readChildren(ContentResolver cr, Uri tree, String docId,
                                     Scan s, int depth) throws Exception {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        List<String> subfolders = new ArrayList<>();
        try (Cursor c = cr.query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null)) {
            if (c == null) {
                if (s.note.isEmpty()) {
                    s.note = "The provider returned nothing for " + s.source
                            + "; the folder may need choosing again in Settings.";
                }
                return;
            }
            Log.d(TAG, "tree " + s.source + ": " + c.getCount() + " children in " + docId);
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? 0 : c.getLong(3);
                long modified = c.isNull(4) ? 0 : c.getLong(4);
                if (name == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (depth < 2 && subfolders.size() < 20 && s.folders < 40) {
                        subfolders.add(id);
                    }
                    continue;
                }
                if (!name.toLowerCase(Locale.UK).endsWith(".gpx")) continue;
                s.listed++;
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                Recording hit = cached(name, size, modified);
                if (hit != null) {
                    // The cache holds the summary, not the address. A recording taken from
                    // it still needs one, or it cannot be opened, edited or deleted.
                    hit.file = name;
                    hit.uri = doc.toString();
                    hit.parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId).toString();
                    s.cached++;
                    s.recordings.add(hit);
                    continue;
                }
                Recording r = parse(cr, doc, name);
                if (r != null) {
                    r.file = name;
                    r.uri = doc.toString();
                    r.parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId).toString();
                    r.size = size;
                    r.modified = modified;
                    s.parsed++;
                    s.recordings.add(r);
                } else if (s.unreadable.size() < 5) {
                    s.unreadable.add(name);
                }
            }
        }
        for (String id : subfolders) {
            s.folders++;
            readChildren(cr, tree, id, s, depth + 1);
        }
    }

    private static void readDownloads(Context ctx, Scan s) {
        ContentResolver cr = ctx.getContentResolver();
        String[] projection = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED};
        String where = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND "
                + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
        String[] args = {"Download/Railway Toolkit%", "%.gpx"};
        try (Cursor c = cr.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection,
                where, args, MediaStore.MediaColumns.DISPLAY_NAME + " ASC")) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String name = c.getString(1);
                long size = c.isNull(2) ? 0 : c.getLong(2);
                long modified = c.isNull(3) ? 0 : c.getLong(3) * 1000L;
                Uri uri = android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                s.listed++;
                Recording hit = cached(name, size, modified);
                if (hit != null) {
                    hit.file = name;
                    hit.uri = uri.toString();
                    s.cached++;
                    s.recordings.add(hit);
                    continue;
                }
                Recording r = parse(cr, uri, name);
                if (r != null) {
                    r.file = name;
                    r.uri = uri.toString();
                    r.size = size;
                    r.modified = modified;
                    s.parsed++;
                    s.recordings.add(r);
                } else if (s.unreadable.size() < 5) {
                    s.unreadable.add(name);
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "downloads query failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ parsing

    private static Recording parse(ContentResolver cr, Uri uri, String name) {
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) return null;
            XmlPullParser p = Xml.newPullParser();
            p.setInput(in, "UTF-8");

            Recording r = new Recording();
            r.name = name;
            String lastClosed = "";
            final java.util.ArrayList<Double> lats = new java.util.ArrayList<>();
            final java.util.ArrayList<Double> lons = new java.util.ArrayList<>();
            final java.util.ArrayList<Long> whens = new java.util.ArrayList<>();
            long stopStart = 0L;
            boolean inStop = false;
            int trkptCount = 0;
            long firstWhen = 0, lastWhen = 0;

            int event = p.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = p.getName();
                    if ("trkpt".equals(tag)) {
                        double lat = num(p.getAttributeValue(null, "lat"));
                        double lon = num(p.getAttributeValue(null, "lon"));
                        long when = 0L;
                        double speed = -1;
                        // read the children of this point
                        while (p.next() != XmlPullParser.END_TAG || !"trkpt".equals(p.getName())) {
                            if (p.getEventType() == XmlPullParser.START_TAG) {
                                String child = p.getName();
                                if ("time".equals(child)) when = time(p.nextText());
                                else if ("speed".equals(child)) speed = num(p.nextText());
                            }
                            if (p.getEventType() == XmlPullParser.END_DOCUMENT) break;
                        }
                        trkptCount++;
                        if (when > 0) {
                            if (firstWhen == 0) firstWhen = when;
                            lastWhen = when;
                        }
                        // Only the positions are taken from the file. Speeds written by
                        // other recorders have proved unreliable - one recording claims
                        // 139 mph across ground the track covers at 118 - so speed is
                        // measured here from the track itself, over a window, with jumps
                        // rejected.
                        if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                            lats.add(lat);
                            lons.add(lon);
                            whens.add(when);
                        }
                    } else if ("wpt".equals(tag)) {
                        // a waypoint: name, description and our own kind
                        String wname = "", kind = "", desc = "";
                        while (p.next() != XmlPullParser.END_TAG || !"wpt".equals(p.getName())) {
                            if (p.getEventType() == XmlPullParser.START_TAG) {
                                String child = p.getName();
                                if ("name".equals(child)) wname = p.nextText();
                                else if ("desc".equals(child)) desc = p.nextText();
                                else if ("kind".equals(child)) kind = p.nextText();
                            }
                            if (p.getEventType() == XmlPullParser.END_DOCUMENT) break;
                        }
                        // A marker says how many times the place was passed; counting
                        // markers alone made every junction look like a single pass.
                        int times = 1;
                        java.util.regex.Matcher tm = java.util.regex.Pattern
                                .compile("passed (\\d+) times").matcher(desc);
                        if (tm.find()) {
                            try {
                                times = Integer.parseInt(tm.group(1));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        if ("stop".equals(kind)) {
                            r.stops++;
                            long a = timeIn(desc, false);
                            long d = timeIn(desc, true);
                            if (a > 0 && d > a) {
                                long secs = (d - a) / 1000L;
                                if (secs > r.longestStopSeconds) {
                                    r.longestStopSeconds = secs;
                                    r.longestStopName = wname;
                                }
                            }
                            // A stop at a station carries the station's name with a visit
                            // number; the station itself is otherwise only seen when passed.
                            String base = wname.replaceAll("\\s*\\(\\d+\\)$", "").trim();
                            if (stationNames().contains(base)) {
                                r.stations.add(base);
                                r.stationVisits.add(base);
                            }
                        } else if ("station".equals(kind) && !wname.isEmpty()) {
                            r.stations.add(wname);
                            for (int i = 0; i < times; i++) r.stationVisits.add(wname);
                        } else if ("junction".equals(kind) && !wname.isEmpty()) {
                            r.junctions.add(wname);
                            for (int i = 0; i < times; i++) r.junctionVisits.add(wname);
                        }
                    } else if ("name".equals(tag)) {
                        String text = p.nextText();
                        if (r.headcode.isEmpty() && r.name.isEmpty()) r.name = text;
                        else if (r.name.equals(name)) r.name = text;
                        lastClosed = text;
                    } else if ("headcode".equals(tag)) {
                        r.headcode = p.nextText().trim();
                    } else if ("loco1".equals(tag)) {
                        r.loco1 = cleanLoco(p.nextText());
                    } else if ("loco2".equals(tag)) {
                        r.loco2 = cleanLoco(p.nextText());
                    } else if ("started".equals(tag)) {
                        r.startMs = localTime(p.nextText());
                    } else if ("ended".equals(tag)) {
                        r.endMs = localTime(p.nextText());
                    }
                }
                event = p.next();
            }
            measure(r, lats, lons, whens);
            r.points = trkptCount;
            // Recordings saved before the metadata carried started/ended still count: the
            // track knows when it began and ended.
            if (r.headcode.isEmpty()) {
                // a file saved before the tag existed keeps it in the title:
                // "YYYYMMDD HHMM - Start to End - 3Q02, 3Q99 - locos"
                String[] parts = r.name.replace(".gpx", "").split(" - ");
                if (parts.length >= 4) r.headcode = parts[2].trim();
            }
            if (r.startMs == 0) r.startMs = firstWhen;
            if (r.endMs == 0) r.endMs = lastWhen;
            if (firstWhen > 0) {
                long a = Math.min(r.startMs, firstWhen);
                long b = Math.max(r.endMs, lastWhen);
                r.startMs = a;
                r.endMs = b;
            }
            if (r.startMs == 0 || r.endMs == 0 || trkptCount < 2) return null;
            return r;
        } catch (Exception e) {
            Log.d(TAG, "parse failed for " + name + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Distance, moving time and top speed, measured from the track.
     *
     * <p>Speed is taken over a five second window, which averages out the metre or two of
     * positional noise each fix carries, and a step of more than 400 m in one go is treated
     * as a bad fix rather than as a train doing 500 mph. The stored &lt;speed&gt; elements
     * are ignored on purpose: they cannot be trusted across recorders.
     */
    private static void measure(Recording r, java.util.List<Double> lats,
                                java.util.List<Double> lons, java.util.List<Long> whens) {
        int n = lats.size();
        if (n < 2) return;

        double[] step = new double[n];      // metres from the previous fix
        double[] gap = new double[n];       // seconds from the previous fix
        double km = 0, moving = 0;
        for (int i = 1; i < n; i++) {
            double d = metres(lats.get(i - 1), lons.get(i - 1), lats.get(i), lons.get(i));
            double dt = (whens.get(i) - whens.get(i - 1)) / 1000.0;
            if (dt <= 0 || dt > 300) continue;
            // A fix that jumps is not a train: reject on distance or on implied speed.
            if (d > 250 || d / dt > 90) continue;
            step[i] = d;
            gap[i] = dt;
            km += d / 1000.0;
            if (d / dt > 1.5) moving += dt;
        }
        r.km += km;
        r.movingSeconds += moving;

        r.maxPeakMps = Math.min(peakOver(step, gap, 10.0), 90.0);
        r.maxSustainedMps = Math.min(peakOverDistance(step, gap, 1609.0), 90.0);

        shareBetweenLocos(r, lats, lons, whens, step, gap);
    }

    /**
     * Split the distance between the locomotives listed for the recording.
     *
     * <p>The convention is that the first is driven out, and at each reversal - the train
     * comes to a stand and then heads back the other way - the other one takes over, and so
     * on alternately. A recording naming one locomotive therefore gives it the whole shift.
     */
    private static void shareBetweenLocos(Recording r, java.util.List<Double> lats,
                                          java.util.List<Double> lons,
                                          java.util.List<Long> whens,
                                          double[] step, double[] gap) {
        java.util.List<String> locos = new ArrayList<>();
        if (r.loco1 != null && !r.loco1.isEmpty()) locos.add(r.loco1);
        if (r.loco2 != null && !r.loco2.isEmpty()) locos.add(r.loco2);
        if (locos.isEmpty()) return;

        int n = lats.size();
        double[] cum = new double[n];
        for (int i = 1; i < n; i++) cum[i] = cum[i - 1] + step[i];

        java.util.List<Integer> reversals = merge(reversals(lats, lons, whens, step, gap), cum, whens);

        double[] perLoco = new double[locos.size()];
        int loco = 0;
        int from = 0;
        java.util.List<Integer> bounds = new ArrayList<>(reversals);
        bounds.add(n - 1);
        for (int rev : bounds) {
            int to = Math.min(rev, n - 1);
            double leg = cum[to] - cum[from];
            if (leg < 350) {
                // A few hundred metres between changes of direction is shunting, not a leg
                // of the journey: it belongs to the locomotive that brought the train in,
                // and does not use up a change of ends.
                perLoco[0] += leg;
            } else {
                perLoco[loco] += leg;
                loco = (loco + 1) % locos.size();
            }
            from = to;
        }

        for (int i = 0; i < locos.size(); i++) {
            Double had = r.locoKm.get(locos.get(i));
            r.locoKm.put(locos.get(i), (had == null ? 0 : had) + perLoco[i] / 1000.0);
        }
    }

    /**
     * Where the train turned round: a stand of some seconds, with the track leaving it in
     * the opposite direction to the way it arrived.
     */
    private static java.util.List<Integer> reversals(java.util.List<Double> lats,
                                                     java.util.List<Double> lons,
                                                     java.util.List<Long> whens,
                                                     double[] step, double[] gap) {
        java.util.List<Integer> out = new ArrayList<>();
        int n = lats.size();
        int i = 1;
        while (i < n) {
            boolean slow = gap[i] > 0 && step[i] / gap[i] < 1.0;
            if (!slow) { i++; continue; }

            int j = i;
            double standSeconds = 0;
            while (j < n && gap[j] > 0 && step[j] / gap[j] < 1.5) {
                standSeconds += gap[j];
                j++;
            }
            if (standSeconds >= 15 && i >= 3 && j < n - 3) {
                double before = bearing(lats, lons, Math.max(0, i - 8), i - 1);
                double after = bearing(lats, lons, j, Math.min(n - 1, j + 8));
                double turn = Math.abs(((after - before + 540) % 360) - 180);
                if (turn > 120) out.add(j);
            }
            i = Math.max(i + 1, j);
        }
        return out;
    }

    /**
     * Treat a run of reversals as the one handover it was.
     *
     * <p>Changing ends is not one movement: at a depot the train may be drawn forward, set
     * back, drawn forward again within a few hundred metres. Counting each of those turned a
     * single change of locomotive into four, which flipped the pairing back to where it
     * started and credited the second locomotive with almost nothing. Reversals within two
     * miles and a quarter of an hour of each other are one event, and the handover is
     * complete at the last of them.
     */
    private static java.util.List<Integer> merge(java.util.List<Integer> reversals,
                                                 double[] cum, java.util.List<Long> whens) {
        java.util.List<Integer> out = new ArrayList<>();
        for (int idx : reversals) {
            if (!out.isEmpty()) {
                int prev = out.get(out.size() - 1);
                // whens are milliseconds: a quarter of an hour, not nine tenths of a second
                boolean near = cum[idx] - cum[prev] < 3200
                        && (whens.get(idx) - whens.get(prev)) < 15L * 60L * 1000L;
                if (near) {
                    out.set(out.size() - 1, idx);
                    continue;
                }
            }
            out.add(idx);
        }
        return out;
    }

    /** Compass bearing of the track between two indices, in degrees. */
    private static double bearing(java.util.List<Double> lats, java.util.List<Double> lons,
                                  int from, int to) {
        double lat1 = lats.get(from), lon1 = lons.get(from);
        double lat2 = lats.get(to), lon2 = lons.get(to);
        double dy = lat2 - lat1;
        double dx = (lon2 - lon1) * Math.cos(Math.toRadians((lat1 + lat2) / 2));
        double deg = Math.toDegrees(Math.atan2(dx, dy));
        return (deg + 360) % 360;
    }

    /** Fastest average speed over a window of this many seconds. */
    private static double peakOver(double[] step, double[] gap, double seconds) {
        int n = step.length;
        double best = 0;
        for (int i = 0; i < n; i++) {
            double d = 0, dt = 0;
            for (int k = i; k > 0 && dt < seconds && gap[k] > 0; k--) {
                d += step[k];
                dt += gap[k];
            }
            for (int k = i + 1; k < n && dt < seconds && gap[k] > 0; k++) {
                d += step[k];
                dt += gap[k];
            }
            if (dt < seconds * 0.8) continue;
            best = Math.max(best, d / dt);
        }
        return best;
    }

    /**
     * Fastest average speed over at least this much track.
     *
     * <p>This is the figure a speed limit is really about, and it is the one that survives
     * position noise: a five second window read 130 mph on a recording whose mile-long
     * average was 126, the difference being nothing but a metre or two of scatter per fix.
     */
    private static double peakOverDistance(double[] step, double[] gap, double distance) {
        int n = step.length;
        double best = 0;
        for (int i = 0; i < n; i++) {
            double d = 0, dt = 0;
            for (int k = i; k > 0 && d < distance && gap[k] > 0; k--) {
                d += step[k];
                dt += gap[k];
            }
            for (int k = i + 1; k < n && d < distance && gap[k] > 0; k++) {
                d += step[k];
                dt += gap[k];
            }
            if (d < distance || dt <= 0) continue;
            best = Math.max(best, d / dt);
        }
        return best;
    }

    /**
     * The vehicle's number, without whatever was written after it.
     *
     * <p>A recording may be titled "43303 (missed Carnforth to Carnforth)" - the note
     * describes the run, not the locomotive, and has no place in a list of numbers.
     */
    static String cleanLoco(String s) {
        if (s == null) return "";
        int cut = s.indexOf('(');
        if (cut > 0) s = s.substring(0, cut);
        return s.trim();
    }

    private static double num(String s) {
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    private static long time(String s) {
        try {
            s = s.trim();
            String pattern = s.contains(".") ? "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'" : "yyyy-MM-dd'T'HH:mm:ss'Z'";
            SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.UK);
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            return f.parse(s).getTime();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static long localTime(String s) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.UK);
            return f.parse(s.trim()).getTime();
        } catch (Exception e) {
            return 0L;
        }
    }

    /** First date and time in a description, or the departure when asked for. */
    private static long timeIn(String desc, boolean depart) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d\\d/\\d\\d/\\d{4} \\d\\d:\\d\\d)").matcher(desc == null ? "" : desc);
        java.util.List<String> found = new ArrayList<>();
        while (m.find()) found.add(m.group(1));
        if (found.isEmpty()) return 0L;
        return localTime(found.get(depart && found.size() > 1 ? 1 : 0));
    }

    // ------------------------------------------------------------------ cache

    /**
     * What each recording came to, kept between runs.
     *
     * <p>A GPX is a megabyte of text and there are hundreds of them, so reading them all to
     * add one new recording is wasteful. The summary of each file is stored against its size
     * and modification time; on the next run only the files whose stamp has changed, and the
     * files that were not there before, are read.
     */
    static final class Cache {
        static final String FILE = "stats_cache4.txt";

        static java.util.Map<String, Recording> load(Context ctx) {
            java.util.Map<String, Recording> out = new java.util.HashMap<>();
            File f = new File(ctx.getFilesDir(), FILE);
            if (!f.exists()) return out;
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Recording rec = parseLine(line);
                    if (rec != null) out.put(key(rec.file, rec.size, rec.modified), rec);
                }
            } catch (Exception e) {
                Log.d(TAG, "cache unreadable: " + e.getMessage());
            }
            return out;
        }

        static void save(Context ctx, java.util.Collection<Recording> recordings) {
            StringBuilder sb = new StringBuilder();
            for (Recording r : recordings) sb.append(line(r)).append('\n');
            try (java.io.Writer w = new java.io.OutputStreamWriter(
                    new java.io.FileOutputStream(new File(ctx.getFilesDir(), FILE)), "UTF-8")) {
                w.write(sb.toString());
            } catch (Exception e) {
                Log.d(TAG, "cache not saved: " + e.getMessage());
            }
        }

        static String key(String file, long size, long modified) {
            return file + "|" + size + "|" + modified;
        }

        private static String tab(String s) {
            return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ');
        }

        private static String line(Recording r) {
            StringBuilder sb = new StringBuilder();
            sb.append(tab(r.file)).append('\t').append(r.size).append('\t')
              .append(r.modified).append('\t').append(tab(r.name)).append('\t')
              .append(tab(r.headcode)).append('\t').append(tab(r.loco1)).append('\t')
              .append(tab(r.loco2)).append('\t').append(r.startMs).append('\t')
              .append(r.endMs).append('\t').append(r.points).append('\t')
              .append(String.format(java.util.Locale.UK, "%.4f", r.km)).append('\t')
              .append(String.format(java.util.Locale.UK, "%.4f", r.maxSustainedMps)).append('\t')
              .append(String.format(java.util.Locale.UK, "%.4f", r.maxPeakMps)).append('\t')
              .append(String.format(java.util.Locale.UK, "%.1f", r.movingSeconds)).append('\t')
              .append(r.stops).append('\t').append(r.longestStopSeconds).append('\t')
              .append(tab(r.longestStopName)).append('\t')
              .append(counts(r.stationVisits)).append('\t')
              .append(counts(r.junctionVisits)).append('\t')
              .append(locoDistances(r.locoKm));
            return sb.toString();
        }

        private static String locoDistances(java.util.Map<String, Double> km) {
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, Double> e : km.entrySet()) {
                if (sb.length() > 0) sb.append(';');
                sb.append(e.getKey().replace(';', ',')).append('=')
                  .append(String.format(java.util.Locale.UK, "%.4f", e.getValue()));
            }
            return sb.toString();
        }

        private static void readLocoDistances(String text, java.util.Map<String, Double> out) {
            if (text == null || text.isEmpty()) return;
            for (String part : text.split(";")) {
                int eq = part.lastIndexOf('=');
                if (eq <= 0) continue;
                try {
                    out.put(cleanLoco(part.substring(0, eq)),
                            Double.parseDouble(part.substring(eq + 1)));
                } catch (NumberFormatException ignored) {
                }
            }
        }

        private static String counts(java.util.List<String> visits) {
            java.util.Map<String, Integer> m = new java.util.LinkedHashMap<>();
            for (String v : visits) {
                Integer n = m.get(v);
                m.put(v, n == null ? 1 : n + 1);
            }
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, Integer> e : m.entrySet()) {
                if (sb.length() > 0) sb.append(';');
                sb.append(e.getKey().replace(';', ',')).append('=').append(e.getValue());
            }
            return sb.toString();
        }

        private static void expand(String text, java.util.List<String> out) {
            if (text == null || text.isEmpty()) return;
            for (String part : text.split(";")) {
                if (part.isEmpty()) continue;
                int eq = part.lastIndexOf('=');
                if (eq <= 0) continue;
                int n;
                try {
                    n = Integer.parseInt(part.substring(eq + 1));
                } catch (NumberFormatException e) {
                    continue;
                }
                String name = part.substring(0, eq);
                for (int i = 0; i < n; i++) out.add(name);
            }
        }

        private static Recording parseLine(String line) {
            String[] f = line.split("\t", -1);
            if (f.length < 18) return null;
            try {
                Recording r = new Recording();
                r.file = f[0];
                r.size = Long.parseLong(f[1]);
                r.modified = Long.parseLong(f[2]);
                r.name = f[3];
                r.headcode = f[4];
                r.loco1 = cleanLoco(f[5]);
                r.loco2 = cleanLoco(f[6]);
                r.startMs = Long.parseLong(f[7]);
                r.endMs = Long.parseLong(f[8]);
                r.points = Integer.parseInt(f[9]);
                r.km = Double.parseDouble(f[10]);
                r.maxSustainedMps = Double.parseDouble(f[11]);
                r.maxPeakMps = Double.parseDouble(f[12]);
                r.movingSeconds = Double.parseDouble(f[13]);
                r.stops = Integer.parseInt(f[14]);
                r.longestStopSeconds = Long.parseLong(f[15]);
                r.longestStopName = f[16];
                expand(f[17], r.stationVisits);
                expand(f[18], r.junctionVisits);
                if (f.length > 19) readLocoDistances(f[19], r.locoKm);
                for (String s : r.stationVisits) r.stations.add(s);
                for (String j : r.junctionVisits) r.junctions.add(j);
                return r;
            } catch (Exception e) {
                return null;
            }
        }
    }

    static double metres(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * 6371000 * Math.asin(Math.min(1, Math.sqrt(a)));
    }


    // ------------------------------------------------------------------ editing

    private static byte[] read(Context ctx, String uri) throws Exception {
        try (java.io.InputStream in = ctx.getContentResolver().openInputStream(Uri.parse(uri))) {
            if (in == null) throw new Exception("could not open the file");
            return in.readAllBytes();
        }
    }

    /** Remove a recording from the folder it lives in. */
    public static boolean delete(Context ctx, Recording r) {
        if (r.uri == null) return false;
        try {
            Uri uri = Uri.parse(r.uri);
            boolean ok;
            if (DocumentsContract.isDocumentUri(ctx, uri)) {
                ok = DocumentsContract.deleteDocument(ctx.getContentResolver(), uri);
            } else {
                ok = ctx.getContentResolver().delete(uri, null, null) > 0;
            }
            Log.d(TAG, "delete " + r.file + ": " + ok);
            return ok;
        } catch (Exception e) {
            Log.d(TAG, "delete failed for " + r.file + ": " + e);
            return false;
        }
    }

    /**
     * Change what a recording says about itself, everywhere it says it.
     *
     * <p>The details live in three places, and an edit has to reach all of them or the next
     * read brings the old ones back: the file name (which the list and the statistics read
     * the route from), the GPX metadata (headcode, traction, places, and both name tags),
     * and the CSV written beside it (its header lines, and its name). Only the metadata is
     * touched; the track and the marks are left exactly as they were.
     *
     * <p>If the name changes, the new file is written in the same folder the old one was
     * listed in, and the old one is only removed once the new one is safely written.
     */
    public static boolean retitle(Context ctx, SharedPreferences prefs, Recording r,
                                  String start, String end, String headcode,
                                  String loco1, String loco2) throws Exception {
        if (r.uri == null) throw new Exception("no file address");
        start = start == null ? "" : start.trim();
        end = end == null ? "" : end.trim();
        headcode = headcode == null ? "" : headcode.trim();
        loco1 = loco1 == null ? "" : loco1.trim();
        loco2 = loco2 == null ? "" : loco2.trim();

        String text = new String(read(ctx, r.uri), java.nio.charset.StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(text);

        String when = new java.text.SimpleDateFormat("yyyyMMdd HHmm", Locale.UK)
                .format(new java.util.Date(r.startMs));
        // the date and time are the one part of the name an edit does not change: keep them
        // from the existing name when it has them, rather than trust a start time that a
        // file from another recorder may not carry
        String oldName = r.file != null && r.file.endsWith(".gpx")
                ? r.file.substring(0, r.file.length() - 4) : (r.file == null ? "" : r.file);
        if (oldName.matches("^\\d{8} \\d{4}( - .*)?$")) when = oldName.substring(0, 13);
        String locos = loco1;
        if (!loco2.isEmpty()) locos = locos.isEmpty() ? loco2 : locos + " + " + loco2;
        StringBuilder title = new StringBuilder();
        title.append(when).append(" - ").append(start).append(" to ").append(end);
        if (!headcode.isEmpty()) title.append(" - ").append(headcode);
        if (!locos.isEmpty()) title.append(" - ").append(locos);
        String base = safeName(title.toString());

        // both names: the file's own and the track's
        replaceGroup(sb, "(<metadata>\\s*<name>)[^<]*(</name>)", esc(base));
        replaceGroup(sb, "(<trk>\\s*<name>)[^<]*(</name>)", esc(base));
        setMeta(sb, "headcode", headcode);
        setMeta(sb, "loco1", loco1);
        setMeta(sb, "loco2", loco2);
        setMeta(sb, "startPlace", start);
        setMeta(sb, "endPlace", end);

        byte[] out = sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String target = base + ".gpx";
        boolean renamed = !target.equals(r.file);

        if (renamed) {
            if (existsBeside(ctx, r, target)) {
                throw new Exception("a recording called \"" + base + "\" is already in the folder");
            }
            String fresh = writeNew(ctx, prefs, r.parentUri, target, out);
            if (fresh == null) throw new Exception("could not write " + target);
            if (!delete(ctx, r)) {
                // Two copies would count the journey twice in the statistics: say so.
                throw new Exception("saved as \"" + base + "\", but the old file could not be"
                        + " removed - delete \"" + r.file + "\" from the folder");
            }
            Log.d(TAG, "retitled " + r.file + " -> " + target);
        } else {
            try (java.io.OutputStream os =
                         ctx.getContentResolver().openOutputStream(Uri.parse(r.uri), "wt")) {
                if (os == null) throw new Exception("could not open the file for writing");
                os.write(out);
            }
            Log.d(TAG, "retitled in place: " + r.file);
        }
        // the CSV beside it: its header says the same things, under the same name
        if (!oldName.isEmpty()) {
            updateCsv(ctx, prefs, oldName, base, start, end, headcode, loco1, loco2);
        }
        return renamed;
    }

    /** Replace the text between the two groups of the first match. */
    private static void replaceGroup(StringBuilder sb, String regex, String with) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(sb);
        if (m.find()) sb.replace(m.end(1), m.start(2), with);
    }

    /**
     * Set one of our metadata values, adding it when the file does not have it - a file
     * from another recorder, or from before a field existed, would otherwise keep the old
     * value however often it was edited.
     */
    private static void setMeta(StringBuilder sb, String tag, String value) {
        String open = "<rg21:" + tag + ">", close = "</rg21:" + tag + ">";
        String el = open + esc(value) + close;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile(java.util.regex.Pattern.quote(open) + "[^<]*"
                        + java.util.regex.Pattern.quote(close)).matcher(sb);
        if (m.find()) {
            sb.replace(m.start(), m.end(), el);
            return;
        }
        int metaEnd = sb.indexOf("</metadata>");
        if (metaEnd < 0) {
            // no metadata at all: add a block straight after the opening gpx tag
            int gpx = sb.indexOf("<gpx");
            int gt = gpx < 0 ? -1 : sb.indexOf(">", gpx);
            if (gt < 0) return;
            sb.insert(gt + 1, "\n  <metadata>\n  </metadata>");
            metaEnd = sb.indexOf("</metadata>");
        }
        int extEnd = sb.lastIndexOf("</extensions>", metaEnd);
        int metaStart = sb.lastIndexOf("<metadata", metaEnd);
        if (extEnd > metaStart && extEnd >= 0) {
            sb.insert(extEnd, "  " + el + "\n    ");
        } else {
            sb.insert(metaEnd, "  <extensions>\n      " + el + "\n    </extensions>\n  ");
        }
        // our prefix has to be declared for the file to stay valid XML
        int gpx = sb.indexOf("<gpx");
        int gt = gpx < 0 ? -1 : sb.indexOf(">", gpx);
        if (gt > 0 && sb.substring(gpx, gt).indexOf("xmlns:rg21") < 0) {
            sb.insert(gt, " xmlns:rg21=\"https://rg21.co.uk/gpx/1\"");
        }
    }

    private static String esc(String s) {
        return (s == null ? "" : s).replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** True when the folder the recording is in already holds a file of that name. */
    private static boolean existsBeside(Context ctx, Recording r, String name) {
        if (r.parentUri == null) return false;
        try {
            Uri parent = Uri.parse(r.parentUri);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent,
                    DocumentsContract.getDocumentId(parent));
            try (Cursor c = ctx.getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null)) {
                if (c == null) return false;
                while (c.moveToNext()) {
                    if (name.equalsIgnoreCase(c.getString(0))) return true;
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "could not list beside " + r.file + ": " + e);
        }
        return false;
    }

    private static String csvField(String s) {
        if (s == null) return "";
        return s.contains(",") || s.contains("\"") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }

    /** The CSV's header with the edited details put in; the journey lines are untouched. */
    private static byte[] editCsv(byte[] in, String base, String start, String end,
                                  String headcode, String loco1, String loco2) {
        String text = new String(in, java.nio.charset.StandardCharsets.UTF_8);
        String[] lines = text.split("\n", -1);
        java.util.Map<String, String> set = new java.util.LinkedHashMap<>();
        set.put("Recording", base);
        set.put("Headcode", headcode);
        set.put("Locomotive 1", loco1);
        set.put("Locomotive 2", loco2);
        set.put("Start location", start);
        set.put("End location", end);
        StringBuilder out = new StringBuilder(text.length() + 64);
        // One table now: the metadata rows are the first rows of it. Those are the rows whose
        // first field is one of the keys; the ELR and mark rows after them are left alone.
        // A file in the old layout keeps its old layout when edited.
        boolean table = lines.length > 0 && lines[0].startsWith("Type,Name,");
        String pad = "";
        if (table) for (int i = 0; i < 9; i++) pad += ',';   // the empty columns after the value
        boolean header = true;
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            if (l.trim().isEmpty() || l.startsWith("ELR,") || l.startsWith("stop,")
                    || l.startsWith("station,") || l.startsWith("junction,")) {
                header = false;                           // the data rows have begun
            }
            if (header) {
                int comma = l.indexOf(',');
                String key = comma > 0 ? l.substring(0, comma) : l;
                if (set.containsKey(key)) l = key + "," + csvField(set.get(key)) + pad;
            }
            out.append(l);
            if (i < lines.length - 1) out.append('\n');
        }
        return out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Bring the recording's CSV into line with an edit: its header rewritten, and its name
     * changed to match when the recording's changed. Looks in app storage and in the
     * chosen CSV folder.
     */
    private static void updateCsv(Context ctx, SharedPreferences prefs, String fromBase,
                                  String toBase, String start, String end, String headcode,
                                  String loco1, String loco2) {
        File dir = ctx.getFilesDir();
        File old = new File(dir, fromBase + ".csv");
        if (old.exists()) {
            try {
                byte[] edited = editCsv(java.nio.file.Files.readAllBytes(old.toPath()),
                        toBase, start, end, headcode, loco1, loco2);
                File dest = new File(dir, toBase + ".csv");
                java.nio.file.Files.write(dest.toPath(), edited);
                if (!dest.equals(old) && !old.delete()) {
                    Log.w(TAG, "could not remove " + old.getName());
                }
            } catch (Exception e) {
                Log.w(TAG, "could not edit " + old.getName() + ": " + e);
            }
        }
        try {
            String tree = prefs.getString("csvFolderUri", "");
            if (tree == null || tree.isEmpty()) return;
            Uri treeUri = Uri.parse(tree);
            String treeDoc = DocumentsContract.getTreeDocumentId(treeUri);
            ContentResolver cr = ctx.getContentResolver();
            Uri oldDoc = null;
            try (Cursor c = cr.query(
                    DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDoc),
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null)) {
                if (c != null) {
                    while (c.moveToNext()) {
                        String n = c.getString(1);
                        if (n != null && n.equalsIgnoreCase(fromBase + ".csv")) {
                            oldDoc = DocumentsContract.buildDocumentUriUsingTree(
                                    treeUri, c.getString(0));
                            break;
                        }
                    }
                }
            }
            if (oldDoc == null) {
                Log.d(TAG, "no csv called " + fromBase + ".csv to update");
                return;
            }
            byte[] bytes;
            try (InputStream in = cr.openInputStream(oldDoc)) {
                if (in == null) return;
                bytes = in.readAllBytes();
            }
            byte[] edited = editCsv(bytes, toBase, start, end, headcode, loco1, loco2);
            if (fromBase.equals(toBase)) {
                try (java.io.OutputStream os = cr.openOutputStream(oldDoc, "wt")) {
                    if (os != null) os.write(edited);
                }
                Log.d(TAG, "csv updated in place: " + toBase);
                return;
            }
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDoc);
            Uri created = DocumentsContract.createDocument(cr, parent, "text/csv", toBase + ".csv");
            if (created == null) return;
            try (java.io.OutputStream os = cr.openOutputStream(created)) {
                if (os == null) return;
                os.write(edited);
            }
            try {
                DocumentsContract.deleteDocument(cr, oldDoc);
            } catch (Exception e) {
                Log.w(TAG, "csv renamed but the old one stayed: " + e);
            }
            Log.d(TAG, "csv " + fromBase + " -> " + toBase);
        } catch (Exception e) {
            Log.w(TAG, "could not update the csv: " + e);
        }
    }

    static String safeName(String s) {
        return s.replaceAll("[\\\\/:*?\"<>|]", "-").replaceAll("\\s+", " ").trim();
    }

    /**
     * Create a file in the folder the recording was listed in, or failing that the top of
     * the chosen folder: a recording filed in a subfolder must not move out of it when it
     * is renamed.
     */
    private static String writeNew(Context ctx, SharedPreferences prefs, String parentUri,
                                   String name, byte[] data) {
        try {
            String tree = prefs.getString("gpxFolderUri", "");
            if (tree != null && !tree.isEmpty()) {
                Uri treeUri = Uri.parse(tree);
                String treeDoc = DocumentsContract.getTreeDocumentId(treeUri);
                Uri parent = parentUri != null ? Uri.parse(parentUri)
                        : DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDoc);
                Uri created = DocumentsContract.createDocument(
                        ctx.getContentResolver(), parent, "application/gpx+xml", name);
                if (created == null) return null;
                try (java.io.OutputStream os =
                             ctx.getContentResolver().openOutputStream(created)) {
                    if (os == null) return null;
                    os.write(data);
                }
                return created.toString();
            }
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Railway Toolkit");
            Uri created = ctx.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (created == null) return null;
            try (java.io.OutputStream os = ctx.getContentResolver().openOutputStream(created)) {
                if (os == null) return null;
                os.write(data);
            }
            return created.toString();
        } catch (Exception e) {
            Log.d(TAG, "could not create " + name + ": " + e);
            return null;
        }
    }

    // ------------------------------------------------------------------ totals

    public static Totals total(List<Recording> list) {
        Totals t = new Totals();
        t.files = list.size();
        Map<String, Integer> stations = new HashMap<>();
        Map<String, Integer> junctions = new HashMap<>();
        Map<String, Integer> locos = new HashMap<>();
        Map<String, Integer> headcodes = new HashMap<>();
        Map<String, Integer> routes = new HashMap<>();
        Set<String> uniqueStations = new HashSet<>();
        Set<String> uniqueJunctions = new HashSet<>();

        Date d = new Date();
        // yyyy-MM sorts as a calendar; "Nov 26" sorts alphabetically, which put
        // April before December and made the bars meaningless
        SimpleDateFormat month = new SimpleDateFormat("yyyy-MM", Locale.UK);

        for (Recording r : list) {
            t.km += r.km;
            t.hours += r.hours();
            t.points += r.points;
            t.stops += r.stops;
            t.totalSeconds += (r.endMs - r.startMs) / 1000L;

            if (r.movingSeconds > 60) {
                double avg = r.km / (r.movingSeconds / 3600.0) * 0.621371;
                if (avg > t.maxAvgMph) {
                    t.maxAvgMph = avg;
                    t.farthestName = r.name;
                }
            }
            if (r.maxSustainedMps > 0 && r.sustainedMph() > t.maxMph) {
                t.maxMph = r.sustainedMph();
                t.maxMphName = r.name;
            }
            if (r.maxPeakMps > 0 && r.peakMph() > t.maxPeakMph) {
                t.maxPeakMph = r.peakMph();
                t.maxPeakName = r.name;
            }
            if (r.hours() > 0 && (t.longestName.isEmpty()
                    || r.hours() > 0 && (r.endMs - r.startMs) > 0)) {
                // keep the longest by duration
                if (t.longestName.isEmpty() || r.hours() * 3600 > t.totalSeconds && false) {
                    t.longestName = r.name;
                }
            }
            if (r.longestStopSeconds > t.longestStopSeconds) {
                t.longestStopSeconds = r.longestStopSeconds;
                t.longestStopName = r.longestStopName;
                t.longestStopRecording = r.name;
            }

            for (String s : r.stationVisits) {
                uniqueStations.add(s);
                Integer n = stations.get(s);
                stations.put(s, n == null ? 1 : n + 1);
            }
            for (String j : r.junctionVisits) {
                uniqueJunctions.add(j);
                Integer n = junctions.get(j);
                junctions.put(j, n == null ? 1 : n + 1);
            }
            for (Map.Entry<String, Double> le : r.locoKm.entrySet()) {
                Double had = t.kmByLoco.get(le.getKey());
                t.kmByLoco.put(le.getKey(), (had == null ? 0 : had) + le.getValue());
                Integer runs = t.runsByLoco.get(le.getKey());
                t.runsByLoco.put(le.getKey(), runs == null ? 1 : runs + 1);
            }
            if (!r.loco1.isEmpty()) {
                Integer n = locos.get(r.loco1);
                locos.put(r.loco1, n == null ? 1 : n + 1);
            }
            if (!r.loco2.isEmpty()) {
                Integer n = locos.get(r.loco2);
                locos.put(r.loco2, n == null ? 1 : n + 1);
            }
            for (String code : r.headcode.split(",")) {
                String c = code.trim();
                if (c.isEmpty()) continue;
                Integer n = headcodes.get(c);
                headcodes.put(c, n == null ? 1 : n + 1);
            }
            String route = r.name;
            int dash = route.indexOf(" - ");
            if (dash > 0) {
                int next = route.indexOf(" - ", dash + 3);
                if (next > dash) {
                    route = route.substring(dash + 3, next);
                    Integer n = routes.get(route);
                    routes.put(route, n == null ? 1 : n + 1);
                }
            }
            d.setTime(r.startMs);
            Double km = t.kmByMonth.get(month.format(d));
            t.kmByMonth.put(month.format(d), (km == null ? 0 : km) + r.km);
        }

        t.uniqueStations = uniqueStations.size();
        t.uniqueJunctions = uniqueJunctions.size();
        t.stationVisits.putAll(sorted(stations, 8));
        t.junctionVisits.putAll(sorted(junctions, 8));
        t.locoCounts.putAll(sorted(locos, 8));
        t.headcodes.putAll(sorted(headcodes, 8));
        t.routes.putAll(sorted(routes, 5));
        // clear first: putAll into a map that already holds these keys keeps their old
        // order, so the list came out by locomotive number rather than by distance
        java.util.Map<String, Double> ranked = byDistance(t.kmByLoco, Integer.MAX_VALUE);
        t.kmByLoco.clear();
        t.kmByLoco.putAll(ranked);
        return t;
    }

    /** Furthest first. */
    private static Map<String, Double> byDistance(Map<String, Double> in, int limit) {
        List<Map.Entry<String, Double>> list = new ArrayList<>(in.entrySet());
        list.sort((a, b) -> {
            int c = b.getValue().compareTo(a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        Map<String, Double> out = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(limit, list.size()); i++) {
            out.put(list.get(i).getKey(), list.get(i).getValue());
        }
        return out;
    }

    /** Most frequent first, but only the ones worth showing. */
    private static Map<String, Integer> sorted(Map<String, Integer> in, int limit) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(in.entrySet());
        list.sort((a, b) -> {
            int c = b.getValue().compareTo(a.getValue());
            return c != 0 ? c : a.getKey().compareTo(b.getKey());
        });
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(limit, list.size()); i++) {
            out.put(list.get(i).getKey(), list.get(i).getValue());
        }
        return out;
    }
}
