package uk.co.rg21.mileposts.mod;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What the saved recordings add up to.
 *
 * <p>Every figure here is derived from the GPX files in the folder the app saves to, so a
 * new recording shows up as soon as the page is opened - there is no separate store to keep
 * in step, and no way for the totals to disagree with the files.
 */
public class StatsActivity extends Activity {

    private LinearLayout root;
    private TextView summary;
    private Button refresh;
    private int pad;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Statistics");

        float dp = getResources().getDisplayMetrics().density;
        pad = (int) (16 * dp);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF14161A);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars());
            v.setPadding(pad, pad + bars.top, pad, pad + bars.bottom);
            return insets;
        });

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        summary = text("Reading recordings…", 14f, 0xFF9AA1A8);

        Button recordings = new Button(this);
        recordings.setText("Recordings");
        recordings.setOnClickListener(v -> startActivity(
                new android.content.Intent(this, RecordingsActivity.class)));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = pad;
        root.addView(recordings, rlp);

        refresh = new Button(this);
        refresh.setText("Refresh");
        refresh.setOnClickListener(v -> load());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad;
        root.addView(refresh, lp);

        // no load() here: onResume follows at once, and two scans ran side by side,
        // both writing the summary cache
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
    }

    /** Read the folder off the main thread, then draw what it found. */
    private void load() {
        // The summaries are derived from the data: if the data has changed, they are gone
        // before the scan can use them.
        Dataset.check(this, getSharedPreferences("mileposts", MODE_PRIVATE));
        summary.setText("Reading recordings…");
        refresh.setEnabled(false);
        new Thread(() -> {
            GpxLibrary.Scan scan;
            GpxLibrary.Totals totals;
            try {
                scan = GpxLibrary.scan(this,
                        getSharedPreferences("mileposts", MODE_PRIVATE));
                totals = GpxLibrary.total(scan.recordings);
            } catch (Exception e) {
                ui.post(() -> {
                    summary.setText("Could not read the recordings: " + e.getMessage());
                    refresh.setEnabled(true);
                });
                return;
            }
            ui.post(() -> show(scan, totals));
        }, "stats").start();
    }

    private void show(GpxLibrary.Scan scan, GpxLibrary.Totals t) {
        // drop everything below the refresh button, then redraw
        while (root.getChildCount() > 2) root.removeViewAt(2);
        refresh.setEnabled(true);

        if (t.files == 0) {
            summary.setText("Nothing to count in " + scan.source + ".\n\n"
                    + (scan.note.isEmpty() ? "Save a recording, then refresh." : scan.note));
            return;
        }
        summary.setText(String.format(Locale.UK,
                "%d recordings from %s · %,d points · %d read, %d remembered",
                t.files, scan.source, (long) t.points, scan.parsed, scan.cached));

        card("Distance", String.format(Locale.UK, "%,.0f miles", t.km * 0.621371),
                String.format(Locale.UK, "%,.0f km · average %,.1f miles a recording",
                        t.km, t.km * 0.621371 / Math.max(t.files, 1)));

        card("Time on the move", String.format(Locale.UK, "%,.1f hours",
                        t.totalSeconds / 3600.0),
                String.format(Locale.UK, "%,.1f hours of recordings · %,d stops",
                        t.hours, t.stops));

        card("Fastest sustained (1 mile)", String.format(Locale.UK, "%,.1f mph", t.maxMph),
                t.maxMphName.isEmpty() ? "" : "on " + t.maxMphName);


        card("Places", String.format(Locale.UK, "%,d stations · %,d junctions",
                        t.uniqueStations, t.uniqueJunctions),
                "counted once each, however often they were passed");

        ranked("Most passed junctions", t.junctionVisits, "passes");
        ranked("Most visited stations", t.stationVisits, "visits");

        if (t.longestStopSeconds > 0) {
            card("Longest stand", seconds(t.longestStopSeconds),
                    (t.longestStopName.isEmpty() ? "" : t.longestStopName)
                            + (t.longestStopRecording.isEmpty() ? ""
                            : "\non " + t.longestStopRecording));
        }

        locoDistanceCard(t);
        ranked("Locomotives", t.locoCounts, "recordings");
        ranked("Headcodes", t.headcodes, "recordings");
        ranked("Most travelled routes", t.routes, "recordings");

        if (!t.kmByMonth.isEmpty()) {
            LinearLayout c = card("Distance by month", "", "");
            double max = 0;
            for (double v : t.kmByMonth.values()) max = Math.max(max, v);

            java.text.SimpleDateFormat key = new java.text.SimpleDateFormat("yyyy-MM", Locale.UK);
            java.text.SimpleDateFormat show = new java.text.SimpleDateFormat("MMM yy", Locale.UK);
            float dp = getResources().getDisplayMetrics().density;

            for (Map.Entry<String, Double> e : t.kmByMonth.entrySet()) {
                String label = e.getKey();
                try {
                    label = show.format(key.parse(e.getKey()));
                } catch (Exception ignored) {
                }

                // label, bar and figure in three fixed columns: a proportional font made
                // the bars start at slightly different places when the text ran on
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(0, (int) (2 * dp), 0, (int) (2 * dp));

                TextView name = new TextView(this);
                name.setText(label);
                name.setTextSize(12f);
                name.setTextColor(0xFFB9C0C7);
                name.setWidth((int) (52 * dp));
                row.addView(name);

                ProgressBar bar = new ProgressBar(this, null,
                        android.R.attr.progressBarStyleHorizontal);
                bar.setMax(1000);
                bar.setProgress((int) Math.round(max <= 0 ? 0 : e.getValue() / max * 1000));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        0, (int) (10 * dp), 1f);
                row.addView(bar, blp);

                TextView value = new TextView(this);
                value.setText(String.format(Locale.UK, "%,.0f mi", e.getValue() * 0.621371));
                value.setTextSize(12f);
                value.setTextColor(0xFFB9C0C7);
                value.setGravity(android.view.Gravity.END);
                value.setWidth((int) (64 * dp));
                row.addView(value);

                c.addView(row);
            }
        }
    }

    // ------------------------------------------------------------------ ui bits

    private TextView text(String s, float size, int colour) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(colour);
        root.addView(t);
        return t;
    }

    private LinearLayout card(String title, String value, String note) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(0xFF1C1F24);
        int p = pad;
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(13f);
        t.setTextColor(0xFF9AA1A8);
        card.addView(t);

        if (value != null && !value.isEmpty()) {
            TextView v = new TextView(this);
            v.setText(value);
            v.setTextSize(22f);
            v.setTextColor(0xFFEDEFF2);
            card.addView(v);
        }
        if (note != null && !note.isEmpty()) {
            TextView n = new TextView(this);
            n.setText(note);
            n.setTextSize(12f);
            n.setTextColor(0xFF6B7178);
            card.addView(n);
        }
        root.addView(card, lp);
        return card;
    }

    /**
     * Distance driven by each locomotive, furthest first.
     *
     * <p>Ten to begin with, and the whole list for the asking: a fleet list is long, but it
     * is the number you came to the page for.
     */
    private void locoDistanceCard(GpxLibrary.Totals t) {
        if (t.kmByLoco.isEmpty()) return;

        LinearLayout card = card("Distance driven", "", "");
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        card.addView(rows);

        TextView toggle = new TextView(this);
        toggle.setTextSize(12f);
        toggle.setTextColor(0xFF4DD0E1);
        toggle.setPadding(0, (int) (6 * getResources().getDisplayMetrics().density), 0, 0);
        card.addView(toggle);

        final boolean[] expanded = {false};
        Runnable render = () -> {
            rows.removeAllViews();
            int shown = expanded[0] ? t.kmByLoco.size() : Math.min(10, t.kmByLoco.size());
            fillLocoRows(rows, t, shown);
            if (t.kmByLoco.size() > 10) {
                toggle.setText(expanded[0]
                        ? "Show fewer"
                        : "Show all " + t.kmByLoco.size() + " locomotives");
            } else {
                toggle.setVisibility(android.view.View.GONE);
            }
        };

        Runnable flip = () -> {
            expanded[0] = !expanded[0];
            render.run();
        };
        toggle.setOnClickListener(v -> flip.run());
        card.setOnClickListener(v -> flip.run());
        render.run();
    }

    /** The rows themselves, in three fixed columns so the figures line up. */
    private void fillLocoRows(LinearLayout rows, GpxLibrary.Totals t, int shown) {
        float dp = getResources().getDisplayMetrics().density;
        int i = 0;
        for (java.util.Map.Entry<String, Double> e : t.kmByLoco.entrySet()) {
            if (i >= shown) break;
            i++;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, (int) (3 * dp), 0, (int) (3 * dp));

            TextView rank = new TextView(this);
            rank.setText(i + ".");
            rank.setTextSize(13f);
            rank.setTextColor(0xFF9AA1A8);
            rank.setWidth((int) (22 * dp));
            row.addView(rank);

            TextView name = new TextView(this);
            name.setText(e.getKey());
            name.setTextSize(13f);
            name.setTextColor(i == 1 ? 0xFF4DD0E1 : 0xFFB9C0C7);
            name.setWidth((int) (110 * dp));
            row.addView(name);

            TextView distance = new TextView(this);
            distance.setText(String.format(Locale.UK, "%,.0f miles", e.getValue() * 0.621371));
            distance.setTextSize(13f);
            distance.setTextColor(0xFFB9C0C7);
            distance.setGravity(android.view.Gravity.END);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(distance, dlp);

            rows.addView(row);
        }
    }

    private void ranked(String title, Map<String, Integer> values, String unit) {
        if (values.isEmpty()) return;
        LinearLayout card = card(title, "", "");
        int i = 0;
        for (Map.Entry<String, Integer> e : values.entrySet()) {
            i++;
            TextView row = new TextView(this);
            row.setText(String.format(Locale.UK, "%d. %s — %d %s", i, e.getKey(),
                    e.getValue(), unit));
            row.setTextSize(13f);
            row.setTextColor(i == 1 ? 0xFF4DD0E1 : 0xFFB9C0C7);
            row.setPadding(0, 3, 0, 3);
            card.addView(row);
        }
    }

    private static String seconds(long s) {
        if (s >= 3600) return String.format(Locale.UK, "%d h %02d min", s / 3600, (s % 3600) / 60);
        return String.format(Locale.UK, "%d min", Math.max(1, s / 60));
    }
}
