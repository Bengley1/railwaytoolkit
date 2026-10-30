package uk.co.rg21.mileposts.mod;

import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * Speed runs per ELR and track, produced by following the OSM ways offline.
 * Asset format:  <ELR> <track> <from_mi> <to_mi> <mph>
 * track 0 = slow line, 1 = fast line; mph 0 means not mapped (draw nothing).
 */
public final class SpeedRuns {

    public static final class Run {
        public int track;
        public float from, to;
        public int mph;
    }

    private final LinkedHashMap<String, ArrayList<Run>> byLine = new LinkedHashMap<>();
    public boolean loaded;

    public static SpeedRuns load(AssetManager am, String asset) {
        SpeedRuns sr = new SpeedRuns();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(am.open(asset), "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                String[] p = line.trim().split("\\s+");
                if (p.length < 5) continue;
                try {
                    Run run = new Run();
                    run.track = Integer.parseInt(p[1]);
                    run.from = Float.parseFloat(p[2]);
                    run.to = Float.parseFloat(p[3]);
                    run.mph = Integer.parseInt(p[4]);
                    ArrayList<Run> list = sr.byLine.get(p[0]);
                    if (list == null) {
                        list = new ArrayList<>();
                        sr.byLine.put(p[0], list);
                    }
                    list.add(run);
                } catch (NumberFormatException ignored) {
                }
            }
            sr.loaded = true;
        } catch (Exception e) {
            sr.loaded = false;
        }
        return sr;
    }

    public ArrayList<Run> runs(String line) {
        return line == null ? null : byLine.get(line);
    }

    public int lineCount() {
        return byLine.size();
    }
}
