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

    /** Mirrors MainActivity: the Darwin card belongs to the departures feature. */
    private static final boolean DARWIN_VISIBLE = false;

    private static final int REQ_FOLDER_GPX = 4712;
    private static final int REQ_FOLDER_CSV = 4713;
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


        repairFolderName();
        buildToolsSection(root);
        buildRecordingSection(root);
        buildBatterySection(root);
        buildDataSection(root);

        Button done = new Button(this);
        done.setText("Done");
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        doneLp.topMargin = padPx * 2;
        root.addView(done, doneLp);
        done.setOnClickListener(v -> finish());

        setContentView(scroll);
        // Android 15 draws the window edge to edge, so the screen has to stay clear of the
        // status and navigation bars itself - otherwise the first card sits under the title
        // and the Done button under the gesture bar.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars());
            v.setPadding(padPx, padPx + bars.top, padPx, padPx + bars.bottom);
            return insets;
        });
        // start at the top: a recreated screen kept the previous scroll offset and left
        // the first card clipped under the title
        scroll.post(() -> scroll.scrollTo(0, 0));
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

    /** Which dataset the app is running, so it can be checked rather than assumed. */
    private void buildDataSection(LinearLayout root) {
        String stamp = Dataset.stamp(this);
        int stations = countRows("waypoints_gb.txt", "G01");
        int junctions = countRows("features_gb.txt", "J");

        LinearLayout card = card(root, "Data",
                "The map, the router, the recorder and the statistics all read this one set "
                + "of files. When it changes, everything derived from it is discarded so no "
                + "part of the app is left with an old name.");

        TextView value = new TextView(this);
        value.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        value.setTextColor(0xFFEDEFF2);
        value.setText(String.format(java.util.Locale.UK,
                "Dataset %s\n%,d stations  ·  %,d junctions", stamp, stations, junctions));
        card.addView(value);

        TextView note = new TextView(this);
        note.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        note.setTextColor(0xFF6B7178);
        note.setText("A recording keeps the names it was made with: they are a record of "
                + "that run, not a view of the current map.");
        note.setPadding(0, padPx / 3, 0, 0);
        card.addView(note);
    }

    /** Rows of one kind in an asset, for the summary line. */
    private int countRows(String asset, String kind) {
        int n = 0;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(getAssets().open(asset), "ISO-8859-1"))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.split("\t");
                if (f.length > 2 && (f[0].equals(kind) || (f.length > 5 && f[5].equals(kind)))) n++;
            }
        } catch (Exception ignored) {
        }
        return n;
    }

    /** Whether the system is allowed to throttle this app's location updates. */
    private void buildBatterySection(LinearLayout root) {
        LinearLayout card = card(root, "Battery",
                "Power saving can hold back location updates once the screen is off, which "
                + "leaves gaps in a recording.");

        boolean free = true;
        android.os.PowerManager pm =
                (android.os.PowerManager) getSystemService(android.content.Context.POWER_SERVICE);
        if (pm != null && android.os.Build.VERSION.SDK_INT >= 23) {
            free = pm.isIgnoringBatteryOptimizations(getPackageName());
        }

        TextView state = new TextView(this);
        state.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        state.setTextColor(free ? 0xFF4DD0E1 : 0xFFFFB74D);
        state.setText(free ? "Unrestricted - good" : "Restricted - recordings may have gaps");
        state.setPadding(0, 0, 0, padPx / 2);
        card.addView(state);

        Button allow = button(card, "Allow unrestricted");
        allow.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try {
                    startActivity(new android.content.Intent(
                            android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** Display and the tools that used to sit in the map's overflow menu. */
    private void buildToolsSection(LinearLayout root) {
        LinearLayout card = card(root, "Display", null);

        CheckBox chainage = new CheckBox(this);
        chainage.setText("Mileage in decimal");
        chainage.setChecked(prefs.getBoolean("decimalMiles", false));
        chainage.setOnCheckedChangeListener((v, c) ->
                prefs.edit().putBoolean("decimalMiles", c).apply());
        card.addView(chainage);

        LinearLayout tools = card(root, "Tools", null);
        toolButton(tools, "Fish Audio voice", "fish");
        toolButton(tools, "Simulate run", "simulate");
        toolButton(tools, "Train length", "trainlength");
    }

    /** A button that asks the map screen to open one of its dialogs. */
    private void toolButton(LinearLayout card, String label, final String tool) {
        Button b = button(card, label);
        b.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(this, MainActivity.class);
            i.putExtra("open", tool);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            startActivity(i);
            finish();
        });
    }

    private void buildRecordingSection(LinearLayout root) {
        LinearLayout card = card(root, "Recording",
                "Where files are saved. Each can be left at its default.");

        folderRow(card, "GPX folder", "Downloads/Railway Toolkit (default)",
                "gpxFolderUri", "gpxFolderName", REQ_FOLDER_GPX);

        Button stats = button(card, "Statistics");
        stats.setOnClickListener(v -> startActivity(
                new android.content.Intent(this, StatsActivity.class)));
        folderRow(card, "CSV folder", "the app's own folder (default)",
                "csvFolderUri", "csvFolderName", REQ_FOLDER_CSV);
    }

    /** One "current location, choose, reset" group. */
    private void folderRow(LinearLayout card, String title, final String defaultLabel,
                           final String uriKey, final String nameKey, final int request) {
        label(card, title);
        final TextView current = new TextView(this);
        current.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        current.setTextColor(0xFF9AA1A8);
        current.setPadding(0, 0, 0, padPx / 2);
        String stored = prefs.getString(nameKey, "");
        current.setText(stored == null || stored.isEmpty() ? defaultLabel : stored);
        card.addView(current);

        Button choose = button(card, "Choose folder");
        choose.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(
                    android.content.Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try {
                startActivityForResult(i, request);
            } catch (Exception e) {
                current.setText("This device has no folder picker.");
            }
        });

        Button reset = button(card, "Use default instead");
        reset.setOnClickListener(v -> {
            prefs.edit().remove(uriKey).remove(nameKey).apply();
            current.setText(defaultLabel);
        });
    }

    /** A chosen folder is stored against whichever row asked for it. */
    @Override
    protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        String uriKey, nameKey;
        if (request == REQ_FOLDER_GPX) {
            uriKey = "gpxFolderUri";
            nameKey = "gpxFolderName";
        } else if (request == REQ_FOLDER_CSV) {
            uriKey = "csvFolderUri";
            nameKey = "csvFolderName";
        } else {
            return;
        }
        android.net.Uri uri = data.getData();
        if (uri == null) return;
        try {
            // keep the permission across restarts, or the folder is only usable this run
            getContentResolver().takePersistableUriPermission(uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        prefs.edit()
                .putString(uriKey, uri.toString())
                .putString(nameKey, folderLabel(uri))
                .apply();
        recreate();          // redraw so the new choice is shown
    }

    /**
     * A folder name a person would recognise.
     *
     * The tree URI carries an opaque document id - Google Drive's look like
     * "acc=1;doc=encoded=..." - so the useful name has to be asked of the provider rather
     * than read off the URI. A local folder usually answers with its own name; Drive
     * answers with the folder's title ("My Drive", "GPX Logs").
     */
    private String folderLabel(android.net.Uri uri) {
        try {
            String treeDoc = android.provider.DocumentsContract.getTreeDocumentId(uri);
            android.net.Uri doc = android.provider.DocumentsContract
                    .buildDocumentUriUsingTree(uri, treeDoc);
            try (android.database.Cursor c = getContentResolver().query(doc,
                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String name = c.getString(0);
                    if (name != null && !name.trim().isEmpty()) return name.trim();
                }
            }
        } catch (Exception ignored) {
        }
        // fall back to the last path segment, but never to an encoded document id
        String path = uri.getLastPathSegment();
        if (path == null) return "Selected folder";
        int colon = path.indexOf(':');
        String tail = colon >= 0 ? path.substring(colon + 1) : path;
        if (tail.isEmpty() || tail.contains("doc=encoded=") || tail.startsWith("acc=")) {
            return "Selected folder";
        }
        int slash = tail.lastIndexOf('/');
        return slash >= 0 ? tail.substring(slash + 1) : tail;
    }

    /** Re-resolve a stored name that was captured as a raw document id. */
    private void repairFolderName() {
        repairFolderName("gpxFolderUri", "gpxFolderName");
        repairFolderName("csvFolderUri", "csvFolderName");
    }

    private void repairFolderName(String uriKey, String nameKey) {
        String stored = prefs.getString(nameKey, "");
        String uri = prefs.getString(uriKey, "");
        if (uri.isEmpty()) return;
        boolean ugly = stored == null || stored.isEmpty()
                || stored.contains("document/") || stored.contains("doc=encoded=")
                || stored.startsWith("acc=") || stored.contains("%3D");
        if (!ugly) return;
        String name = folderLabel(android.net.Uri.parse(uri));
        prefs.edit().putString(nameKey, name).apply();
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
