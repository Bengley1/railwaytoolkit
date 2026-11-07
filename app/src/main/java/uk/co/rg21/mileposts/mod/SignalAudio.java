package uk.co.rg21.mileposts.mod;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Listens for the AWS bell and horn, and keeps a recording of everything it finds.
 *
 * <p>Written against recordings taken from cab footage rather than against a description of
 * the sounds. In every one of those, the AWS announced itself the same way: a burst of energy
 * in the 2.5-8 kHz band, 12 to 19 dB above that band's own floor, lasting 60 to 530 ms. The
 * first version listened at 600-1600 Hz, where the bell has almost nothing, and so never
 * heard it at all.
 *
 * <p>What it measures now is that burst, against a slowly tracked floor, so a noisy cab does
 * not matter - only the rise above the noise does. The two tones separate only weakly in the
 * spectrum, so every detection carries a confidence and an unsure one is asked about rather
 * than asserted.
 */
public final class SignalAudio {

    private static final String TAG = "SignalDbg";

    public static final int SAMPLE_RATE = 16000;
    private static final int BLOCK = 512;                 // 32 ms
    private static final int RING_BLOCKS = 125;           // 4 s of history
    private static final float PRE_SECONDS = 2.0f;

    /** Bands measured from the samples: the burst is high, the horn sits lower. */
    private static final float HI_LOW_HZ = 2500f;
    private static final float HI_HIGH_HZ = 8000f;
    private static final float MID_LOW_HZ = 900f;
    private static final float MID_HIGH_HZ = 2500f;
    private static final float LOW_LOW_HZ = 250f;
    private static final float LOW_HIGH_HZ = 900f;

    /** Rise above the high band's own floor that starts an event. */
    private static final float TRIGGER_DB = 10f;
    private static final int RELEASE_BLOCKS = 3;
    private static final int MIN_EVENT_MS = 50;

    public static final String CLEAR = "AWS Clear";
    public static final String WARNING = "AWS Warning";

    public static final class Event {
        public long timeMs;
        public String kind;                 // null while the detector is unsure
        public float confidence;
        public float marginDb;
        public float lowDb, midDb, hiDb;
        public int durationMs;
        public String clip;
        public String elr;
        public double mileage;
    }

    /** What the detector has seen, for the bench to display. */
    public static final class Stats {
        public int events, detected, rejectedShort;
        public float peakMarginDb;
        public float floorDb = -100f;
        public float lastMarginDb;

        public String line() {
            return String.format("floor %.0f dB, margin %.0f of peak %.0f dB, events %d,"
                            + " detected %d, too short %d",
                    floorDb, lastMarginDb, peakMarginDb, events, detected, rejectedShort);
        }
    }

    public final Stats samples = new Stats();

    public interface Listener {
        void onDetected(Event e);

        void onLevel(float floorDb, float marginDb, float lowDb, float midDb, float hiDb);

        void onError(String message);
    }

    /** Below this we ask what it was rather than deciding. */
    public static final float LOW_CONFIDENCE = 0.62f;

    private final Context ctx;
    private final Listener listener;
    private AudioRecord record;
    private Thread thread;
    private volatile boolean running;

    private final short[][] ring = new short[RING_BLOCKS][BLOCK];
    private int ringAt;
    private int ringFilled;

    private final float[] window = new float[BLOCK];
    private final float[] re = new float[BLOCK];
    private final float[] im = new float[BLOCK];

    /** Slow estimate of the high band when nothing is happening. */
    private float floorDb = -100f;
    private boolean floorInit;

    private boolean inEvent;
    private long eventStartMs;
    private int eventBlocks;
    private float eventMargin, eventLow, eventMid, eventHi, eventLowSum;
    private int quietBlocks;
    private long lastEventMs;

