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
 * Listens for the two in-cab tones the AWS gives, and keeps a short recording of each.
 *
 * <p>The point of this class in its present form is not to be right about every sound, it is
 * to gather evidence: what AWS clear and AWS warning actually look like on a phone in a cab,
 * recorded at known places, so the detector can be tuned against real samples rather than
 * against a guess. Everything it decides is reported with a confidence, and anything it is
 * unsure about is meant to be asked about rather than assumed.
 *
 * <p>Capture is 16 kHz mono, analysed in 32 ms blocks with a 512-point transform. Two things
 * are measured per block: how tonal the sound is (energy inside the tone band against the
 * whole band) and how loud it is. A run of tonal blocks is a candidate; its length decides
 * which tone it is, since the warning is a sustained horn and the clear indication is a short
 * bell.
 */
public final class SignalAudio {

    private static final String TAG = "SignalDbg";

    public static final int SAMPLE_RATE = 16000;
    private static final int BLOCK = 512;                 // 32 ms
    private static final int RING_BLOCKS = 125;           // 4 s of history
    private static final float PRE_SECONDS = 2.0f;
    private static final float POST_SECONDS = 1.6f;

    /** Tone band for the AWS bell and horn. */
    private static final float BAND_LOW_HZ = 600f;
    private static final float BAND_HIGH_HZ = 1600f;
    /** Absolute floor: quieter than this and nothing in a cab is the AWS. */
    private static final float MIN_LEVEL_DBFS = -58f;
    /** The tone must stand this far above the cab's own noise in the same band. */
    private static final float TONE_OVER_NOISE_DB = 8f;
    /** Blocks of quiet that end a candidate; short gaps inside a sound must not split it. */
    private static final int QUIET_BLOCKS_TO_END = 3;

    public static final String CLEAR = "AWS Clear";
    public static final String WARNING = "AWS Warning";

    /** One thing the microphone heard and what we made of it. */
    public static final class Event {
        public long timeMs;
        public String kind;              // CLEAR, WARNING, or null while unjudged
        public float confidence;          // 0..1 as the detector saw it
        public float peakDb;
        public float meanHz;
        public int durationMs;
        public float tonality;
        public String clip;              // file name, once written
        public String elr;               // line and mileage where it happened
        public double mileage;
        public SignalAudio.Event judged(String k) {
            kind = k;
            return this;
        }
    }

    /** What the detector has seen, for the screen to show beside its own opinion. */
    public static final class Stats {
        public int tonalBlocks, peakTonality, runs, detected, rejectedShort;
        public float peakLevelDb = -100f;

        void seen(float levelDb, float tonality) {
            peakLevelDb = Math.max(peakLevelDb, levelDb);
            int pct = Math.round(tonality * 100);
            if (pct > peakTonality) peakTonality = pct;
        }

        public String line() {
            return String.format("peak %.0f dB, tone peaked %.2f, tonal blocks %d,"
                            + " runs %d, detected %d, too short %d",
                    peakLevelDb, peakTonality / 100f, tonalBlocks, runs, detected,
                    rejectedShort);
        }
    }

    public final Stats samples = new Stats();

    public interface Listener {
        /** Something was heard; confidence below {@link #LOW_CONFIDENCE} wants asking about. */
        void onDetected(Event e);

        void onLevel(float levelDb, float tonality, float peakHz);

        void onError(String message);
    }

    /** Below this we ask the user rather than deciding. */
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

    /** Rolling estimate of what the cab sounds like in the tone band. */
    private float noiseBandDb = -80f;
    private int tonalBlocks;
    private int peakTonality;

    // candidate run state
    private int quietBlocks;
    private int runBlocks;
    private float runTonalitySum, runPeakDb, runHzSum;
    private int runHzCount;
    private long runStartMs;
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
            // VOICE_RECOGNITION avoids the platform's noise suppression and AGC, both of
            // which would flatten the very tone shape we are measuring.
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
        double sumSq = 0;
        for (int i = 0; i < BLOCK; i++) {
            double s = buf[i] / 32768.0;
            sumSq += s * s;
            re[i] = (float) s * window[i];
            im[i] = 0f;
        }
        float rms = (float) Math.sqrt(sumSq / BLOCK);
        float levelDb = rms <= 1e-7f ? -100f : (float) (20 * Math.log10(rms));

        fft(re, im);

        float binHz = (float) SAMPLE_RATE / BLOCK;
        float bandEnergy = 0f, totalEnergy = 0f, peak = 0f;
        int peakBin = -1;
        for (int i = 1; i < BLOCK / 2; i++) {
            float hz = i * binHz;
            if (hz < 120f || hz > 4000f) continue;       // ignore rumble and hiss
            float mag = re[i] * re[i] + im[i] * im[i];
            totalEnergy += mag;
            if (hz >= BAND_LOW_HZ && hz <= BAND_HIGH_HZ) {
                bandEnergy += mag;
                if (mag > peak) {
                    peak = mag;
                    peakBin = i;
                }
            }
        }
        float tonality = totalEnergy <= 1e-12f ? 0f : bandEnergy / totalEnergy;
        float peakHz = peakBin < 0 ? 0f : peakBin * binHz;
        // Level of the band alone, which is what has to rise above the noise floor
        float bandRms = (float) Math.sqrt(bandEnergy / (BLOCK / 2f)) * 4f;
        float bandDb = bandRms <= 1e-7f ? -100f : (float) (20 * Math.log10(bandRms));

