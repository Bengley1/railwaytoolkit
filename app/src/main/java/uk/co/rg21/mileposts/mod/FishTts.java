package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fish Audio speech: the announcements are synthesised in the cloud and played from a
 * local cache.
 *
 * <p>Every line is written to the cache the first time it is fetched and played from there
 * afterwards, which matters because the same station names recur constantly and a network
 * round trip is far too slow to sit in front of an announcement.
 *
 * <p>Falling back is the caller's business: {@link #say} returns false when it cannot take
 * the line, so the device voice can speak it instead.
 */
public final class FishTts {

    private static final String ENDPOINT = "https://api.fish.audio/v1/tts";
    private static final String MODEL_HEADER = "s2.1-pro-free";
    /** Julie Berry, used when no voice has been entered. */
    private static final String DEFAULT_VOICE = "7121949f8ad34c59a337aab76bbac94e";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    private Context context;
    private String apiKey;
    private String voiceId;
    private File cacheDir;

    private MediaPlayer player;
    private volatile boolean speaking;
    private volatile boolean fetching;

    public void init(Context c, String key, String voice) {
        context = c.getApplicationContext();
        apiKey = key == null ? "" : key.trim();
        voiceId = voice == null ? "" : voice.trim();
        cacheDir = new File(context.getCacheDir(), "fishaudio");
        if (!cacheDir.exists()) cacheDir.mkdirs();
    }

    public boolean isConfigured() {
        return apiKey != null && !apiKey.isEmpty();
    }

    /**
     * True when a line can be spoken now: either it is already cached, or the network is
     * available to fetch it. False means the caller should use the device voice.
     */
    public boolean canSpeak(String text) {
        if (text == null || text.isEmpty()) return false;
        if (!isConfigured()) return false;
        if (cached(text).exists()) return true;
        return !fetching || speaking;
    }

    /**
     * Speak a line. Cached lines start immediately; new ones are fetched in the background
     * and played when they arrive.
     *
     * @return false when this cannot handle the line at all, so the caller can fall back
     */
    public boolean say(final String text) {
        if (text == null || text.isEmpty() || !isConfigured()) return false;
        final File f = cached(text);
        if (f.exists() && f.length() > 0) {
            play(f);
            return true;
        }
        if (fetching) return false;
        fetching = true;
        pool.execute(() -> {
            File out = null;
            try {
                out = fetch(text, f);
            } catch (Exception e) {
                out = null;
            }
            final File done = out;
            fetching = false;
            if (done != null) main.post(() -> play(done));
        });
        return true;
    }

    public boolean isSpeaking() {
        return speaking;
    }

    public void stop() {
        main.post(() -> {
            if (player != null) {
                try {
                    player.stop();
                } catch (Exception ignored) {
                }
                try {
                    player.release();
                } catch (Exception ignored) {
                }
                player = null;
            }
            speaking = false;
        });
    }

    public void shutdown() {
        stop();
        pool.shutdownNow();
    }

    /** Cache file for a line: the same text always yields the same file. */
    private File cached(String text) {
        return new File(cacheDir, digest(text) + ".mp3");
    }

    private static String digest(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private void play(File f) {
        stop();
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(f.getAbsolutePath());
            player.setOnCompletionListener(mp -> {
                speaking = false;
                try {
                    mp.release();
                } catch (Exception ignored) {
                }
                if (player == mp) player = null;
            });
            player.setOnErrorListener((mp, what, extra) -> {
                speaking = false;
                return false;
            });
            player.prepare();
            player.start();
            speaking = true;
        } catch (Exception e) {
            speaking = false;
        }
    }

    /** Fetch one line and write it to the cache. Returns the file, or null on failure. */
    private File fetch(String text, File target) throws Exception {
        // Exactly the request Fish Audio documents: text, the voice, and the format.
        String voice = voiceId.isEmpty() ? DEFAULT_VOICE : voiceId;
        StringBuilder body = new StringBuilder();
        body.append("{\"text\":").append(quote(text));
        body.append(",\"reference_id\":").append(quote(voice));
        body.append(",\"format\":\"mp3\"}");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

        HttpURLConnection c = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Bearer " + apiKey);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "audio/mpeg");
        c.setRequestProperty("model", MODEL_HEADER);
        try (OutputStream os = c.getOutputStream()) {
            os.write(payload);
        }
        int code = c.getResponseCode();
        if (code != 200) {
            InputStream err = c.getErrorStream();
            if (err != null) err.close();
            android.util.Log.w("FishTts", "HTTP " + code);
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        byte[] audio = bos.toByteArray();
        if (audio.length < 512) return null;
        File tmp = new File(target.getAbsolutePath() + ".part");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(audio);
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            return null;
        }
        return target;
    }

    /** JSON string quoting, enough for these lines. */
    private static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.append('"').toString();
    }

    /** Reads a cached line's bytes, for callers that want to test a fetch. */
    public byte[] cachedBytes(String text) {
        File f = cached(text);
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }
}
