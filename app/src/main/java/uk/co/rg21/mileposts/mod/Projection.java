package uk.co.rg21.mileposts.mod;

/**
 * WGS84 lat/lon to the dataset's local survey grid.
 *
 * GB uses the same Transverse Mercator / National Grid series the original app
 * uses, which was verified against the dataset's own station grid references
 * (Atherstone 14 m, Polesworth 22 m, Nuneaton 50 m). A textbook Airy/Helmert
 * implementation disagreed by ~260 m because the dataset's grid convention is
 * the app's, not the OSGB36 one, so that was rejected.
 */
public final class Projection {

    private Projection() {}

    private static final double RAD = Math.PI / 180.0;

    /** @return {easting, northing} in metres, or null when unsupported. */
    public static double[] toGrid(String projection, double lon, double lat) {
        if (projection == null) return null;
        if (projection.equals("projection_gb")) return gb(lon, lat);
        if (projection.equals("projection_ch")) return ch1903(lon, lat);
        if (projection.equals("projection_fr")) return lambertFr(lon, lat);
        if (projection.startsWith("projection_utm")) {
            String zone = projection.length() > 15 ? projection.substring(15).trim() : "";
            try {
                return utm(lon, lat, zone.isEmpty() ? null : Integer.valueOf(zone));
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Grid back to lat/lon, by solving the forward projection numerically.
     *
     * Writing an analytic inverse for every supported projection would mean a second set
     * of formulae to get wrong, so this inverts what we already trust: Newton steps on the
     * forward transform, seeded from a linear guess. It converges in a handful of
     * iterations for every projection the app draws, and returns null if it does not.
     *
     * @return {lon, lat} or null
     */
    public static double[] toLatLon(String projection, double x, double y) {
        if (projection == null) return null;
        double lon = -2.0, lat = 53.0;            // GB-ish seed; refined below
        for (int i = 0; i < 40; i++) {
            double[] g = toGrid(projection, lon, lat);
            if (g == null) return null;
            double ex = g[0] - x, ey = g[1] - y;
            if (Math.abs(ex) < 0.05 && Math.abs(ey) < 0.05) break;

            double h = 1e-5;                      // degrees, for a numeric Jacobian
            double[] gx = toGrid(projection, lon + h, lat);
            double[] gy = toGrid(projection, lon, lat + h);
            if (gx == null || gy == null) return null;
            double j11 = (gx[0] - g[0]) / h, j21 = (gx[1] - g[1]) / h;
            double j12 = (gy[0] - g[0]) / h, j22 = (gy[1] - g[1]) / h;
            double det = j11 * j22 - j12 * j21;
            if (Math.abs(det) < 1e-9) return null;
            double dLon = (ex * j22 - ey * j12) / det;
            double dLat = (j11 * ey - j21 * ex) / det;
            // damp the step so a bad seed cannot throw us across the country
            dLon = Math.max(-1.0, Math.min(1.0, dLon));
            dLat = Math.max(-1.0, Math.min(1.0, dLat));
            lon -= dLon;
            lat -= dLat;
        }
        double[] check = toGrid(projection, lon, lat);
        if (check == null) return null;
        if (Math.hypot(check[0] - x, check[1] - y) > 5.0) return null;
        return new double[]{lon, lat};
    }

    public static boolean supported(String projection) {
        return toGrid(projection, -1.5, 52.5) != null;
    }

    // ------------------------------------------------------------ GB

    private static double[] gb(double lon, double lat) {
        final double e2 = 0.006694380066764841;
        final double aa = 6375593.856276823;
        final double b = 6354217.696956318;
        final double phi0 = 49.0 * RAD;
        final double lam0 = -2.0 * RAD;

        double phi = lat * RAD;
        double lam = lon * RAD;

        double sinPhi = Math.sin(phi), cosPhi = Math.cos(phi), tanPhi = Math.tan(phi);
        double d6 = 1.0 - (sinPhi * sinPhi) * e2;
        double nu = aa / Math.sqrt(d6);
        double nuRho = nu / ((0.9933056199332352 * nu) / d6);
        double d8 = nuRho - 1.0;

        double dLam = lam - lam0;
        double c2 = cosPhi * cosPhi;
        double c3 = c2 * cosPhi;
        double c5 = c3 * c2 * cosPhi;
        double t2 = tanPhi * tanPhi;
        double d13 = 58.0 * t2;

        double eastTerm5 = (((14.0 * d8) + ((t2 * tanPhi * tanPhi) + (5.0 - 18.0 * t2)))
                - (d13 * d8)) * c5 * (nu / 120.0);

        double lam3 = dLam * dLam * dLam;
        double east = eastTerm5 * lam3 * dLam * dLam
                + ((nuRho - t2) * (nu / 6.0) * c3 * lam3)
                + (nu * cosPhi * dLam)
                + 400000.0;

        double lam4 = lam3 * dLam;
        double lam6 = lam4 * dLam * dLam;
        double dp = phi - phi0;
        double ds = phi + phi0;

        double a1 = lam6 * ((t2 * t2) + (61.0 - d13)) * c2 * c2 * cosPhi * (nu / 720.0) * sinPhi;
        double a2 = lam4 * ((d8 * 9.0) + (5.0 - t2)) * (nu / 24.0) * sinPhi * c3;
        double a3 = (dLam * dLam) * (nu / 2.0) * sinPhi * cosPhi;

        double mer = (1.0016827510509247 * dp) - (Math.cos(ds) * (Math.sin(dp) * 0.005046132989982788));
        mer += Math.cos(2 * ds) * (Math.sin(2 * dp) * 5.295967884178989e-6);
        mer -= Math.cos(3 * ds) * (Math.sin(3 * dp) * 6.905258035595049e-9);

        double north = a1 + a2 + a3 + (mer * b) - 100000.0;
        return new double[]{east, north};
    }

    // ------------------------------------------------------------ CH1903

    private static double[] ch1903(double lon, double lat) {
        double y = (lat * 3600.0 - 169028.66) / 10000.0;
        double x = (lon * 3600.0 - 26782.5) / 10000.0;

        double east = 211455.93 * x + 2600072.25
                - 10938.51 * x * y
                - 0.36 * x * y * y
                - 44.54 * x * x * x;
        double north = 1200147.125 + 308807.95 * y
                + 3745.25 * x * x
                + 76.63 * y * y
                - 194.56 * x * x * y
                + 119.79 * y * y * y;
        return new double[]{east, north};
    }

    // ------------------------------------------------------- France Lambert

    private static double[] lambertFr(double lon, double lat) {
        final double a = 6378137.0;
        final double e2 = 0.006694380022900787;
        final double e = Math.sqrt(e2);

        double phi = lat * RAD;
        double lam = lon * RAD;
        double phi0 = 46.5 * RAD;
        double phi1 = 44.0 * RAD;
        double lam0 = 3.0 * RAD;

        double t0 = Math.tan(Math.PI / 4 - phi0 / 2)
                / Math.pow((1 - Math.sin(phi0) * e) / (Math.sin(phi0) * e + 1), e / 2);
        double t1 = Math.tan(Math.PI / 4 - phi1 / 2)
                / Math.pow((1 - Math.sin(phi1) * e) / (Math.sin(phi1) * e + 1), e / 2);
        double t = Math.tan(Math.PI / 4 - phi / 2)
                / Math.pow((1 - Math.sin(phi) * e) / (Math.sin(phi) * e + 1), e / 2);

        double n = Math.log(Math.cos(phi0) / Math.cos(phi1)) / (Math.log(t1) - Math.log(t0));
        double f = (Math.cos(phi0) / (Math.pow(t0, n) * n)) * a;
        double r = Math.pow(t, n) * f;
        double r0 = Math.pow(Math.tan(Math.PI / 4 - phi0 / 2), n) * f;

        double theta = (lam - lam0) * n;
        return new double[]{Math.sin(theta) * r + 700000.0,
                (r0 + 6600000.0) - Math.cos(theta) * r};
    }

    // ---------------------------------------------------------------- UTM

    private static double[] utm(double lon, double lat, Integer forcedZone) {
        int zone = forcedZone != null ? forcedZone : (int) Math.floor((lon + 180) / 6) + 1;
        boolean south = lat < 0;

        final double a = 6378137.0, e2 = 0.00669438, k0 = 0.9996;
        double phi = lat * RAD;
        double lam = lon * RAD;
        double lam0 = ((zone - 1) * 6 - 180 + 3) * RAD;

        double ep2 = e2 / (1 - e2);
        double n = a / Math.sqrt(1 - e2 * Math.pow(Math.sin(phi), 2));
        double t = Math.pow(Math.tan(phi), 2);
        double c = ep2 * Math.pow(Math.cos(phi), 2);
        double aa = Math.cos(phi) * (lam - lam0);
        double m = a * ((1 - e2 / 4 - 3 * e2 * e2 / 64 - 5 * e2 * e2 * e2 / 256) * phi
                - (3 * e2 / 8 + 3 * e2 * e2 / 32 + 45 * e2 * e2 * e2 / 1024) * Math.sin(2 * phi)
                + (15 * e2 * e2 / 256 + 45 * e2 * e2 * e2 / 1024) * Math.sin(4 * phi)
                - (35 * e2 * e2 * e2 / 3072) * Math.sin(6 * phi));

        double east = k0 * n * (aa + (1 - t + c) * Math.pow(aa, 3) / 6
                + (5 - 18 * t + t * t + 72 * c - 58 * ep2) * Math.pow(aa, 5) / 120) + 500000.0;
        double north = k0 * (m + n * Math.tan(phi) * (aa * aa / 2
                + (5 - t + 9 * c + 4 * c * c) * Math.pow(aa, 4) / 24
                + (61 - 58 * t + t * t + 600 * c - 330 * ep2) * Math.pow(aa, 6) / 720));
        if (south) north += 10000000.0;
        return new double[]{east, north};
    }
}