    public SignalAudio(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        for (int i = 0; i < BLOCK; i++) {
            window[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / (BLOCK - 1)));
        }
    }

    public static boolean canRecord(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean isRunning() {
        return running;
    }

    public void start() {
        if (running) return;
        if (!canRecord(ctx)) {
            listener.onError("Microphone permission is not granted");
            return;
        }
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(min, BLOCK * 4 * 2);
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, size);
        } catch (Exception e) {
            listener.onError("Could not open the microphone: " + e.getMessage());
            return;
        }
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            record = null;
            listener.onError("The microphone is busy");
            return;
        }
        running = true;
        record.startRecording();
        thread = new Thread(this::loop, "signal-audio");
        thread.start();
        Log.d(TAG, "listening at " + SAMPLE_RATE + " Hz");
    }

    public void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try {
                t.join(600);
            } catch (InterruptedException ignored) {
            }
        }
        if (record != null) {
            try {
                record.stop();
            } catch (Exception ignored) {
            }
            record.release();
            record = null;
        }
        Log.d(TAG, "stopped listening");
    }

    // ------------------------------------------------------------------ capture

    private void loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        short[] buf = new short[BLOCK];
        while (running) {
            int n = record.read(buf, 0, BLOCK);
            if (n < BLOCK) {
                if (n < 0) {
                    listener.onError("Microphone read failed");
                    break;
                }
                continue;
            }
            pushRing(buf);
            analyse(buf, System.currentTimeMillis());
        }
    }

    private void pushRing(short[] buf) {
        System.arraycopy(buf, 0, ring[ringAt], 0, BLOCK);
        ringAt = (ringAt + 1) % RING_BLOCKS;
        if (ringFilled < RING_BLOCKS) ringFilled++;
    }

    private void analyse(short[] buf, long now) {
        for (int i = 0; i < BLOCK; i++) {
            re[i] = (buf[i] / 32768f) * window[i];
            im[i] = 0f;
        }
        fft(re, im);

        float binHz = (float) SAMPLE_RATE / BLOCK;
        double lowE = 0, midE = 0, hiE = 0;
        for (int i = 1; i < BLOCK / 2; i++) {
            float hz = i * binHz;
            float mag = re[i] * re[i] + im[i] * im[i];
            if (hz >= LOW_LOW_HZ && hz < LOW_HIGH_HZ) lowE += mag;
            else if (hz >= MID_LOW_HZ && hz < MID_HIGH_HZ) midE += mag;
            else if (hz >= HI_LOW_HZ && hz < HI_HIGH_HZ) hiE += mag;
        }
        float lowDb = toDb(lowE), midDb = toDb(midE), hiDb = toDb(hiE);

        if (!floorInit) {
            floorDb = Math.max(hiDb, -90f);
            floorInit = true;
        }
        float margin = hiDb - floorDb;
        if (margin > 60f) {
            // Nothing real stands 60 dB above the background: the floor was seeded from
            // silence, which reads as -180 dB, and every block then looked like a signal.
            floorDb = hiDb;
            margin = 0f;
        }
        samples.lastMarginDb = margin;
        samples.peakMarginDb = Math.max(samples.peakMarginDb, margin);

        listener.onLevel(floorDb, margin, lowDb, midDb, hiDb);

        if (margin >= TRIGGER_DB) {
            quietBlocks = 0;
            if (!inEvent) {
                inEvent = true;
                eventStartMs = now;
                eventBlocks = 0;
                eventMargin = 0f;
                eventLowSum = 0f;
                eventLow = lowDb;
                eventMid = midDb;
                eventHi = hiDb;
            }
            eventBlocks++;
            eventMargin = Math.max(eventMargin, margin);
            eventLowSum += lowDb;
            eventMid = Math.max(eventMid, midDb);
            eventHi = Math.max(eventHi, hiDb);
        } else if (inEvent) {
            quietBlocks++;
            if (quietBlocks >= RELEASE_BLOCKS) finishEvent(now);
        } else {
            // A noise floor has to fall quickly and rise slowly: quick so a sudden quiet
            // spot is believed, slow so a long blast cannot drag the floor up behind it and
            // leave us deaf afterwards.
            float rate = hiDb < floorDb ? 0.5f : 0.0015f;
            floorDb += rate * (hiDb - floorDb);
            if (floorDb < -90f) floorDb = Math.max(hiDb, -90f);
            samples.floorDb = floorDb;
        }
    }

    private static float toDb(double energy) {
        return (float) (10 * Math.log10(energy + 1e-18));
    }

    private void finishEvent(long now) {
        int durationMs = eventBlocks * 1000 * BLOCK / SAMPLE_RATE;
        float margin = eventMargin;
        float low = eventLowSum / Math.max(eventBlocks, 1);
        float mid = eventMid, hi = eventHi;
        inEvent = false;
        quietBlocks = 0;
        samples.events++;
        if (durationMs < MIN_EVENT_MS) {
            samples.rejectedShort++;
            return;
        }
        if (now - lastEventMs < 700L) return;              // one sound, not two
        lastEventMs = now;

        // The horn sits lower in the spectrum than the bell. With a single warning sample
        // this is a weak separation, so a borderline case is deliberately unsure.
        float lowOverMid = low - mid;
        String kind = lowOverMid > 4f ? WARNING : CLEAR;
        float confidence = 0.5f
                + Math.min(margin - TRIGGER_DB, 20f) / 40f
                + Math.min(durationMs, 600) / 3000f
                - (Math.abs(lowOverMid - 4f) < 4f ? 0.2f : 0f);
        confidence = Math.max(0.1f, Math.min(0.95f, confidence));

        samples.detected++;

        Event e = new Event();
        e.timeMs = eventStartMs;
        e.kind = confidence < LOW_CONFIDENCE ? null : kind;
        e.confidence = confidence;
        e.marginDb = margin;
        e.durationMs = durationMs;
        e.lowDb = low;
        e.midDb = mid;
        e.hiDb = hi;
        e.clip = saveClip(e.kind == null ? "unsure" : (CLEAR.equals(e.kind) ? "clear" : "warn"));
        Log.d(TAG, String.format("event %s conf=%.2f dur=%dms margin=%.0fdB low=%.0f mid=%.0f hi=%.0f",
                kind, confidence, durationMs, margin, low, mid, hi));
        listener.onDetected(e);
    }

    // ------------------------------------------------------------------ clips

    public String saveClip(String prefix) {
        int want = (int) (PRE_SECONDS * 1000 / 32);
        want = Math.min(want, ringFilled);
        if (want <= 0) return null;
        short[] out = new short[want * BLOCK];
        for (int i = 0; i < want; i++) {
            int idx = ((ringAt - want + i) % RING_BLOCKS + RING_BLOCKS) % RING_BLOCKS;
            System.arraycopy(ring[idx], 0, out, i * BLOCK, BLOCK);
        }
        String name = "sig_" + prefix + "_" + System.currentTimeMillis() + ".wav";
        File dir = new File(ctx.getFilesDir(), "signals");
        if (!dir.exists() && !dir.mkdirs()) return null;
        File f = new File(dir, name);
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(f))) {
            writeWav(os, out, SAMPLE_RATE);
        } catch (Exception e) {
            Log.d(TAG, "clip failed: " + e.getMessage());
            return null;
        }
        exportWav(ctx, name, out);
        return name;
    }

    /**
     * Copy a sample out where a person - and a computer - can find it.
     *
     * <p>The Downloads collection, not the audio collection: audio belongs under Music, and
     * a relative path beginning Download is rejected there.
     */
    public static boolean exportWav(Context ctx, String name, short[] pcm) {
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "audio/wav");
            cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                    "Download/Railway Toolkit/signals");
            android.net.Uri uri = ctx.getContentResolver().insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return false;
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                if (os == null) return false;
                writeWav(os, pcm, SAMPLE_RATE);
            }
            return true;
        } catch (Exception e) {
            Log.d(TAG, "export failed for " + name + ": " + e.getMessage());
            return false;
        }
    }

    public static int exportAll(Context ctx) {
        int n = 0;
        File dir = new File(ctx.getFilesDir(), "signals");
        File[] files = dir.listFiles((d, name) -> name.endsWith(".wav"));
        if (files == null) return 0;
        for (File f : files) {
            try {
                short[] pcm = readWav(f);
                if (pcm != null && exportWav(ctx, f.getName(), pcm)) n++;
            } catch (Exception e) {
                Log.d(TAG, "could not export " + f.getName());
            }
        }
        return n;
    }

    private static short[] readWav(File f) throws Exception {
        byte[] all = java.nio.file.Files.readAllBytes(f.toPath());
        if (all.length <= 44) return null;
        int count = (all.length - 44) / 2;
        short[] out = new short[count];
        ByteBuffer bb = ByteBuffer.wrap(all, 44, count * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) out[i] = bb.getShort();
        return out;
    }

    public static List<String> clips(Context ctx) {
        ArrayList<String> out = new ArrayList<>();
        File dir = new File(ctx.getFilesDir(), "signals");
        File[] files = dir.listFiles((d, n) -> n.endsWith(".wav"));
        if (files != null) {
            java.util.Arrays.sort(files,
                    (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : files) out.add(f.getName());
        }
        return out;
    }

    private static void writeWav(OutputStream os, short[] pcm, int rate) throws Exception {
        int bytes = pcm.length * 2;
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes("US-ASCII"));
        h.putInt(36 + bytes);
        h.put("WAVE".getBytes("US-ASCII"));
        h.put("fmt ".getBytes("US-ASCII"));
        h.putInt(16);
        h.putShort((short) 1);
        h.putShort((short) 1);
        h.putInt(rate);
        h.putInt(rate * 2);
        h.putShort((short) 2);
        h.putShort((short) 16);
        h.put("data".getBytes("US-ASCII"));
        h.putInt(bytes);
        os.write(h.array());
        ByteBuffer body = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : pcm) body.putShort(s);
        os.write(body.array());
    }

    // ------------------------------------------------------------------ fft

    private static void fft(float[] re, float[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            float wr = (float) Math.cos(ang), wi = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float cr = 1f, ci = 0f;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = i + k + len / 2;
                    float xr = re[b] * cr - im[b] * ci;
                    float xi = re[b] * ci + im[b] * cr;
                    re[b] = re[a] - xr; im[b] = im[a] - xi;
                    re[a] += xr;        im[a] += xi;
                    float ncr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = ncr;
                }
            }
        }
    }
}
