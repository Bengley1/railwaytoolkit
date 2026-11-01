package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.media.AudioAttributes;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;

import java.util.Set;
import java.util.Locale;

/**
 * Announcements for the passenger information feature.
 *
 * Uses the platform's speech engine, preferring a network voice where one is installed:
 * those are the neural ones, and the difference over the on-device formant voices is the
 * difference between a transport announcement and a 1980s toy. Falls back to the best
 * local voice if no network voice is available, and stays silent if there is no engine at
 * all rather than throwing mid-journey.
 */
public final class PisTts {

    private TextToSpeech tts;
    private boolean ready;
    private Voice chosen;

    public void init(Context c) {
        tts = new TextToSpeech(c, status -> {
            if (status != TextToSpeech.SUCCESS || tts == null) return;
            ready = true;
            tts.setLanguage(Locale.UK);
            tts.setSpeechRate(0.95f);
            tts.setPitch(1.0f);
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            pickVoice();
        });
    }

    /**
     * Take the best voice for the job: a UK English network voice if the engine has one,
     * because that is the neural one, otherwise the highest-quality local UK voice.
     */
    private void pickVoice() {
        if (tts == null) return;
        Voice best = null;
        int bestScore = Integer.MIN_VALUE;
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null) return;
            for (Voice v : voices) {
                if (v == null || v.getLocale() == null) continue;
                if (!"en".equals(v.getLocale().getLanguage())) continue;
                boolean gb = "GB".equals(v.getLocale().getCountry());
                int score = 0;
                if (gb) score += 40;
                if (v.isNetworkConnectionRequired()) score += 60;   // the neural ones
                if (v.getQuality() == Voice.QUALITY_VERY_HIGH) score += 30;
                else if (v.getQuality() == Voice.QUALITY_HIGH) score += 20;
                if (v.getFeatures() != null
                        && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) {
                    score -= 30;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
        } catch (Exception ignored) {
            return;
        }
        if (best != null) {
            try {
                if (tts.setVoice(best) == TextToSpeech.SUCCESS) chosen = best;
            } catch (Exception ignored) {
            }
        }
        if (chosen != null && chosen.isNetworkConnectionRequired() && tts != null) {
            tts.setLanguage(Locale.UK);
        }
    }

    /** True once an engine is up and a voice has been chosen. */
    public boolean isReady() {
        return ready && tts != null;
    }

    /** True when the voice in use is a network (neural) one. */
    public boolean isNeural() {
        return chosen != null && chosen.isNetworkConnectionRequired();
    }

    /** Speak now, cutting off anything still being said: an announcement has to be current. */
    public void say(String text) {
        if (!ready || tts == null || text == null || text.isEmpty()) return;
        try {
            tts.stop();
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "pis");
        } catch (Exception ignored) {
        }
    }

    public void stop() {
        if (tts == null) return;
        try {
            tts.stop();
        } catch (Exception ignored) {
        }
    }

    public void shutdown() {
        ready = false;
        if (tts == null) return;
        try {
            tts.stop();
            tts.shutdown();
        } catch (Exception ignored) {
        }
        tts = null;
    }
}
