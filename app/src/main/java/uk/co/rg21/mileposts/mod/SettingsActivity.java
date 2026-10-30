package uk.co.rg21.mileposts.mod;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;

public class SettingsActivity extends Activity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        final SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = 32;
        root.setPadding(pad, pad, pad, pad);

        TextView datasetLabel = new TextView(this);
        datasetLabel.setText("Dataset");
        datasetLabel.setTextSize(18f);
        root.addView(datasetLabel);

        final ArrayList<String> names = new ArrayList<>();
        try {
            for (String f : getAssets().list("")) {
                if (f.startsWith("linedata") && f.endsWith(".txt")) names.add(f);
            }
        } catch (Exception ignored) {
        }
        Collections.sort(names);

        ListView list = new ListView(this);
        list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, names));
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        String current = prefs.getString("dataset", "linedata_gb.txt");
        int idx = names.indexOf(current);
        if (idx >= 0) list.setItemChecked(idx, true);
        list.setOnItemClickListener((parent, view, position, id) ->
                prefs.edit().putString("dataset", names.get(position)).apply());
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView filterLabel = new TextView(this);
        filterLabel.setText("Waypoint filter");
        filterLabel.setTextSize(16f);
        filterLabel.setPadding(0, 24, 0, 8);
        root.addView(filterLabel);

        final ArrayList<String> codes = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();
        codes.add("");
        labels.add("All");
        for (String[] g : readGroups(current)) {
            codes.add(g[0]);
            labels.add(g[1]);
        }

        Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        String currentFilter = prefs.getString("filter", "");
        int fi = codes.indexOf(currentFilter);
        if (fi > 0) spinner.setSelection(fi);
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view, int position, long id) {
                prefs.edit().putString("filter", codes.get(position)).apply();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });
        root.addView(spinner);

        CheckBox markers = new CheckBox(this);
        markers.setText("Distance markers");
        markers.setChecked(prefs.getBoolean("markers", true));
        markers.setOnCheckedChangeListener((v, c) -> prefs.edit().putBoolean("markers", c).apply());
        root.addView(markers);

        CheckBox wptDist = new CheckBox(this);
        wptDist.setText("Waypoint distance");
        wptDist.setChecked(prefs.getBoolean("wptdist", true));
        wptDist.setOnCheckedChangeListener((v, c) -> prefs.edit().putBoolean("wptdist", c).apply());
        root.addView(wptDist);

        Button done = new Button(this);
        done.setText("Done");
        done.setOnClickListener(v -> finish());
        root.addView(done);

        setContentView(root);
    }

    /** Reads "#G01<TAB>label" headers from the waypoint asset of the selected dataset. */
    private ArrayList<String[]> readGroups(String dataset) {
        ArrayList<String[]> out = new ArrayList<>();
        String file = "waypoints_" + dataset.split("_")[1];
        try (BufferedReader r = new BufferedReader(new InputStreamReader(getAssets().open(file), "ISO-8859-1"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("#G")) {
                    String[] f = line.split("\t");
                    if (f.length >= 2) out.add(new String[]{f[0].substring(1), f[1]});
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
