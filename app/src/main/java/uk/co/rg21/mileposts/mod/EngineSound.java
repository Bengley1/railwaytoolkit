package uk.co.rg21.mileposts.mod;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * A synthesised traction sound for simulated runs: an inverter-fed motor whine whose pitch
 * climbs with speed, plus a gear note a musical sixth above it. Rail and air noise stays
 * out of the way until about 50 mph, so a slow run is motor and little else.
 *
 * Nothing is shipped as an audio file - the samples are generated as they are played - so
 * there is no asset to keep in step with the app and no licence to worry about.
 */
public final class EngineSound {

    private static final int SAMPLE_RATE = 22050;
    private static final int BUFFER_FRAMES = 1024;
    /** Below this many mph there is nothing worth hearing. */
    private static final float MIN_MPH = 0.5f;
    private static final float MAX_MPH = 140f;
    /** Motor tone at rest, and how far it climbs over the full speed range. */
    private static final float BASE_HZ = 90f;
    private static final float RISE_HZ = 1350f;
    /** Gear mesh sits a sixth above the motor, which is what gives it its character. */
    private static final float GEAR_RATIO = 2.63f;
    /** Air and rail noise only arrives above this speed. */
    private static final float NOISE_FROM_MPH = 50f;
    private static final float NOISE_FULL_MPH = 125f;
    private static final float OUTPUT_GAIN = 12000f;

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile float targetHz = BASE_HZ;
    private volatile float targetAmp;
    private volatile float targetNoise;

    /** Start the sound. Safe to call when it is already running. */
    public synchronized void start() {
        if (running) return;
        int min = AudioTrack.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return;
        int bytes = Math.max(min, BUFFER_FRAMES * 2 * 4);
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
        } catch (Exception e) {
            track = null;
            return;
        }
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            release();
            return;
        }
        running = true;
        try {
            track.play();
        } catch (Exception e) {
            release();
            return;
        }
        thread = new Thread(this::pump, "engine-sound");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Feed the current state in. The motor climbs with speed and lifts when the lever is
     * pulling; the noise floor only opens up once the train is really moving.
     */
    public void setState(float mph, float lever) {
        float v = Math.max(0f, Math.min(MAX_MPH, mph));
        float f = v / MAX_MPH;
        // a shade under linear: the whine climbs quickly away from a stand, which is what
        // makes a train pulling out of a platform sound like it is working
        targetHz = BASE_HZ + RISE_HZ * (float) Math.pow(f, 0.85);
        float power = Math.max(0f, -lever);            // 0 off, 1 full power
        targetAmp = mph < MIN_MPH ? 0.02f : 0.08f + 0.40f * f + 0.18f * power;
        if (targetAmp > 0.72f) targetAmp = 0.72f;
        // noise is held back until 50 mph, then comes in gradually
        float n = (mph - NOISE_FROM_MPH) / (NOISE_FULL_MPH - NOISE_FROM_MPH);
        n = Math.max(0f, Math.min(1f, n));
        targetNoise = 0.015f + 0.20f * n * n;
    }

    /** Call when the run ends; the click of a hard cut would be worse than a short fade. */
    public synchronized void stop() {
        if (!running) return;
        targetAmp = 0f;
        targetNoise = 0f;
        try {
            Thread.sleep(180);
        } catch (InterruptedException ignored) {
        }
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try {
                t.join(400);
            } catch (InterruptedException ignored) {
            }
        }
        release();
    }

    public synchronized void release() {
        running = false;
        thread = null;
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.stop();
            } catch (Exception ignored) {
            }
            try {
                track.release();
            } catch (Exception ignored) {
            }
            track = null;
        }
    }

    private void pump() {
        short[] buf = new short[BUFFER_FRAMES];
        double w = 0, g = 0, am = 0;
        float hz = BASE_HZ, amp = 0f, noise = 0f, rumble = 0f;
        java.util.Random rnd = new java.util.Random();
        AudioTrack t = track;
        final double twoPi = 2 * Math.PI;
        while (running && t != null) {
            for (int i = 0; i < BUFFER_FRAMES; i++) {
                hz += (targetHz - hz) * 6e-5f;
                amp += (targetAmp - amp) * 4e-5f;
                noise += (targetNoise - noise) * 5e-5f;
                w += twoPi * hz / SAMPLE_RATE;
                if (w > twoPi) w -= twoPi;
                g += twoPi * hz * GEAR_RATIO / SAMPLE_RATE;
                if (g > twoPi) g -= twoPi;
                // motor: a gentle sawtooth, four harmonics falling away quickly
                double s = Math.sin(w) * 0.58
                        + Math.sin(2 * w) * 0.17
                        + Math.sin(3 * w) * 0.09
                        + Math.sin(4 * w) * 0.045;
                // gear note, very slightly sharp of a sixth so it beats against the motor
                s += Math.sin(g) * 0.15;
                // slow amplitude wobble, so it breathes rather than sitting still
                am += twoPi * 5.5 / SAMPLE_RATE;
                if (am > twoPi) am -= twoPi;
                s *= 1.0 + 0.05 * Math.sin(am);
                // rail and air: low-passed noise, silent below 50 mph
                rumble += ((rnd.nextFloat() - 0.5f) - rumble) * 0.045f;
                s += rumble * 2.6 * noise;
                buf[i] = (short) (s * amp * OUTPUT_GAIN);
            }
            try {
                t.write(buf, 0, BUFFER_FRAMES);
            } catch (Exception e) {
                break;
            }
        }
    }
}
