package uk.co.rg21.mileposts.mod;

import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * Posted line speeds per ELR.
 * Format:  ELR  from_mi  to_mi  up_fast  up_slow  down_fast  down_slow
 * or:      ELR  from_mi  to_mi  mph            (same for every line and direction)
 * "up" runs towards decreasing mileage, "down" towards increasing mileage.
 * Transcribed from the Sectional Appendix - reference only, not authority.
 */
public final class LineSpeeds {

    public static final class Section {
        public float from, to;
        public int upFast, upSlow, downFast, downSlow;

        public int up(boolean fast) { return fast ? upFast : upSlow; }
        public int down(boolean fast) { return fast ? downFast : downSlow; }
    }

    private final LinkedHashMap<String, ArrayList<Section>> byLine = new LinkedHashMap<>();
    public boolean loaded;

    public static LineSpeeds load(AssetManager am, String asset) {
        LineSpeeds s = new LineSpeeds();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(am.open(asset), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] p = line.trim().split("\\s+");
                if (p.length < 4) continue;
                try {
                    Section sec = new Section();
                    sec.from = Float.parseFloat(p[1]);
                    sec.to = Float.parseFloat(p[2]);
                    int a = Math.round(Float.parseFloat(p[3]));
                    if (p.length >= 7) {
                        sec.upFast = a;
                        sec.upSlow = Math.round(Float.parseFloat(p[4]));
                        sec.downFast = Math.round(Float.parseFloat(p[5]));
                        sec.downSlow = Math.round(Float.parseFloat(p[6]));
                    } else if (p.length == 5) {
                        int b = Math.round(Float.parseFloat(p[4]));
                        sec.upFast = a;
                        sec.upSlow = a;
                        sec.downFast = b;
                        sec.downSlow = b;
                    } else {
                        sec.upFast = a;
                        sec.upSlow = a;
                        sec.downFast = a;
                        sec.downSlow = a;
                    }
                    ArrayList<Section> list = s.byLine.get(p[0]);
                    if (list == null) {
                        list = new ArrayList<>();
                        s.byLine.put(p[0], list);
                    }
                    list.add(sec);
                } catch (NumberFormatException ignored) {
                }
            }
            s.loaded = true;
        } catch (Exception e) {
            s.loaded = false;
        }
        return s;
    }

    /** Section covering this chainage, or null. */
    public Section sectionAt(String line, float miles) {
        if (line == null) return null;
        ArrayList<Section> list = byLine.get(line);
        if (list == null) return null;
        for (Section sec : list) {
            if (miles >= sec.from && miles <= sec.to) return sec;
        }
        return null;
    }

    /** Posted speed for one line and direction, or -1 when unknown. */
    public int limitAt(String line, float miles, boolean increasing, boolean fast) {
        Section sec = sectionAt(line, miles);
        if (sec == null) return -1;
        return increasing ? sec.down(fast) : sec.up(fast);
    }

    public ArrayList<Section> sections(String line) {
        return byLine.get(line);
    }

    public int lineCount() {
        return byLine.size();
    }
}
