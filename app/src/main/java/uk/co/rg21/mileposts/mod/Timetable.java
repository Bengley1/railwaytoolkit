package uk.co.rg21.mileposts.mod;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.LinkedHashSet;
import java.util.zip.GZIPInputStream;

/**
 * The day's timetable, downloaded from Network Rail and reduced to what a departure board
 * and a route need.
 *
 * <p>The CIF file is a single JSON array of tens of thousands of schedules - far too big to
 * hand to a whole-document parser on a phone. It is also gzipped and arrives as one object
 * per schedule, so this reads it as a stream: decompress, split on balanced braces, parse
 * one schedule at a time with the platform JSON parser, keep what matters and drop the
 * rest. Memory stays flat whatever the file size.
 *
 * <p>What is kept, per schedule that runs today: the train's identity, its ordered calling
 * points with planned times, and the headcode. That is enough for a board (filter by
 * location and time), for a route (the calling points become via points) and for
 * punctuality (planned times compared with the TRUST feed's actual ones).
 */
public final class Timetable {

    private static final String TAG = "Timetable";

    /** Network Rail's CIF download; needs the same portal credentials over HTTP Basic. */
    private static final String CIF_URL =
            "https://publicdatafeeds.networkrail.co.uk/ntrod/CifFileAuthenticate"
                    + "?type=CIF_ALL_FULL_DAILY&day=toc-full";

    /** One calling point. */
    public static final class Call {
        public String tiploc = "";
        public String arrive = "";      // planned, hhmm
        public String depart = "";
        public String publicArrive = "";
        public String publicDepart = "";
        public boolean pass;
    }

    /** One schedule. */
    public static final class Service {
        public String uid = "";
        /** "C" for the working timetable extract, "D" for Darwin's current plan. */
        public String source = "C";
        public String headcode = "";
        public String operator = "";
        public String origin = "";
        public String destination = "";
        public final ArrayList<Call> calls = new ArrayList<>();
    }

    public interface Progress {
        void onProgress(String message, int percent);
    }

    private final File dir;
    private boolean loggedSample;

    public Timetable(File filesDir) {
        this.dir = filesDir;
    }

    /** Where VSTP schedules heard today are kept, beside the main index. */
    public File vstpFile() {
        return new File(dir, "vstp-" + today() + ".txt");
    }

    /** The file the board reads its index from, for writers other than download(). */
    public File indexFile() {
        return cacheFile();
    }

    private File cacheFile() {
        return new File(dir, "timetable-v3-" + today() + ".txt");
    }

