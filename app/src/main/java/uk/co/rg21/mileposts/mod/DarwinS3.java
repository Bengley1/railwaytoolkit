package uk.co.rg21.mileposts.mod;

import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.GZIPInputStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Reads Darwin's timetable reference data from the S3 bucket.
 *
 * <p>The reference file is what makes the rest possible: it maps TIPLOC to CRS and to a
 * human name in one place, so a station can be matched without guessing at spellings. It
 * is listed and fetched with a signed request (AWS Signature Version 4), because the
 * bucket is private.
 *
 * <p>Only two operations are implemented - list the newest file under the prefix, and
 * download it - since that is all the reference data needs. The XML is scanned generically
 * for elements carrying TIPLOC, CRS and name attributes rather than against a fixed schema,
 * because Darwin has changed element names between versions and a mismatch should degrade
 * to "fewer entries", not a crash.
 */
public final class DarwinS3 {

    private static final String TAG = "DarwinS3";
    // Path-style endpoint: the wildcard certificate is *.s3.eu-west-1.amazonaws.com, which
    // covers only one label, so "bucket.s3..." fails hostname verification. s3...
    // with the bucket in the path is covered.
    private static final String HOST = "s3.eu-west-1.amazonaws.com";
    private static final String REGION = "eu-west-1";
    private static final String BUCKET = "darwin.xmltimetable";
    private static final String PREFIX = "PPTimetable/";

    private final File dir;

    public DarwinS3(File filesDir) {
        this.dir = filesDir;
    }

