package uk.co.rg21.mileposts.mod;

/**
 * Smooths the marker between 1 Hz GPS fixes, constrained to the track geometry.
 *
 * <p>The approach follows what mapping apps do for a 1 Hz feed:
 *
 * <ol>
 *   <li><b>Predict in chainage space.</b> The last fix's mileage is advanced at
 *       the measured speed, and each rendered frame is mapped back onto the
 *       polyline with {@link Locator#pointAt}. The marker therefore cannot drift
 *       sideways off the track between fixes the way straight-line dead reckoning
 *       does on a curve, and GPS lateral noise never reaches the screen.</li>
 *   <li><b>Blend the correction over frames.</b> When a fix lands it rarely
 *       matches the prediction exactly. The filtered estimate is corrected
 *       immediately, but the difference is carried as an offset and decayed over
 *       {@link #CORRECTION_TAU_MS}, so the marker eases onto the new fix instead
 *       of snapping to it. This is the job Waze gives its Kalman gain.</li>
 *   <li><b>Trust the platform for magnitude.</b> Velocity is not estimated from
 *       position deltas: at 1 Hz those under-read badly and read pure noise as
 *       motion when stopped. {@code Location.getSpeed()} supplies the magnitude
 *       and chainage change supplies the direction, so a stationary train stays
 *       put and the frame loop stops.</li>
 * </ol>
 *
 * <p>Alpha-beta where alpha = {@link #ALPHA} is the steady-state Kalman filter
 * for this model: the position gain is fixed, which is what makes the tuning
 * here predictable rather than dependent on noisy covariance estimates.
 */
final class FixSmoother {

    private static final double M_PER_MILE = 1609.344;

    /** Stop predicting this long after the last fix. */
    private static final long MAX_EXTRAPOLATE_MS = 1500L;
    /** Longer horizon while GPS is lost (a tunnel): keep dead reckoning on entry speed. */
    private static final long MAX_TUNNEL_EXTRAPOLATE_MS = 180_000L;
    /** Below this reported speed (m/s) the marker is held still. */
    private static final float MIN_SPEED_MPS = 1.0f;
    /** Sanity clamp on speed (~134 mph). */
    private static final float MAX_SPEED_MPS = 60f;
    /** Chainage correction applied per fix (the Kalman position gain). */
    private static final float ALPHA = 0.6f;
    /** Time constant for the residual correction to decay, in milliseconds. */
    private static final float CORRECTION_TAU_MS = 350f;
    /** A fix this far off the prediction is a reacquire, not motion. */
    private static final float JUMP_RESET_M = 200f;
    /** Chainage change below this (miles) is noise, not direction. */
    private static final float DIRECTION_DEADBAND_MI = 0.002f;
    /**
     * While stopped, a fix within this distance of the held position is scatter, not
     * movement, and the marker stays put. Indoors or under a station roof the fix wanders
     * thirty metres and more either way with the phone lying still; moving off releases the
     * hold through the speed long before the position has gone this far.
     */
    private static final float STILL_HOLD_M = 100f;
    /** A gap this long means the state is stale. */
    private static final long STALE_GAP_MS = 5000L;
    /** Residual correction small enough to stop animating. */
    private static final float CORRECTION_EPS_MI = 1e-5f;

    private final float[] xy = new float[2];

    private RailData data;
    private String line;

    private boolean haveFix;
    private long lastFixMs;
    private long lastStepMs;

    private float dist;      // filtered chainage, miles
    private float lastMeas;  // most recent measured chainage, miles
    private float rate;      // filtered chainage rate, miles per millisecond
    private float dir;       // +1 up the mileage, -1 down it, 0 unknown
    private float corr;      // decaying offset from the filtered estimate
    /** Accuracy (m) of the fix the shown position came from, NaN if unknown. */
    private float heldAcc = Float.NaN;
    private long heldAccMs;
    /** While stopped, the held fix is trusted a little less as it ages: ten centimetres a second. */
    private static final float HOLD_AGEING_M_PER_S = 0.1f;
    /** A new fix must be this much tighter than the held one to replace it. */
    private static final float HOLD_BETTER_RATIO = 0.75f;
    /** Set while fixes have stopped arriving, which is normally a tunnel. */
    private boolean gpsLost;

    /**
     * Tell the smoother that fixes have stopped arriving. Its only effect is to
     * extend how long the prediction may run: normal operation stops after
     * {@link #MAX_EXTRAPOLATE_MS} so a dropped fix cannot send the marker off down
     * the track, but inside a tunnel we deliberately keep going at entry speed
     * because the track geometry still constrains where the train can be.
     */
    void setGpsLost(boolean lost) {
        gpsLost = lost;
    }

    private boolean moving() {
        return Math.abs(rate) * M_PER_MILE * 1000f >= MIN_SPEED_MPS && dir != 0f;
    }

    /** Forget everything; the next fix is treated as the first. */
    void reset() {
        haveFix = false;
        lastFixMs = 0L;
        lastStepMs = 0L;
        dist = 0f;
        lastMeas = 0f;
        rate = 0f;
        dir = 0f;
        corr = 0f;
        heldAcc = Float.NaN;
        gpsLost = false;
        data = null;
        line = null;
    }

    private void adopt(float measured, float accM, long nowMs) {
        heldAcc = accM;
        heldAccMs = nowMs;
        dist = measured;
        lastMeas = measured;
        rate = 0f;
        corr = 0f;
        lastFixMs = nowMs;
        lastStepMs = nowMs;
    }

