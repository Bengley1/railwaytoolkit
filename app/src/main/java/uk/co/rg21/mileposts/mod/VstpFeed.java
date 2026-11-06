package uk.co.rg21.mileposts.mod;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;

/**
 * Very Short Term Planning schedules - the trains created or amended today, which neither
 * the daily CIF extract nor Darwin's timetable file can contain because both were built
 * before the amendment existed.
 *
 * <p>A train like 3Q17 from Gresty Road Western Sidings is a VSTP: it appears here and
 * nowhere else. Messages are JSON in the same shape as the SCHEDULE feed, with times as
 * hhmmss and locations nested under location.tiploc.tiploc_id.
 *
 * <p>Schedules are written into a small cache beside the main index and merged when the
 * board is built, rather than being held in memory: the feed only announces changes, so
 * whatever has been heard today needs to survive until tomorrow.
 */
public final class VstpFeed {

    private static final String TAG = "VstpFeed";

    private VstpFeed() {
    }

    /**
     * Parse one VSTP message and store any schedules it carries.
     *
     * @return number of schedules written
     */
    public static int ingest(File cache, String body) {
        if (body == null || body.length() < 20) return 0;
        int written = 0;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject msg = root.optJSONObject("VSTPCIFMsgV1");
            if (msg == null) return 0;

            Object schedObj = msg.opt("schedule");
            ArrayList<JSONObject> schedules = new ArrayList<>();
            if (schedObj instanceof JSONArray) {
                JSONArray arr = (JSONArray) schedObj;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) schedules.add(o);
                }
            } else if (schedObj instanceof JSONObject) {
                schedules.add((JSONObject) schedObj);
            }

            for (JSONObject s : schedules) {
                String line = toIndexLine(s);
                if (line != null) {
                    if (write(cache, line)) written++;
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "ingest: " + e.getMessage());
        }
        return written;
    }

    /** One VSTP schedule as the board's index line, tagged "V". */
    private static String toIndexLine(JSONObject s) {
        try {
            String uid = clean(s.optString("CIF_train_uid", "")).trim();
            if (uid.isEmpty()) uid = clean(s.optString("schedule_id", "")).trim();
            if (uid.isEmpty()) return null;

            Object segObj = s.opt("schedule_segment");
            JSONObject seg;
            if (segObj instanceof JSONArray) {
                JSONArray a = (JSONArray) segObj;
                seg = a.length() > 0 ? a.optJSONObject(0) : null;
            } else {
                seg = (JSONObject) segObj;
            }
            if (seg == null) return null;

            String headcode = clean(seg.optString("signalling_id", ""));
            String toc = clean(seg.optString("atoc_code", ""));
            if (toc.isEmpty()) toc = clean(seg.optString("CIF_train_category", ""));

            JSONArray locs = seg.optJSONArray("schedule_location");
            if (locs == null || locs.length() < 2) return null;

            ArrayList<String[]> calls = new ArrayList<>();
            for (int i = 0; i < locs.length(); i++) {
                JSONObject l = locs.optJSONObject(i);
                if (l == null) continue;
                JSONObject loc = l.optJSONObject("location");
                if (loc == null) continue;
                JSONObject tp = loc.optJSONObject("tiploc");
                String tpl = tp == null ? "" : clean(tp.optString("tiploc_id", ""));
                if (tpl.isEmpty()) continue;

                String arr = clock(l.optString("scheduled_arrival_time", ""));
                String dep = clock(l.optString("scheduled_departure_time", ""));
                String pass = clock(l.optString("scheduled_pass_time", ""));
                String parr = clock(l.optString("public_arrival_time", ""));
                String pdep = clock(l.optString("public_departure_time", ""));

                boolean isPass = !pass.isEmpty() && dep.isEmpty() && arr.isEmpty();
                if (arr.isEmpty() && !pass.isEmpty()) arr = pass;
                if (dep.isEmpty() && !pass.isEmpty()) dep = pass;
                if (parr.isEmpty() && !pdep.isEmpty()) parr = pdep;

                calls.add(new String[]{tpl, arr, dep, parr, pdep, isPass ? "1" : "0"});
            }
            if (calls.size() < 2) return null;

            StringBuilder sb = new StringBuilder(200);
            sb.append("V:").append(uid).append('|').append(headcode).append('|').append(toc)
              .append('|').append(calls.get(0)[0]).append('|')
              .append(calls.get(calls.size() - 1)[0]);
            for (String[] c : calls) {
                sb.append('|').append(c[0]).append(',').append(c[1]).append(',')
                  .append(c[2]).append(',').append(c[3]).append(',')
                  .append(c[4]).append(',').append(c[5]);
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Replace any earlier copy of the same UID, so an amended schedule supersedes the one
     * heard before it rather than appearing twice.
     */
    private static boolean write(File cache, String line) {
        try {
            String uid = line.substring(2, Math.max(2, line.indexOf('|')));
            ArrayList<String> kept = new ArrayList<>();
            HashSet<String> uids = new HashSet<>();
            if (cache.exists()) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        new FileInputStream(cache), StandardCharsets.UTF_8))) {
                    String old;
                    while ((old = r.readLine()) != null) {
                        String key = old.substring(old.indexOf(':') + 1, old.indexOf('|'));
                        if (key.equals(uid)) continue;      // superseded
                        kept.add(old);
                        uids.add(key);
                    }
                }
            }
            kept.add(line);
            try (FileOutputStream out = new FileOutputStream(cache, false)) {
                for (String k : kept) {
                    out.write((k + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
            Log.d(TAG, "stored VSTP uid=" + uid + " total=" + kept.size());
            return true;
        } catch (Exception e) {
            Log.d(TAG, "write: " + e.getMessage());
            return false;
        }
    }

    private static String clean(String s) {
        if (s == null) return "";
        String v = s.trim();
        return "null".equalsIgnoreCase(v) ? "" : v;
    }

    /** "125100" -> "1251"; blanks stay blank. */
    private static String clock(String s) {
        String v = clean(s);
        if (v.length() < 4) return "";
        return v.substring(0, 4);
    }
}