    /** TIPLOC to {crs, name}. */
    public LinkedHashMap<String, String[]> loadCached() {
        LinkedHashMap<String, String[]> out = new LinkedHashMap<>();
        File f = cacheFile();
        if (!f.exists()) return out;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f),
                        StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\t", -1);
                if (p.length >= 3) out.put(p[0], new String[]{p[1], p[2]});
            }
        } catch (Exception e) {
            Log.d(TAG, "loadCached: " + e.getMessage());
        }
        return out;
    }

    private File cacheFile() {
        return new File(dir, "darwin-ref.txt");
    }

    /**
     * List the prefix, take the newest reference file and store its TIPLOC table.
     *
     * @return number of entries written
     */
    public int refresh(String accessKey, String secretKey) throws Exception {
        String xml = list(accessKey, secretKey);
        String key = newestRef(xml);
        if (key == null) throw new IOException("no reference file listed under " + PREFIX);
        Log.d(TAG, "newest reference file: " + key);

        byte[] body = get(accessKey, secretKey, "/" + BUCKET + "/" + key);
        if (body.length > 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
            body = gunzip(body);
        }
        int n = parseReference(body);
        Log.d(TAG, "reference entries: " + n);
        return n;
    }


    /**
     * Download Darwin's timetable and write it in the shape the board already reads.
     *
     * Darwin's file is the *current state* of the timetable rather than a daily snapshot:
     * overlays and cancellations are already applied, and a service appears once. That is
     * what should stop the same headcode being listed twice from separate CIF records.
     *
     * Each Journey becomes one line:
     * uid | headcode | toc | origin | destination | tpl,arrive,depart,publicArrive,publicDepart,pass ...
     *
     * @return number of journeys written
     */
    public int downloadTimetable(String accessKey, String secretKey, File out) throws Exception {
        String xml = listPrefix(accessKey, secretKey, "PPTimetable/");
        String key = newest(xml, "_v16.xml.gz");
        if (key == null) throw new IOException("no timetable file listed");
        Log.d(TAG, "newest timetable file: " + key);

        byte[] body = get(accessKey, secretKey, "/" + BUCKET + "/" + key);
        if (body.length > 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
            body = gunzip(body);
        }
        int n = parseTimetable(body, out);
        Log.d(TAG, "journeys written: " + n);
        return n;
    }

    /** Scan the timetable XML, one Journey at a time, writing the board's index format. */
    private int parseTimetable(byte[] xml, File out) throws Exception {
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new ByteArrayInputStream(xml), "UTF-8");

        int written = 0;
        FileOutputStream fos = new FileOutputStream(out);
        String uid = "", headcode = "", toc = "";
        ArrayList<String[]> calls = null;
        String origin = "", destination = "";

        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String tag = p.getName() == null ? "" : p.getName();
                if (tag.equalsIgnoreCase("Journey")) {
                    uid = nz(attr(p, "trainUid", "uid"));
                    headcode = nz(attr(p, "headcode"));
                    toc = nz(attr(p, "toc"));
                    calls = new ArrayList<>();
                    origin = destination = "";
                } else if (calls != null && tag.equalsIgnoreCase("JourneyLocation")) {
                    String tpl = nz(attr(p, "tpl", "tiploc", "code"));
                    if (tpl.isEmpty()) continue;
                    String pta = nz(attr(p, "pta", "publicArrival"));
                    String ptd = nz(attr(p, "ptd", "publicDeparture"));
                    String wta = nz(attr(p, "wta", "arrive", "arrival"));
                    String wtd = nz(attr(p, "wtd", "depart", "departure"));
                    boolean pass = "PASS".equalsIgnoreCase(nz(attr(p, "type"))) || ptd.isEmpty();
                    if (origin.isEmpty()) origin = tpl;
                    destination = tpl;
                    calls.add(new String[]{tpl, wta.isEmpty() ? pta : wta,
                            wtd.isEmpty() ? ptd : wtd, pta, ptd, pass ? "1" : "0"});
                }
            } else if (ev == XmlPullParser.END_TAG && "Journey".equalsIgnoreCase(p.getName())) {
                if (calls != null && calls.size() >= 2 && !uid.isEmpty()) {
                    StringBuilder sb = new StringBuilder(200);
                    sb.append(uid).append('|').append(headcode).append('|').append(toc)
                      .append('|').append(origin).append('|').append(destination);
                    for (String[] c : calls) {
                        sb.append('|').append(c[0]).append(',').append(c[1]).append(',')
                          .append(c[2]).append(',').append(c[3]).append(',')
                          .append(c[4]).append(',').append(c[5]);
                    }
                    sb.append('\n');
                    fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                    written++;
                }
                calls = null;
                uid = headcode = toc = "";
            }
        }
        fos.close();
        return written;
    }

    private static String nz(String s) {
        return s == null || "null".equalsIgnoreCase(s) ? "" : s.trim();
    }

    private String listPrefix(String ak, String sk, String prefix) throws Exception {
        String query = "list-type=2&prefix=" + URLEncoder.encode(prefix, "UTF-8");
        return new String(request(ak, sk, "GET", "/" + BUCKET, query), StandardCharsets.UTF_8);
    }

    private static String newest(String listXml, String suffix) {
        String best = null;
        int i = 0;
        while (true) {
            int a = listXml.indexOf("<Key>", i);
            if (a < 0) break;
            int b = listXml.indexOf("</Key>", a);
            if (b < 0) break;
            String key = listXml.substring(a + 5, b);
            i = b + 6;
            if (!key.endsWith(suffix) || key.contains("_ref_")) continue;
            if (best == null || key.compareTo(best) > 0) best = key;
        }
        return best;
    }

    // ------------------------------------------------------------------ parsing

    /** Scan the reference XML for anything carrying a TIPLOC and a name. */
    private int parseReference(byte[] xml) throws Exception {
        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setInput(new ByteArrayInputStream(xml), "UTF-8");
        LinkedHashMap<String, String[]> map = new LinkedHashMap<>();
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev != XmlPullParser.START_TAG) continue;
            String tpl = attr(p, "tpl", "tiploc", "code", "tpl_code");
            if (tpl == null || tpl.isEmpty()) continue;
            String crs = attr(p, "crs", "crsCode", "crs_code");
            String name = attr(p, "n", "name", "tpl_name", "description", "locname");
            if (name == null || name.isEmpty()) continue;
            String[] prev = map.get(tpl);
            if (prev == null || (prev[1] == null || prev[1].isEmpty())) {
                map.put(tpl.toUpperCase(Locale.UK),
                        new String[]{crs == null ? "" : crs.toUpperCase(Locale.UK), name});
            }
        }
        try (FileOutputStream out = new FileOutputStream(cacheFile())) {
            for (java.util.Map.Entry<String, String[]> e : map.entrySet()) {
                String line = e.getKey() + "\t" + e.getValue()[0] + "\t" + e.getValue()[1] + "\n";
                out.write(line.getBytes(StandardCharsets.UTF_8));
            }
        }
        return map.size();
    }

    private static String attr(XmlPullParser p, String... names) {
        for (String want : names) {
            for (int i = 0; i < p.getAttributeCount(); i++) {
                String n = p.getAttributeName(i);
                if (n != null && n.equalsIgnoreCase(want)) return p.getAttributeValue(i);
            }
        }
        return null;
    }

    /** Newest "…_ref_v3.xml.gz" key in a ListBucketResult. */
    private static String newestRef(String listXml) {
        String best = null;
        int i = 0;
        while (true) {
            int a = listXml.indexOf("<Key>", i);
            if (a < 0) break;
            int b = listXml.indexOf("</Key>", a);
            if (b < 0) break;
            String key = listXml.substring(a + 5, b);
            i = b + 6;
            if (!key.contains("_ref_") || !key.endsWith(".xml.gz")) continue;
            if (best == null || key.compareTo(best) > 0) best = key;   // names carry a timestamp
        }
        return best;
    }

    // ------------------------------------------------------------------ S3 calls

    private String list(String ak, String sk) throws Exception {
        String query = "list-type=2&prefix=" + URLEncoder.encode(PREFIX, "UTF-8");
        return new String(request(ak, sk, "GET", "/" + BUCKET, query), StandardCharsets.UTF_8);
    }

    private byte[] get(String ak, String sk, String path) throws Exception {
        return request(ak, sk, "GET", path, null);
    }

    /**
     * One signed S3 request.
     *
     * Signature Version 4 over the canonical request; the payload hash is that of the empty
     * body because these are GETs.
     */
    private byte[] request(String ak, String sk, String method, String path,
                           String query) throws Exception {
        String amzDate = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.UK)
                .format(new Date());
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.UK);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        String dateStamp = f.format(new Date());

        String payloadHash = sha256Hex("".getBytes(StandardCharsets.UTF_8));
        String canonicalHeaders = "host:" + HOST + "\n" + "x-amz-content-sha256:" + payloadHash
                + "\n" + "x-amz-date:" + amzDate + "\n";
        String signedHeaders = "host;x-amz-content-sha256;x-amz-date";
        String canonicalQuery = query == null ? "" : query;
        String canonicalRequest = method + "\n" + path + "\n" + canonicalQuery + "\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;

        String scope = dateStamp + "/" + REGION + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] kDate = hmac(("AWS4" + sk).getBytes(StandardCharsets.UTF_8), dateStamp);
        byte[] kRegion = hmac(kDate, REGION);
        byte[] kService = hmac(kRegion, "s3");
        byte[] kSigning = hmac(kService, "aws4_request");
        String signature = hex(hmac(kSigning, stringToSign));

        String auth = "AWS4-HMAC-SHA256 Credential=" + ak + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

        URL url = new URL("https://" + HOST + path + (canonicalQuery.isEmpty() ? "" : "?" + canonicalQuery));
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(120000);
        c.setRequestProperty("Host", HOST);
        c.setRequestProperty("x-amz-date", amzDate);
        c.setRequestProperty("x-amz-content-sha256", payloadHash);
        c.setRequestProperty("Authorization", auth);
        int code = c.getResponseCode();
        if (code != 200) {
            InputStream err = c.getErrorStream();
            String msg = err == null ? "" : new String(readAll(err), StandardCharsets.UTF_8);
            throw new IOException("S3 HTTP " + code + " " + msg.substring(0, Math.min(200, msg.length())));
        }
        return readAll(c.getInputStream());
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[64 * 1024];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] gz) throws IOException {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gz))) {
            return readAll(in);
        }
    }

    private static byte[] hmac(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] data) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        return hex(md.digest(data));
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.UK, "%02x", b));
        return sb.toString();
    }
}
