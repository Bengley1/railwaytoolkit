package uk.co.rg21.mileposts.mod;

import android.Manifest;
import android.app.AlertDialog;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;

/**
 * The bench for the signal detector.
 *
 * <p>Plays nothing and decides nothing on its own behalf: it shows what the microphone is
 * hearing, reports each candidate with a confidence, keeps a copy of the sound, and where it
 * is unsure it asks which of the two tones it was. That is the whole point of this stage - to
 * collect labelled samples and see the detector's own numbers beside them, so the thresholds
 * can be set from evidence.
 */
public class SignalTestActivity extends android.app.Activity implements SignalAudio.Listener {

    private static final int REQ_MIC = 9001;

    private SignalAudio audio;
    private TextView status, place, levelView, statsView;
    private ProgressBar clearBar, warningBar;
    private LinearLayout log;
    private Button listenBtn;

    private final ArrayList<SignalAudio.Event> events = new ArrayList<>();
    private RailData data;
    private LocationManager lm;
    private Locator.Pos lastPos;
    private long lastFixMs;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Signal sounds");

        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * dp);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF14161A);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars());
            v.setPadding(pad, pad + bars.top, pad, pad + bars.bottom);
            return insets;
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        status = text(root, "Not listening", 16f, 0xFFEDEFF2);
        place = text(root, "Where: waiting for a location", 13f, 0xFF9AA1A8);

        levelView = text(root, "low --   mid --   high --", 13f, 0xFF9AA1A8);
        statsView = text(root, "floor --", 12f, 0xFF6B7178);

        clearBar = meter(root, "Level now (10 dB triggers)", 0xFF4DD0E1);
        warningBar = meter(root, "Highest since start", 0xFFFFB74D);

        listenBtn = new Button(this);
        listenBtn.setText("Start listening");
        listenBtn.setOnClickListener(v -> toggleListening());
        root.addView(listenBtn, lp(pad, 0));

        // Press AFTER the sound: the microphone is always running, and this keeps the
        // two seconds that have just gone - so the sample carries the sound itself.
        text(root, "The detector listens for a burst of 2.5-8 kHz energy standing 10 dB\n"
                 + "above the cab's noise - measured from your own recordings.", 12f, 0xFF9AA1A8);
        text(root, "Hear a sound, then press which one it was:", 13f, 0xFF9AA1A8);

        LinearLayout captures = new LinearLayout(this);
        captures.setOrientation(LinearLayout.HORIZONTAL);
        Button clearSample = new Button(this);
        clearSample.setText("That was CLEAR");
        clearSample.setOnClickListener(v -> capture(SignalAudio.CLEAR, "clear"));
        Button warnSample = new Button(this);
        warnSample.setText("That was WARNING");
        warnSample.setOnClickListener(v -> capture(SignalAudio.WARNING, "warn"));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        captures.addView(clearSample, half);
        captures.addView(warnSample, half);
        root.addView(captures, lp(pad, 0));

        Button other = new Button(this);
        other.setText("That was something else");
        other.setOnClickListener(v -> capture("Other", "other"));
        root.addView(other, lp(pad, 0));

        Button export = new Button(this);
        export.setText("Copy samples to Downloads");
        export.setOnClickListener(v -> {
            int n = SignalAudio.exportAll(this);
            status.setText(n + " sample" + (n == 1 ? "" : "s")
                    + " copied to Download/Railway Toolkit/signals");
        });
        root.addView(export, lp(pad, 0));

        text(root, "Detected", 15f, 0xFFEDEFF2);
        log = new LinearLayout(this);
        log.setOrientation(LinearLayout.VERTICAL);
        root.addView(log);

        text(root, "Samples are kept in the app's files under signals/, named for what you\n"
                 + "said they were. The spoken announcements are switched off while this\n"
                 + "screen listens.", 12f, 0xFF6B7178);

        // PIS must not talk over the thing we are listening for
        getSharedPreferences("mileposts", MODE_PRIVATE).edit()
                .putBoolean("pis", false).apply();

        if (!SignalAudio.canRecord(this)) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        }
        audio = new SignalAudio(this, this);
        startLocation();
        loadData();
    }

    private void loadData() {
        new Thread(() -> {
            try {
                data = RailData.load(this, "linedata_gb.txt");
            } catch (Exception ignored) {
            }
        }, "signal-data").start();
    }

    private void startLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (lm == null) return;
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener);
        } catch (Exception ignored) {
        }
    }

    private final LocationListener listener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            lastFixMs = System.currentTimeMillis();
            if (data == null) return;
            double[] xy = Projection.toGrid(data.projection, loc.getLongitude(), loc.getLatitude());
            if (xy == null) return;
            lastPos = Locator.locateXY(data, (float) xy[0], (float) xy[1]);
            if (lastPos != null && lastPos.valid) {
                runOnUiThread(() -> place.setText(String.format("Where: %s %.2f miles",
                        lastPos.line, lastPos.dist)));
            }
        }

        @Override public void onStatusChanged(String p, int s, Bundle b) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    private void toggleListening() {
        if (audio.isRunning()) {
            audio.stop();
            listenBtn.setText("Start listening");
            status.setText("Stopped");
        } else {
            if (!SignalAudio.canRecord(this)) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                return;
            }
            audio.start();
            listenBtn.setText("Stop listening");
            status.setText(audio.isRunning() ? "Listening" : "Could not start");
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] p, int[] grant) {
        super.onRequestPermissionsResult(request, p, grant);
        if (request == REQ_MIC && grant.length > 0
                && grant[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            status.setText("Microphone allowed - press Start listening");
        }
    }

    /** Keep the last two seconds, labelled with what the user says it was. */
    private void capture(String kind, String fileTag) {
        if (audio == null || !audio.isRunning()) {
            status.setText("Start listening first");
            return;
        }
        String name = audio.saveClip(fileTag);
        addLog(System.currentTimeMillis(), kind + " (by hand)", 1f, 0, 0, 0, name);
        status.setText("Saved a " + kind + " sample");
    }

    // ------------------------------------------------------------------ callbacks

    @Override
    public void onLevel(float floorDb, float marginDb, float lowDb, float midDb, float hiDb) {
        ui.post(() -> {
            // margin is the number that matters: how far the high band has risen above the
            // cab's own noise. 10 dB is the trigger.
            levelView.setText(String.format(
                    "low %.0f   mid %.0f   high %.0f dB",
                    lowDb, midDb, hiDb));
            int pct = Math.max(0, Math.min(100, (int) (marginDb * 100 / 25)));
            clearBar.setProgress(pct);
            statsView.setText(audio == null ? "" : audio.samples.line());
            warningBar.setProgress(Math.max(0, Math.min(100,
                    (int) (audio.samples.peakMarginDb * 100 / 25))));
        });
    }

    @Override
    public void onDetected(SignalAudio.Event e) {
        ui.post(() -> {
            stampPlace(e);
            events.add(e);
            addLog(e.timeMs, e.kind == null ? "unsure" : e.kind, e.confidence,
                    e.durationMs, e.marginDb, e.midDb, e.clip);
            if (e.kind == null) askWhatItWas(e);
        });
    }

    @Override
    public void onError(String message) {
        ui.post(() -> status.setText(message));
    }

    /** Where this one happened, if we have a fix and the line data. */
    private void stampPlace(SignalAudio.Event e) {
        if (lastPos == null || !lastPos.valid) return;
        long age = System.currentTimeMillis() - lastFixMs;
        e.elr = lastPos.line + (age > 5000 ? " (stale)" : "");
        e.mileage = lastPos.dist;
    }

    /** Below the confidence bar we ask, rather than guessing and polluting the record. */
    private void askWhatItWas(SignalAudio.Event e) {
        new AlertDialog.Builder(this)
                .setTitle("What was that?")
                .setMessage(String.format("Heard %d ms, %.0f dB above the noise,"
                                + " confidence %.0f%%.",
                        e.durationMs, e.marginDb, e.confidence * 100))
                .setPositiveButton(SignalAudio.CLEAR, (d, w) -> judged(e, SignalAudio.CLEAR))
                .setNeutralButton(SignalAudio.WARNING, (d, w) -> judged(e, SignalAudio.WARNING))
                .setNegativeButton("Ignore", (d, w) -> judged(e, "Ignored"))
                .show();
    }

    private void judged(SignalAudio.Event e, String kind) {
        e.kind = kind;
        addLog(e.timeMs, kind + " (by hand)", e.confidence, e.durationMs, e.marginDb,
                e.midDb, e.clip);
    }

    // ------------------------------------------------------------------ ui bits

    private TextView text(LinearLayout root, String s, float size, int colour) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(colour);
        t.setPadding(0, (int) (6 * getResources().getDisplayMetrics().density), 0, 0);
        root.addView(t);
        return t;
    }

    private ProgressBar meter(LinearLayout root, String label, int colour) {
        text(root, label, 13f, colour);
        ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.setMax(100);
        root.addView(p, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (10 * getResources().getDisplayMetrics().density)));
        return p;
    }

    private LinearLayout.LayoutParams lp(int pad, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top == 0 ? pad : top;
        return p;
    }

    private void addLog(long when, String what, float confidence, int durationMs,
                        float hz, float db, String clip) {
        String time = android.text.format.DateFormat.format("HH:mm:ss", when).toString();
        String line = String.format("%s  %s  %.0f%%", time, what, confidence * 100);
        if (durationMs > 0) line += String.format("  %d ms  %.0f dB margin  mid %.0f",
                durationMs, hz, db);
        if (clip != null) line += "  " + clip;
        TextView t = new TextView(this);
        t.setText(line);
        t.setTextSize(12f);
        t.setTextColor(0xFFB9C0C7);
        t.setPadding(0, 4, 0, 4);
        log.addView(t, 0);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (lm != null) {
            try {
                lm.removeUpdates(listener);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startLocation();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (audio != null) audio.stop();
    }
}
