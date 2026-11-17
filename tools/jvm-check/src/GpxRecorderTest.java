import uk.co.rg21.mileposts.mod.GpxRecorder;

/** Off-device check of the GPX text a recording produces. */
public final class GpxRecorderTest {

    public static void main(String[] args) {
        GpxRecorder r = new GpxRecorder();
        r.start();
        long t0 = 1_700_000_000_000L;
        for (int i = 0; i < 10; i++) {
            r.addFix(53.088 + i * 0.0002, -2.4345, t0 + i * 10_000L, 20f + i);
        }
        r.noteVisit("junction", "Crewe South Junction", 53.088, -2.4345, t0 + 5_000L, 26.8f);
        r.noteVisit("junction", "Crewe South Junction", 53.0881, -2.4346, t0 + 95_000L, 6.7f);
        String gpx = r.buildGpx("test");

        int w = gpx.indexOf("<wpt");
        String desc = between(gpx.substring(w), "<desc>", "</desc>");
        System.out.println("waypoint desc: " + desc);

        boolean ok = desc.contains("2 times:")
                && desc.contains("(59.9 mph)")     // 26.8 m/s
                && desc.contains("(15.0 mph)");    //  6.7 m/s
        System.out.println(ok ? "OK" : "FAILED");
        if (!ok) System.exit(1);
    }

    private static String between(String s, String a, String b) {
        int i = s.indexOf(a);
        if (i < 0) return "";
        int j = s.indexOf(b, i);
        return j < 0 ? "" : s.substring(i + a.length(), j);
    }
}