        listener.onLevel(levelDb, tonality, peakHz);
        samples.seen(levelDb, tonality);

        boolean tonal = levelDb >= MIN_LEVEL_DBFS
                && bandDb - noiseBandDb >= TONE_OVER_NOISE_DB
                && tonality >= 0.20f;

        if (tonal) {
            quietBlocks = 0;
            if (runBlocks == 0) {
                runStartMs = now;
                runTonalitySum = runPeakDb = runHzSum = 0f;
                runHzCount = 0;
            }
            runBlocks++;
            tonalBlocks++;
            runTonalitySum += tonality;
            runPeakDb = Math.max(runPeakDb, levelDb);
            runHzSum += peakHz;
            runHzCount++;
        } else {
            quietBlocks++;
            if (runBlocks > 0 && quietBlocks >= QUIET_BLOCKS_TO_END) {
                finishRun(now);
            }
            if (runBlocks == 0) {
                // slowly learn what the background looks like in this band
                noiseBandDb += 0.05f * (bandDb - noiseBandDb);
            }
        }
    }

    /**
     * A run of tonal blocks has ended: decide what it was.
     *
     * Duration separates the two sounds far better than frequency does - the horn is held for
     * well over a third of a second, the bell is a short strike. Anything that could be either
     * gets a low confidence, which the screen turns into a question.
     */
    private void finishRun(long now) {
        int durationMs = runBlocks * 1000 * BLOCK / SAMPLE_RATE;
        float meanTonality = runTonalitySum / Math.max(runBlocks, 1);
        float meanHz = runHzCount > 0 ? runHzSum / runHzCount : 0f;
        int blocks = runBlocks;
        runBlocks = 0;
        samples.runs++;
        if (durationMs < 60) {                            // clicks and keying
            samples.rejectedShort++;
            return;
        }
        if (now - lastEventMs < 800L) return;            // the same sound, still going

        String kind;
        float confidence;
        if (durationMs >= 320) {
            kind = WARNING;
            confidence = Math.min(0.99f, 0.45f + meanTonality * 0.3f
                    + Math.min(durationMs, 1500) / 1500f * 0.25f);
        } else {
            kind = CLEAR;
            confidence = Math.min(0.99f, 0.35f + meanTonality * 0.45f
                    + (1f - Math.abs(durationMs - 160) / 160f) * 0.2f);
        }
        lastEventMs = now;
        samples.detected++;

        Event e = new Event();
        e.timeMs = runStartMs;
        e.kind = confidence < LOW_CONFIDENCE ? null : kind;
        e.confidence = confidence;
        e.peakDb = runPeakDb;
        e.meanHz = meanHz;
        e.durationMs = durationMs;
        e.tonality = meanTonality;
        e.clip = saveClip("evt");
        Log.d(TAG, "event " + kind + " conf=" + String.format("%.2f", confidence)
                + " dur=" + durationMs + "ms hz=" + Math.round(meanHz)
                + " blocks=" + blocks);
        listener.onDetected(e);
    }

    // ------------------------------------------------------------------ clips

    /** Save the recent past as a WAV, so the sample behind a decision can be checked. */
    public String saveClip(String prefix) {
        int want = (int) (PRE_SECONDS * 1000 / 32);
        want = Math.min(want, ringFilled);
        int have = ringFilled;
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
        Log.d(TAG, "clip " + name + " " + out.length + " samples");
        return name;
    }

    /** Files collected so far, newest first. */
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

    /**
     * Copy a sample out where a person - and a computer - can find it.
     *
     * <p>The Downloads collection, not the audio collection: audio belongs under Music, and
     * a relative path beginning Download is rejected there, which is why no folder appeared.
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
            if (uri == null) {
                Log.d(TAG, "no download uri for " + name);
                return false;
            }
            try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                if (os == null) return false;
                writeWav(os, pcm, SAMPLE_RATE);
            }
            Log.d(TAG, "exported " + name);
            return true;
        } catch (Exception e) {
            Log.d(TAG, "export failed for " + name + ": " + e.getMessage());
            return false;
        }
    }

    /** Copy every sample already kept in the app's own folder out to Downloads. */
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
                Log.d(TAG, "could not export " + f.getName() + ": " + e.getMessage());
            }
        }
        Log.d(TAG, "exported " + n + " existing samples");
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

    // ------------------------------------------------------------------ fft

    /** In-place iterative radix-2 FFT; the array length is a power of two by construction. */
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