    public static String today() {
        Calendar c = Calendar.getInstance();
        return String.format(java.util.Locale.UK, "%04d%02d%02d",
                c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH));
    }

    /** True when today's timetable is already on the device. */
    public boolean haveToday() {
        // The index is not enough: the names table must be there too, or non-public
        // locations have no name to show. Treating them as one artefact stops the pair
        // drifting apart - which is how the picker ended up listing bare codes.
        File idx = cacheFile();
        File names = tiplocFile();
        return idx.exists() && idx.length() > 1000
                && names.exists() && names.length() > 1000;
    }

    /** Days-run mask bit for today, CIF style: Monday first, seven characters. */
    private static char todayRunChar() {
        int dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);   // Sun = 1
        int idx = (dow + 5) % 7;                                       // Mon = 0
        return "1111111".charAt(idx);
    }

    /**
     * Download today's CIF, parse it as a stream and write a compact index.
     *
     * @return number of schedules kept
     */
    public int download(String user, String pass, Progress p) throws IOException {
        File tmp = new File(dir, "cif-" + today() + ".gz");
        p.onProgress("Downloading timetable…", 5);

        HttpURLConnection c = (HttpURLConnection) new URL(CIF_URL).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);            // 302 to a signed S3 URL
        c.setRequestProperty("Accept-Encoding", "gzip");
        String token = android.util.Base64.encodeToString(
                (user + ":" + pass).getBytes(StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        c.setRequestProperty("Authorization", "Basic " + token);
        int code = c.getResponseCode();
        if (code != 200) {
            throw new IOException("HTTP " + code + " from the CIF download");
        }
        long total = c.getContentLengthLong();
        try (InputStream in = new BufferedInputStream(c.getInputStream());
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (total > 0) p.onProgress("Downloading timetable…", 5 + (int) (done * 45 / total));
            }
        }
        p.onProgress("Reading schedules…", 50);

        int kept = 0;
        int seen = 0;
        int tiplocCount = 0;
        try (InputStream raw = new FileInputStream(tmp);
             InputStream gz = new GZIPInputStream(raw, 64 * 1024);
             BufferedReader r = new BufferedReader(new InputStreamReader(gz, StandardCharsets.UTF_8), 64 * 1024);
             FileOutputStream index = new FileOutputStream(cacheFile());
             FileOutputStream tiplocs = new FileOutputStream(tiplocFile())) {
            StringBuilder obj = new StringBuilder();
            int depth = 0;
            boolean inString = false, escape = false;
            char[] buf = new char[32 * 1024];
            int n;
            while ((n = r.read(buf)) > 0) {
                for (int i = 0; i < n; i++) {
                    char ch = buf[i];
                    if (inString) {
                        if (escape) escape = false;
                        else if (ch == '\\') escape = true;
                        else if (ch == '"') inString = false;
                        obj.append(ch);
                        continue;
                    }
                    if (ch == '"') { inString = true; obj.append(ch); continue; }
                    if (ch == '{') { depth++; obj.append(ch); continue; }
                    if (ch == '}') {
                        depth--;
                        obj.append(ch);
                        if (depth == 0) {
                            seen++;
                            String objText = obj.toString();
                            if (objText.contains("\"TiplocV1\"")) {
                                String tl = toTiplocLine(objText);
                                if (tl != null) {
                                    tiplocs.write(tl.getBytes(StandardCharsets.UTF_8));
                                    tiplocCount++;
                                }
                                obj.setLength(0);
                                continue;
                            }
                            if (!loggedSample && objText.contains("schedule_location")) {
                                int at = objText.indexOf("schedule_location");
                                android.util.Log.d(TAG, "sample: "
                                        + objText.substring(at, Math.min(objText.length(), at + 400)));
                                loggedSample = true;
                            }
                            String line = toIndexLine(objText);
                            if (line != null) {
                                index.write(line.getBytes(StandardCharsets.UTF_8));
                                kept++;
                            }
                            obj.setLength(0);
                            if ((seen & 0x3FF) == 0) {
                                p.onProgress("Reading schedules… " + seen, 50 + Math.min(45, seen / 4000));
                            }
                        }
                        continue;
                    }
                    if (depth > 0) obj.append(ch);
                }
            }
        }
        tmp.delete();
        p.onProgress("Timetable ready: " + kept + " schedules", 100);
        Log.d(TAG, "schedules seen=" + seen + " kept=" + kept);
        return kept;
    }

    /** Reduce one schedule object to a single index line, or null if it does not run today. */
    private String toIndexLine(String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONObject s = root.optJSONObject("JsonScheduleV1");
            if (s == null) return null;

            String stp = s.optString("CIF_stp_indicator", "P");
            if ("C".equals(stp)) return null;                   // cancellation record

            String start = s.optString("schedule_start_date", "");
            String end = s.optString("schedule_end_date", "");
            String today = today();
            if (!start.isEmpty() && today.compareTo(start) < 0) return null;
            if (!end.isEmpty() && today.compareTo(end) > 0) return null;

            String runs = s.optString("schedule_days_runs", "");
            if (runs.length() == 7 && runs.charAt(todayRunIndex()) != '1') return null;

            JSONObject seg = s.optJSONObject("schedule_segment");
            if (seg == null) return null;
            JSONArray locs = seg.optJSONArray("schedule_location");
            if (locs == null || locs.length() < 2) return null;

            String uid = s.optString("CIF_train_uid", "");
            String headcode = seg.optString("signalling_id", "");
            String op = s.optString("schedule_toc", seg.optString("CIF_toc", ""));

            ArrayList<Call> calls = new ArrayList<>(locs.length());
            for (int i = 0; i < locs.length(); i++) {
                JSONObject l = locs.optJSONObject(i);
                if (l == null) continue;
                Call c = new Call();
                c.tiploc = clean(l.optString("tiploc_code", l.optString("tiploc", "")));
                // The extract writes JSON null for times a location does not have, and
                // optString turns that into the four letters "null" - which is what the
                // board was displaying.
                c.arrive = clean(l.optString("arrival", ""));
                c.depart = clean(l.optString("departure", ""));
                c.publicArrive = clean(l.optString("public_arrival", ""));
                c.publicDepart = clean(l.optString("public_departure", ""));
                c.pass = "PP".equals(clean(l.optString("location_type", "")));
                if (c.tiploc.isEmpty()) continue;
                calls.add(c);
            }
            if (calls.size() < 2) return null;

            StringBuilder sb = new StringBuilder(256);
            sb.append("C:").append(uid).append('|')
              .append(headcode).append('|')
              .append(op).append('|')
              .append(calls.get(0).tiploc).append('|')
              .append(calls.get(calls.size() - 1).tiploc);
            for (Call c : calls) {
                sb.append('|').append(c.tiploc)
                  .append(',').append(c.arrive)
                  .append(',').append(c.depart)
                  .append(',').append(c.publicArrive)
                  .append(',').append(c.publicDepart)
                  .append(',').append(c.pass ? '1' : '0');
            }
            sb.append('\n');
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private File tiplocFile() {
        return new File(dir, "tiplocs-v3-" + today() + ".txt");
    }

    /** One TIPLOC record as "code\tname\tstanox". */
    private static String toTiplocLine(String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONObject v = root.optJSONObject("TiplocV1");
            if (v == null) return null;
            String code = v.optString("tiploc_code", "");
            String name = v.optString("tps_description", "");
            String stanox = v.optString("stanox", "");
            if (code.isEmpty()) return null;
            return code + "\t" + name + "\t" + stanox + "\n";
        } catch (Exception e) {
            return null;
        }
    }

    /** TIPLOC code to human name, from the reference records in the extract. */
    public java.util.LinkedHashMap<String, String> tiplocs() {
        java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<>();
        File f = tiplocFile();
        android.util.Log.d(TAG, "tiplocs file " + f.getName() + " exists=" + f.exists()
                + " size=" + f.length());
        if (!f.exists()) return out;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f2 = line.split("\t", -1);
                if (f2.length >= 2) out.put(f2[0], f2[1]);
            }
        } catch (Exception e) {
            Log.d(TAG, "tiplocs: " + e.getMessage());
        }
        return out;
    }

    /** JSON null arrives as the text "null" through optString; treat that as absent. */
    private static String clean(String s) {
        if (s == null) return "";
        String v = s.trim();
        return "null".equalsIgnoreCase(v) ? "" : v;
    }

    /** First usable time from a call: public first, then working, arrival then departure. */
    public static String timeAt(Call c, boolean departure) {
        if (c == null) return "";
        // Strictly one side or the other. Falling back to the arrival time made trains
        // that TERMINATE here look like departures, which is why arrivals were listed.
        return departure
                ? firstOf(c.publicDepart, c.depart)
                : firstOf(c.publicArrive, c.arrive);
    }

    private static String firstOf(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static int todayRunIndex() {
        int dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK);   // Sun = 1
        return (dow + 5) % 7;
    }

    /** TIPLOCs that have a departure today, from the cached index. */
    public LinkedHashSet<String> locations() {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (File f : indexFiles()) {
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String[] parts = line.split("\\|");
                    for (int i = 5; i < parts.length; i++) {
                        String[] c = parts[i].split(",");
                        if (c.length > 2 && !c[2].isEmpty()) out.add(c[0]);
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "locations: " + e.getMessage());
            }
        }
        return out;
    }

    /** Every schedule that calls at {@code tiploc}, as Service objects. */
    public ArrayList<Service> at(String tiploc) {
        ArrayList<Service> out = new ArrayList<>();
        for (File f : indexFiles()) {
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    Service s = parseLine(line);
                    if (s == null) continue;
                    for (Call c : s.calls) {
                        if (c.tiploc.equalsIgnoreCase(tiploc)) { out.add(s); break; }
                    }
                }
            } catch (Exception e) {
                Log.d(TAG, "at: " + e.getMessage());
            }
        }
        return out;
    }

    /** The main index plus today's VSTP cache. */
    private File[] indexFiles() {
        return new File[]{cacheFile(), vstpFile()};
    }

    private Service parseLine(String line) {
        try {
            String[] parts = line.split("\\|");
            if (parts.length < 6) return null;
            Service s = new Service();
            String[] src = parts[0].split(":", 2);
            if (src.length == 2) {
                s.source = src[0];
                s.uid = src[1];
            } else {
                s.uid = parts[0];
            }
            s.headcode = parts[1];
            s.operator = parts[2];
            s.origin = parts[3];
            s.destination = parts[4];
            for (int i = 5; i < parts.length; i++) {
                String[] c = parts[i].split(",", -1);
                if (c.length < 6) continue;
                Call call = new Call();
                call.tiploc = c[0];
                call.arrive = c[1];
                call.depart = c[2];
                call.publicArrive = c[3];
                call.publicDepart = c[4];
                call.pass = "1".equals(c[5]);
                s.calls.add(call);
            }
            return s.calls.size() >= 2 ? s : null;
        } catch (Exception e) {
            return null;
        }
    }
}
