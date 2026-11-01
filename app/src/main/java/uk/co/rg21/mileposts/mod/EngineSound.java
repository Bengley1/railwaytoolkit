package uk.co.rg21.mileposts.mod;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

/**
 * A synthesised traction-motor sound for simulated runs: a rising whine whose pitch and
 * volume follow the speed, with a little rail rumble underneath. Nothing is shipped as an
 * audio file - the samples are generated as they are played - so there is no asset to
 * keep in step with the app and no licence to worry about.
 *
 * The character is deliberately that of a modern inverter-fed unit: a clean tone with a
 * couple of harmonics that climbs steadily from a low hum at walking pace to a bright
 * whine at line speed.
 */
public final class EngineSound {

    private static final int SAMPLE_RATE = 22050;
    private static final int BUFFER_FRAMES = 1024;
    /** Below this many mph there is nothing worth hearing but the rumble. */
    private static final float MIN_MPH = 0.5f;
    private static final float MAX_MPH = 140f;
    /** Hz at rest, and how far the whine climbs over the full speed range. */
    private static final float BASE_HZ = 48f;
    private static final float RISE_HZ = 640f;

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile float targetHz = BASE_HZ;
    private volatile float targetAmp;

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
     * Feed the current state in. Pitch follows speed, volume follows both speed and how
     * hard the lever is pulled, so powering away from a stand is audible as it builds.
     */
    public void setState(float mph, float lever) {
        float v = Math.max(0f, Math.min(MAX_MPH, mph));
        float f = v / MAX_MPH;
        targetHz = BASE_HZ + RISE_HZ * f * f;          // climbs faster at the top end
        float power = Math.max(0f, -lever);            // 0 off, 1 full power
        targetAmp = mph < MIN_MPH ? 0.02f
                : 0.10f + 0.55f * f + 0.25f * power;
        if (targetAmp > 0.85f) targetAmp = 0.85f;
    }

    /** Call when the run ends; the click of a hard cut would be worse than a short fade. */
    public synchronized void stop() {
        if (!running) return;
        targetAmp = 0f;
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
        double phase = 0, phase2 = 0, phase3 = 0;
        float hz = BASE_HZ, amp = 0f, rumble = 0f;
        java.util.Random rnd = new java.util.Random();
        AudioTrack t = track;
        while (running && t != null) {
            for (int i = 0; i < BUFFER_FRAMES; i++) {
                hz += (targetHz - hz) * 6e-5f;
                amp += (targetAmp - amp) * 4e-5f;
                phase += 2 * Math.PI * hz / SAMPLE_RATE;
                phase2 += 2 * Math.PI * hz * 2.01 / SAMPLE_RATE;
                phase3 += 2 * Math.PI * hz * 3.02 / SAMPLE_RATE;
                if (phase > 2 * Math.PI) phase -= 2 * Math.PI;
                if (phase2 > 2 * Math.PI) phase2 -= 2 * Math.PI;
                if (phase3 > 2 * Math.PI) phase3 -= 2 * Math.PI;
                double s = Math.sin(phase) * 0.62
                        + Math.sin(phase2) * 0.24
                        + Math.sin(phase3) * 0.09;
                // rail rumble: a low-passed noise floor that grows with speed
                rumble += ((rnd.nextFloat() - 0.5f) - rumble) * 0.06f;
                s += rumble * 2.4;
                buf[i] = (short) (s * amp * 9000);
            }
            try {
                t.write(buf, 0, BUFFER_FRAMES);
            } catch (Exception e) {
                break;
            }
        }
    }
}
