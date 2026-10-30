package uk.co.rg21.mileposts.mod;

/** Formats chainage in the line's own unit system, plus speed. */
public final class Fmt {

    private Fmt() {}

    /**
     * @param dist distance in miles
     * @param unit 0 = miles+chains, 1 = km, 2 = miles+yards, 3 = decimal miles
     * @param compact drop the sub-unit (used for tight labels)
     */
    public static String dist(float dist, int unit, boolean compact) {
        boolean neg = dist < 0;
        float d = Math.abs(dist);
        String sign = neg ? "-" : "";
        switch (unit) {
            case 0: {
                int miles = (int) d;
                int chains = Math.round((d - miles) * 80f);
                if (chains >= 80) { miles++; chains -= 80; }
                if (compact) return sign + miles + "m";
                return sign + miles + "m" + String.format("%02d", chains) + "c";
            }
            case 1: {
                int km = (int) d;
                int m = Math.round((d - km) * 1000f);
                if (m >= 1000) { km++; m -= 1000; }
                if (compact) return sign + km + "km";
                return sign + km + "." + String.format("%03d", m) + "km";
            }
            case 2: {
                int miles = (int) d;
                int yards = Math.round((d - miles) * 1760f);
                if (yards >= 1760) { miles++; yards -= 1760; }
                if (compact) return sign + miles + "m";
                return sign + miles + "m" + String.format("%04d", yards) + "y";
            }
            case 3: {
                if (compact) return sign + (int) d + "mi";
                int miles = (int) d;
                int thousandths = Math.round((d - miles) * 1000f);
                if (thousandths >= 1000) { miles++; thousandths -= 1000; }
                return sign + miles + "." + String.format("%03d", thousandths) + "mi";
            }
            default:
                return String.format("%.3f", dist);
        }
    }

    public static String unitLabel(int unit) {
        return unit == 1 ? "km/h" : "mph";
    }

    public static String speed(float metresPerSecond, int unit) {
        if (unit == 1) return String.valueOf(Math.round(metresPerSecond * 3.6));
        return String.valueOf(Math.round(metresPerSecond * 3600f / 1609.344f));
    }

    public static String compass(float bearingDegrees) {
        String[] pts = {"N", "NE", "E", "SE", "S", "SW", "W", "NW", "N"};
        double b = bearingDegrees % 360;
        if (b < 0) b += 360;
        return pts[(int) ((b + 22.5) / 45)];
    }
}
