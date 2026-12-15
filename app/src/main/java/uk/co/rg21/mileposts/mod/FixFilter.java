package uk.co.rg21.mileposts.mod;

/**
 * Decides which GPS fixes to trust and steadies the ones that are trusted.
 *
 * <p>Phones differ in how noisy their GNSS is. A fix whose horizontal accuracy is poor is
 * left out while a good recent one is held, and a fix that jumps impossibly far - or moves
 * while the chip says the phone is still - waits for a second fix to agree before it is
 * believed. Accepted fixes are smoothed towards, with the position predicted from the
 * velocity of the last fixes and the chip's speed, so the shown position does not lag at
 * line speed.
 */
final class FixFilter {
    private static final String TAG = "FixFilter";

    /** Worse than this (metres) is not used for position while a good fix is recent. */
    static final float ACC_LIMIT_M = 30f;
    /** After this long without a good fix, a poor one is used rather than freezing. */
    static final long ACC_WAIT_MS = 15000L;
    /** A gap longer than this is a reacquire: the next fix is taken as it is. */
    static final long GAP_MS = 5000L;
    /** A move while the chip says stopped, past this, is a jump waiting for confirmation. */
    static final float STILL_JUMP_M = 25f;
    static final float CONFIRM_M = 30f;
    static final long CONFIRM_MS = 8000L;

    private boolean have;
    private float x, y;             // the smoothed position
    private float lastX, lastY;     // the last accepted raw position
    private long lastMs;
    private float vx, vy;           // m/s
    private boolean pending;
    private float pendX, pendY;
    private long pendMs;

    /** Forget everything; the next fix is taken as the first of a new session. */
    synchronized void reset() {
        have = false;
        pending = false;
        lastMs = 0L;
        vx = vy = 0f;
    }

    /**
     * Offer a fix. Returns the position to use, or null to ignore this fix altogether.
     *
     * @param x        grid position east
     * @param y        grid position north
     * @param accM     horizontal accuracy in metres, or NaN when the fix does not say
     * @param speedMps the chip's speed, m/s
     * @param nowMs    monotonic time of this fix, milliseconds
     */
    synchronized float[] accept(float x, float y, float accM, float speedMps, long nowMs) {
        float sp = Float.isNaN(speedMps) ? 0f : Math.max(0f, Math.min(speedMps, 70f));
        boolean accurate = Float.isNaN(accM) || accM <= ACC_LIMIT_M;

        if (!have) {
            adopt(x, y, nowMs);
            return new float[]{x, y};
        }

        long dtMs = nowMs - lastMs;
        float dt = dtMs / 1000f;

        // Poor accuracy: not used while a good fix is recent; after that, a poor fix is
        // better than no position at all.
        if (!accurate && dtMs < ACC_WAIT_MS) {
            return null;
        }

        // A jump: impossible speed, or movement while the chip says stopped.
        if (dtMs > 50L) {
            float moved = (float) Math.hypot(x - lastX, y - lastY);
            float implied = moved / dt;
            float limit = Math.max(35f, sp * 1.5f + 12f);
            boolean jump = implied > limit || (sp < 0.5f && moved > STILL_JUMP_M);
            if (jump) {
                if (pending && Math.hypot(x - pendX, y - pendY) <= CONFIRM_M
                        && nowMs - pendMs <= CONFIRM_MS) {
                    // the second fix agrees: it really is there
                    adopt(x, y, nowMs);
                    pending = false;
                    return new float[]{x, y};
                }
                pending = true;
                pendX = x;
                pendY = y;
                pendMs = nowMs;
                return null;
            }
        }
        pending = false;

        if (dtMs > GAP_MS || dt <= 0f) {
            adopt(x, y, nowMs);
            return new float[]{x, y};
        }

        // Velocity: direction from the fixes, magnitude from the chip's speed, where it has
        // one. Standing still the estimate decays rather than following the noise.
        float ddx = x - lastX, ddy = y - lastY;
        float moved = (float) Math.hypot(ddx, ddy);
        if (sp >= 0.5f && moved > 0.5f) {
            float rawVx = ddx / moved * sp, rawVy = ddy / moved * sp;
            vx += 0.35f * (rawVx - vx);
            vy += 0.35f * (rawVy - vy);
        } else {
            vx *= 0.6f;
            vy *= 0.6f;
        }

        // Where the last position would have moved to at that velocity.
        float px = this.x + vx * dt, py = this.y + vy * dt;

        // Accuracy-weighted gain: poor fixes move the shown position less; at speed the
        // prediction carries it, so the gain can be higher without lagging.
        float acc = Float.isNaN(accM) ? 15f : accM;
        float a = 0.8f - 0.02f * acc;            // 0.64 at 8 m, 0.4 at 20 m, 0.2 at 30 m
        a = Math.max(0.15f, Math.min(0.8f, a));
        if (sp > 3f) a = Math.min(1f, a + (sp - 3f) * 0.01f);
        if (dt > 3f) a = 1f;

        this.x = px + a * (x - px);
        this.y = py + a * (y - py);
        lastX = x;
        lastY = y;
        lastMs = nowMs;
        return new float[]{this.x, this.y};
    }

    private void adopt(float x, float y, long nowMs) {
        this.x = x;
        this.y = y;
        lastX = x;
        lastY = y;
        lastMs = nowMs;
        vx = 0f;
        vy = 0f;
        have = true;
    }
}
