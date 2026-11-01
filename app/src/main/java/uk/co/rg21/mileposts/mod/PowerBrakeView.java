package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * A train-style combined power and brake controller: pull down for power, up for brake,
 * and the middle is off. Drawn rather than rotated out of a SeekBar so the notch, the
 * labels and the two halves of the travel read the way a driver expects.
 */
public class PowerBrakeView extends View {

    /** Callback with the lever position: +1 is full brake, -1 is full power. */
    public interface OnLever {
        void onLever(float value);
    }

    private static final float MAX_TRAVEL = 1f;

    private float lever = 0f;                 // +1 brake ... -1 power
    private OnLever listener;

    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBrake = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPower = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pNotch = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pKnob = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pKnobEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pValue = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();

    public PowerBrakeView(Context c) {
        super(c);
        float density = getResources().getDisplayMetrics().density;
        pTrack.setColor(0xCC0E1012);
        pBrake.setColor(0xFF8C2F2F);
        pPower.setColor(0xFF1F6B3A);
        pNotch.setColor(0xFFFFFFFF);
        pNotch.setStrokeWidth(Math.max(1.5f, 1.5f * density));
        pKnob.setColor(0xFFE8E8C8);
        pKnobEdge.setColor(0xFF101214);
        pKnobEdge.setStyle(Paint.Style.STROKE);
        pKnobEdge.setStrokeWidth(Math.max(2f, 2f * density));
        pLabel.setColor(0xFFD6DADD);
        pLabel.setTextSize(10f * density);
        pLabel.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        pLabel.setTextAlign(Paint.Align.CENTER);
        pValue.setColor(0xFFFFFFFF);
        pValue.setTextSize(15f * density);
        pValue.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        pValue.setTextAlign(Paint.Align.CENTER);
        setClickable(true);
    }

    public void setOnLever(OnLever l) {
        listener = l;
    }

    public float getLever() {
        return lever;
    }

    public void setLever(float v) {
        lever = Math.max(-MAX_TRAVEL, Math.min(MAX_TRAVEL, v));
        invalidate();
    }

    private float railTop() {
        return getPaddingTop() + 18f * getResources().getDisplayMetrics().density;
    }

    private float railBottom() {
        return getHeight() - getPaddingBottom()
                - 30f * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth();
        float top = railTop(), bottom = railBottom();
        float mid = (top + bottom) / 2f;
        float half = (bottom - top) / 2f;
        float railW = Math.min(w * 0.34f, 22f * getResources().getDisplayMetrics().density);
        float cx = w / 2f;

        box.set(cx - railW, top, cx + railW, bottom);
        float r = railW;
        c.drawRoundRect(box, r, r, pTrack);

        // the two halves of the travel: red above the notch, green below
        float knobY = mid - lever * half;
        pBrake.setAlpha(180);
        pPower.setAlpha(180);
        box.set(cx - railW, top, cx + railW, Math.max(top + r, knobY));
        c.drawRoundRect(box, r, r, pBrake);
        box.set(cx - railW, Math.min(bottom - r, knobY), cx + railW, bottom);
        c.drawRoundRect(box, r, r, pPower);

        // centre notch, so the off position is findable
        c.drawLine(cx - railW * 1.1f, mid, cx + railW * 1.1f, mid, pNotch);

        // labels
        c.drawText("BRK", cx, top - 6f * getResources().getDisplayMetrics().density, pLabel);
        c.drawText("PWR", cx, bottom + 14f * getResources().getDisplayMetrics().density,
                pLabel);

        // knob
        float kw = railW * 1.9f, kh = 15f * getResources().getDisplayMetrics().density;
        box.set(cx - kw, knobY - kh, cx + kw, knobY + kh);
        c.drawRoundRect(box, kh * 0.6f, kh * 0.6f, pKnob);
        c.drawRoundRect(box, kh * 0.6f, kh * 0.6f, pKnobEdge);

        // what the lever is doing, in words
        String state = lever > 0.03f ? "BRAKE" : lever < -0.03f ? "POWER" : "OFF";
        c.drawText(state, cx, bottom + 34f * getResources().getDisplayMetrics().density,
                pValue);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                float top = railTop(), bottom = railBottom();
                float half = Math.max(1f, (bottom - top) / 2f);
                float mid = (top + bottom) / 2f;
                float v = (mid - e.getY()) / half;      // up = positive (brake)
                setLever(v);
                getParent().requestDisallowInterceptTouchEvent(true);
                if (listener != null) listener.onLever(lever);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
        }
        return super.onTouchEvent(e);
    }
}
