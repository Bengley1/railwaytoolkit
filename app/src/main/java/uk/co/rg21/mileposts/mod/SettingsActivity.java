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

        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f);
        title.setTextColor(0xFFEDEFF2);
        title.setPadding(0, 0, 0, padPx);
        root.addView(title);

        buildDatasetSection(root);
        repairFolderName();
        buildDisplaySection(root);
        buildRecordingSection(root);
        if (DARWIN_VISIBLE) buildDarwinSection(root);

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

    /**
     * Darwin (National Rail Enquiries) access.
     *
     * These are the S3 keys from the My Feeds page - separate from the Network Rail
     * credentials, which cover the older feeds. The button proves the keys work and says
     * how many TIPLOC entries the reference file yielded.
     */
    private void buildDarwinSection(LinearLayout root) {
        LinearLayout card = card(root, "Darwin timetable",
                "S3 access key and secret from your National Rail Data Portal "
                        + "\u201cMy Feeds\u201d page. Used for timetable and TIPLOC data.");

        label(card, "Access key");
        final EditText key = field(card, "access key",
                prefs.getString("darwinKey", ""), false);
        key.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) {
                prefs.edit().putString("darwinKey", s.toString().trim()).apply();
            }
        });

        label(card, "Secret key");
        final EditText secret = field(card, "secret key",
                prefs.getString("darwinSecret", ""), true);
        secret.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) {
                prefs.edit().putString("darwinSecret", s.toString()).apply();
            }
        });

        final TextView status = new TextView(this);
        status.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        status.setTextColor(0xFF9AA1A8);
        status.setPadding(0, padPx / 2, 0, 0);
        card.addView(status);

        final Button test = button(card, "Test Darwin");
        test.setOnClickListener(v -> {
            String k = prefs.getString("darwinKey", "").trim();
            String s = prefs.getString("darwinSecret", "");
            if (k.isEmpty() || s.isEmpty()) {
                status.setTextColor(0xFFFF9E9E);
                status.setText("Enter the access key and secret first.");
                return;
            }
            status.setTextColor(0xFF9AA1A8);
            status.setText("Contacting Darwin\u2026");
            test.setEnabled(false);
            new Thread(() -> {
                String err = null;
                int n = 0;
                try {
                    n = new DarwinS3(getFilesDir()).refresh(k, s);
                } catch (Exception e) {
                    err = e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage());
                }
                final String e2 = err;
                final int count = n;
                runOnUiThread(() -> {
                    test.setEnabled(true);
                    if (e2 != null) {
                        status.setTextColor(0xFFFF9E9E);
                        status.setText(e2);
                    } else {
                        status.setTextColor(0xFF9FE39F);
                        status.setText("Reference data loaded: " + count + " locations.");
                    }
                });
            }, "darwin-ref").start();
        });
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


    /**
     * Where recordings are saved.
     *
     * Two destinations, chosen the same way: the GPX, which is meant to be shared, and the
     * CSV, which is a working record. Each is a folder picker, because a persistable tree
     * permission is the only way Android lets an app write outside its own storage.
     */
    private void buildRecordingSection(LinearLayout root) {
        LinearLayout card = card(root, "Recording",
                "Where files are saved. Each can be left at its default.");

        folderRow(card, "GPX folder", "Downloads/Railway Toolkit (default)",
                "gpxFolderUri", "gpxFolderName", REQ_FOLDER_GPX);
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
