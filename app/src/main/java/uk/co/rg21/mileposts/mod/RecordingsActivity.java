package uk.co.rg21.mileposts.mod;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * The recordings the statistics are gathered from, with the means to correct or remove one.
 *
 * <p>A recording's title is also its file name, and it carries the headcode and traction in
 * the metadata. Editing those rewrites the file, so the folder and the statistics agree with
 * what was intended; deleting removes the file, and the next scan simply does not see it.
 */
public class RecordingsActivity extends Activity {

    private LinearLayout root;
    private TextView summary;
    private int pad;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Recordings");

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

        summary = new TextView(this);
        summary.setText("Reading recordings…");
        summary.setTextSize(13f);
        summary.setTextColor(0xFF9AA1A8);
        root.addView(summary);

        Button refresh = new Button(this);
        refresh.setText("Refresh");
        refresh.setOnClickListener(v -> load());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad;
        root.addView(refresh, lp);

        load();
    }

    private void load() {
        summary.setText("Reading recordings…");
        new Thread(() -> {
            GpxLibrary.Scan scan;
            try {
                scan = GpxLibrary.scan(this,
                        getSharedPreferences("mileposts", MODE_PRIVATE));
            } catch (Exception e) {
                ui.post(() -> summary.setText("Could not read the folder: " + e.getMessage()));
                return;
            }
            ui.post(() -> show(scan));
        }, "recordings").start();
    }

    private void show(GpxLibrary.Scan scan) {
        while (root.getChildCount() > 2) root.removeViewAt(2);

        summary.setText(String.format(Locale.UK, "%d recordings in %s",
                scan.recordings.size(), scan.source));
        if (!scan.note.isEmpty()) {
            // a stale folder looks exactly like a correct one, so say when the app cannot
            // promise the list is current
            summary.setText(summary.getText() + "\n\n" + scan.note);
        }
        if (scan.recordings.isEmpty()) {
            return;
        }

        List<GpxLibrary.Recording> ordered = new java.util.ArrayList<>(scan.recordings);
        ordered.sort((a, b) -> Long.compare(b.startMs, a.startMs));    // newest first

        for (GpxLibrary.Recording r : ordered) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundColor(0xFF1C1F24);
            card.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = pad / 2;

            TextView title = new TextView(this);
            title.setText(r.name);
            title.setTextSize(13f);
            title.setTextColor(0xFFEDEFF2);
            card.addView(title);

            TextView detail = new TextView(this);
            detail.setText(String.format(Locale.UK, "%s · %.0f miles · %d points · %s",
                    new java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.UK)
                            .format(new java.util.Date(r.startMs)),
                    r.km * 0.621371, r.points,
                    r.headcode.isEmpty() ? "no headcode" : r.headcode));
            detail.setTextSize(11f);
            detail.setTextColor(0xFF6B7178);
            card.addView(detail);

            LinearLayout buttons = new LinearLayout(this);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            Button edit = new Button(this);
            edit.setText("Edit");
            edit.setOnClickListener(v -> edit(r));
            Button delete = new Button(this);
            delete.setText("Delete");
            delete.setOnClickListener(v -> confirmDelete(r));
            buttons.addView(edit);
            buttons.addView(delete);
            card.addView(buttons);

            root.addView(card, lp);
        }
    }

    /** Start, end, headcode and traction out of a title. */
    private String[] parts(GpxLibrary.Recording r) {
        String name = r.name.endsWith(".gpx")
                ? r.name.substring(0, r.name.length() - 4) : r.name;
        String[] f = name.split(" - ", -1);
        String route = f.length > 1 ? f[1] : "";
        String start = route, end = "";
        int to = route.indexOf(" to ");
        if (to > 0) {
            start = route.substring(0, to);
            end = route.substring(to + 4);
        }
        return new String[]{start, end,
                f.length > 2 ? f[2] : "",
                f.length > 3 ? f[3] : ""};
    }

    private void edit(GpxLibrary.Recording r) {
        String[] p = parts(r);
        String loco1 = p[3], loco2 = "";
        int plus = p[3].indexOf(" + ");
        if (plus > 0) {
            loco1 = p[3].substring(0, plus).trim();
            loco2 = p[3].substring(plus + 3).trim();
        }

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(pad, pad, pad, pad);
        EditText from = field(form, "From", p[0]);
        EditText to = field(form, "To", p[1]);
        EditText headcode = field(form, "Headcode", p[2]);
        EditText l1 = field(form, "Locomotive 1", loco1);
        EditText l2 = field(form, "Locomotive 2", loco2);

        new AlertDialog.Builder(this)
                .setTitle("Edit recording")
                .setView(form)
                .setPositiveButton("Save", (d, w) -> save(r, from, to, headcode, l1, l2))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText field(LinearLayout form, String hint, String value) {
        TextView label = new TextView(this);
        label.setText(hint);
        label.setTextSize(11f);
        label.setTextColor(0xFF9AA1A8);
        form.addView(label);
        EditText e = new EditText(this);
        e.setText(value);
        e.setTextSize(14f);
        form.addView(e);
        return e;
    }

    private void save(GpxLibrary.Recording r, EditText from, EditText to,
                      EditText headcode, EditText l1, EditText l2) {
        String start = from.getText().toString().trim();
        String end = to.getText().toString().trim();
        if (start.isEmpty() || end.isEmpty()) {
            new AlertDialog.Builder(this).setMessage("From and To cannot be empty.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        new Thread(() -> {
            String error = null;
            try {
                GpxLibrary.retitle(this,
                        getSharedPreferences("mileposts", MODE_PRIVATE), r,
                        start, end, headcode.getText().toString(),
                        l1.getText().toString(), l2.getText().toString());
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String msg = error;
            ui.post(() -> {
                if (msg != null) {
                    new AlertDialog.Builder(this).setMessage("Could not save: " + msg)
                            .setPositiveButton("OK", null).show();
                }
                load();
            });
        }, "retitle").start();
    }

    private void confirmDelete(GpxLibrary.Recording r) {
        new AlertDialog.Builder(this)
                .setTitle("Delete recording?")
                .setMessage(r.name + "\n\nThis removes the file, and its statistics with it.")
                .setPositiveButton("Delete", (d, w) -> new Thread(() -> {
                    GpxLibrary.delete(this, r);
                    ui.post(this::load);
                }, "delete").start())
                .setNegativeButton("Cancel", null)
                .show();
    }
}
