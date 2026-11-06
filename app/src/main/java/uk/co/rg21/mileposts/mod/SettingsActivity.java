package uk.co.rg21.mileposts.mod;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.app.Activity;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;

/**
 * Settings.
 *
 * <p>Everything is inside a ScrollView and every section is a card, because the previous
 * version was a bare LinearLayout: the fields ran off the bottom of the screen, the
 * keyboard covered them, and there was no way to scroll to anything.
 */
public class SettingsActivity extends Activity {

    private SharedPreferences prefs;
    private int padPx;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        padPx = Math.round(16f * getResources().getDisplayMetrics().density);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF101214);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(padPx, padPx, padPx, padPx);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f);
        title.setTextColor(0xFFEDEFF2);
        title.setPadding(0, 0, 0, padPx);
        root.addView(title);

        buildDatasetSection(root);
        buildDisplaySection(root);
        buildNetworkSection(root);

        Button done = new Button(this);
        done.setText("Done");
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        doneLp.topMargin = padPx * 2;
        root.addView(done, doneLp);
        done.setOnClickListener(v -> finish());

        setContentView(scroll);
    }

    // ---------------------------------------------------------------- sections

    private LinearLayout card(LinearLayout parent, String heading, String note) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(0xFF1A1E22);
        card.setPadding(padPx, padPx, padPx, padPx);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = padPx;
        parent.addView(card, lp);

        TextView h = new TextView(this);
        h.setText(heading);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        h.setTextColor(0xFFEDEFF2);
        card.addView(h);

        if (note != null) {
            TextView n = new TextView(this);
            n.setText(note);
            n.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            n.setTextColor(0xFF9AA1A8);
            n.setPadding(0, padPx / 3, 0, padPx / 2);
            card.addView(n);
        }
        return card;
    }

    private TextView label(LinearLayout card, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        t.setTextColor(0xFFC7CDD3);
        t.setPadding(0, padPx / 2, 0, padPx / 6);
        card.addView(t);
        return t;
    }

    private EditText field(LinearLayout card, String hint, String value, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        e.setPadding(padPx, padPx / 2, padPx, padPx / 2);
        if (password) {
            e.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        card.addView(e, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private Button button(LinearLayout card, String text) {
        Button b = new Button(this);
        b.setText(text);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = padPx / 2;
        card.addView(b, lp);
        return b;
    }

    // ---------------------------------------------------------------- cards

    private void buildDatasetSection(LinearLayout root) {
        LinearLayout card = card(root, "Dataset", "Which network the map draws.");
        ArrayList<String> names = new ArrayList<>();
        try {
            for (String f : getAssets().list("")) {
                if (f.startsWith("linedata_") && f.endsWith(".txt")) {
                    names.add(f);
                }
            }
        } catch (Exception ignored) {
        }
        java.util.Collections.sort(names);
        if (names.isEmpty()) names.add("linedata_gb.txt");

        Spinner spinner = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, names);
        spinner.setAdapter(ad);
        String current = prefs.getString("dataset", "linedata_gb.txt");
        int sel = names.indexOf(current);
        spinner.setSelection(sel < 0 ? 0 : sel);
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int pos, long id) {
                prefs.edit().putString("dataset", names.get(pos)).apply();
            }
            public void onNothingSelected(android.widget.AdapterView<?> p) {
            }
        });
        card.addView(spinner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildDisplaySection(LinearLayout root) {
        LinearLayout card = card(root, "Map", null);

        CheckBox markers = new CheckBox(this);
        markers.setText("Distance markers");
        markers.setChecked(prefs.getBoolean("markers", true));
        markers.setOnCheckedChangeListener((v, c) -> prefs.edit().putBoolean("markers", c).apply());
        card.addView(markers);

        CheckBox wptDist = new CheckBox(this);
        wptDist.setText("Waypoint distance");
        wptDist.setChecked(prefs.getBoolean("wptdist", true));
        wptDist.setOnCheckedChangeListener((v, c) -> prefs.edit().putBoolean("wptdist", c).apply());
        card.addView(wptDist);
    }

    private void buildNetworkSection(LinearLayout root) {
        final LinearLayout card = card(root, "Network Rail open data",
                "Sign-in for publicdatafeeds.networkrail.co.uk. Needed for live train "
                        + "positions and running times.");

        label(card, "Username");
        final EditText user = field(card, "your portal email",
                prefs.getString("nrodUser", ""), false);
        user.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) {
                prefs.edit().putString("nrodUser", s.toString().trim()).apply();
            }
        });

        label(card, "Password");
        final EditText pass = field(card, "your portal password",
                prefs.getString("nrodPass", ""), true);
        pass.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) {
                prefs.edit().putString("nrodPass", s.toString()).apply();
            }
        });

        final TextView status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        status.setTextColor(0xFF9AA1A8);
        status.setPadding(0, padPx / 2, 0, 0);
        card.addView(status);

        final Button test = button(card, "Test connection");
        final NrodClient[] client = new NrodClient[1];
        final int[] received = {0};
        test.setOnClickListener(v -> {
            String u = prefs.getString("nrodUser", "").trim();
            String p = prefs.getString("nrodPass", "");
            if (u.isEmpty() || p.isEmpty()) {
                status.setTextColor(0xFFFF9E9E);
                status.setText("Enter the username and password first.");
                return;
            }
            status.setTextColor(0xFF9AA1A8);
            status.setText("Connecting\u2026");
            test.setEnabled(false);
            received[0] = 0;

            client[0] = new NrodClient(new NrodClient.Listener() {
                @Override public void onStatus(String m) {
                    runOnUiThread(() -> status.setText(m));
                }
                @Override public void onMessage(String dest, String body) {
                    received[0]++;
                }
                @Override public void onError(String m) {
                    runOnUiThread(() -> {
                        status.setTextColor(0xFFFF9E9E);
                        status.setText(m);
                    });
                }
            });
            client[0].connect(NrodClient.DEFAULT_HOST, NrodClient.DEFAULT_PORT, u, p,
                    NrodClient.TOPIC_MOVEMENTS);

            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                if (client[0] != null) {
                    boolean running = client[0].isRunning();
                    client[0].close();
                    client[0] = null;
                }
                test.setEnabled(true);
                status.setTextColor(received[0] > 0 ? 0xFF9FE39F : 0xFFFFCE7E);
                status.setText(received[0] > 0
                        ? "Connected. " + received[0] + " movements received."
                        : "Connected, but nothing arrived in 15 seconds. "
                          + "Check the account has live feed access.");
            }, 15000L);
        });
    }

    /** Reads "#G01<TAB>label" headers from the waypoint asset of the selected dataset. */
    private ArrayList<String[]> readGroups(String dataset) {
        ArrayList<String[]> out = new ArrayList<>();
        String file = "waypoints_" + dataset.split("_")[1];
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(getAssets().open(file), "ISO-8859-1"))) {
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