    /**
     * Record an authoritative fix.
     *
     * @param d          dataset supplying the line geometry
     * @param lineName   matched line (as carried on {@code Locator.Pos.line})
     * @param measured   chainage of this fix, in miles
     * @param speedMps   the platform's speed for this fix, in m/s
     * @param accM       the fix's horizontal accuracy in metres, NaN if unknown
     * @return true if motion is expected to continue, so a frame loop is worth
     *         running
     */
    boolean onFix(RailData d, String lineName, float measured, float speedMps, float accM,
                  long nowMs) {
        data = d;
        line = lineName;

        float sp = speedMps;
        if (sp > MAX_SPEED_MPS) sp = MAX_SPEED_MPS;
        if (sp < 0f) sp = 0f;

        if (!haveFix) {
            haveFix = true;
            adopt(measured, accM, nowMs);
            return false;
        }

        long dt = nowMs - lastFixMs;

        // Standing still: hold the marker where it is rather than chase the scatter, which
        // indoors or under a station roof is tens of metres. It moves only to a fix better
        // than the one it is holding - so a poor first fix is replaced as the signal
        // improves - or to one so far off that we must really have moved. Speed is already
        // zero when it was smaller than its own error, and moving off releases the hold.
        if (sp < MIN_SPEED_MPS && dt > 0L) {
            float offM = Math.abs(measured - dist) * (float) M_PER_MILE;
            float farM = Math.max(STILL_HOLD_M, Float.isNaN(accM) ? 0f : 2f * accM);
            if (offM < farM) {
                if (dt <= MAX_EXTRAPOLATE_MS && rate != 0f) {
                    dist += rate * dt;    // just stopped: keep what was already shown
                }
                float aged = Float.isNaN(heldAcc) ? Float.POSITIVE_INFINITY
                        : heldAcc + HOLD_AGEING_M_PER_S * (nowMs - heldAccMs) / 1000f;
                if (!Float.isNaN(accM) && accM < aged * HOLD_BETTER_RATIO) {
                    android.util.Log.d("HoldDbg", "stopped: better fix +/-" + Math.round(accM)
                            + " m (held +/-" + Math.round(aged) + "), moving "
                            + Math.round(offM) + " m");
                    corr += dist - measured;   // glide across rather than jump
                    dist = measured;
                    heldAcc = accM;
                    heldAccMs = nowMs;
                }
                rate = 0f;
                lastMeas = measured;
                lastFixMs = nowMs;
                return true;
            }
        }

        if (dt <= 0L || dt > STALE_GAP_MS) {
            adopt(measured, accM, nowMs);
            return false;
        }

        float delta = measured - lastMeas;
        float predicted = dist + rate * dt;
        float residual = measured - predicted;

        if (Math.abs(residual) > JUMP_RESET_M / (float) M_PER_MILE) {
            // a reacquire: snap rather than slide the marker across the map
            adopt(measured, accM, nowMs);
            return false;
        }

        // direction of travel from chainage change, with a deadband for noise
        if (Math.abs(delta) > DIRECTION_DEADBAND_MI) dir = delta > 0f ? 1f : -1f;

        // what the screen was showing at this instant, so the correction is
        // seamless: the prediction has been advancing for the whole gap
        float rendered = dist + rate * dt + corr;

        dist = predicted + residual * ALPHA;
        // magnitude from the platform, direction from chainage: miles per ms
        rate = dir == 0f ? 0f : dir * (sp / (float) M_PER_MILE / 1000f);
        lastMeas = measured;
        lastFixMs = nowMs;
        heldAcc = accM;            // what a stop that follows will be measured against
        heldAccMs = nowMs;

        // carry the difference as a decaying offset instead of jumping
        corr = rendered - dist;
        return true;
    }

    /**
     * Advance to {@code nowMs}, writing x, y and dist into {@code out}. The other
     * fields of {@code out} are left alone.
     *
     * @return true while the caller should keep scheduling frames
     */
    boolean step(long nowMs, Locator.Pos out) {
        if (!haveFix || out == null) return false;

        long dt = lastStepMs == 0L ? 0L : nowMs - lastStepMs;
        if (dt < 0L) dt = 0L;
        lastStepMs = nowMs;

        long elapsed = nowMs - lastFixMs;
        if (elapsed < 0L) elapsed = 0L;
        long cap = gpsLost ? MAX_TUNNEL_EXTRAPOLATE_MS : MAX_EXTRAPOLATE_MS;
        if (elapsed > cap) elapsed = cap;

        float decay = dt == 0L ? 1f : (float) Math.exp(-dt / CORRECTION_TAU_MS);
        float shown = (moving() ? dist + rate * elapsed : dist) + corr;

        // Prediction runs forward in chainage, so standing near the zero point of a line
        // it will happily run off the end of the numbers: the marker stayed at the line's
        // start (pointAt clamps it) but the mileage readout said -0.31 miles. Keep the
        // predicted chainage inside the line it belongs to.
        if (data != null && line != null) {
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (RailData.Part p : data.parts) {
                if (!line.equals(p.line) || p.length <= 0f) continue;
                lo = Math.max(0f, Math.min(lo, Math.min(p.start, p.end)));
                hi = Math.max(hi, Math.max(p.start, p.end));
            }
            if (lo <= hi) {
                if (shown < lo) shown = lo;
                else if (shown > hi) shown = hi;
            }
        }

        // constrain the predicted point to the track
        if (data != null && line != null && Locator.pointAt(data, line, shown, xy)) {
            out.x = xy[0];
            out.y = xy[1];
        }
        out.dist = shown;

        corr *= decay;

        return moving() || Math.abs(corr) > CORRECTION_EPS_MI;
    }
}
