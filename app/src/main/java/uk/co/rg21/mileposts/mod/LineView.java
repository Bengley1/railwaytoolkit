package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.ArrayList;

/** The vertical mileage axis: line parts, quarter-mile ticks, waypoints and the position marker. */
public class LineView extends View {

    private static final int COL_BG = 0xFF101214;
    private static final int COL_AXIS = 0xFFEDEDED;
    private static final int COL_DIM = 0xFF6B6B6B;
    private static final int COL_MARK = 0xFFF2E8A2;

    private RailData data;
    private Locator.Pos pos;
    private LineSpeeds speeds;
    private SpeedRuns runsData;
    private int selectedTrack = -1;
    private float topInset = 0f;      // height of the info bar drawn over this view
    private boolean downDirection = true;

    private final Paint pTrackF = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTrackS = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTrackDim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDiscBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDiscRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDiscText = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean showMarkers = true;
    private boolean showWptDist = true;
    private boolean autoTrack = true;
    private String groupFilter = "";

    private float spanMiles = 4f;
    private float centerDist = Float.NaN;

    private final Paint pAxis = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pDim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pMarker = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pInner = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final GestureDetector gesture;
    private final ScaleGestureDetector scale;

    public LineView(Context c) {
        super(c);
        pAxis.setColor(COL_AXIS);
        pAxis.setStrokeWidth(3f);
        pDim.setColor(COL_DIM);
        pDim.setStrokeWidth(2f);
        pText.setColor(0xFFEDEDED);
        pText.setTextSize(34f);
        pMarker.setColor(COL_MARK);
        pMarker.setStrokeWidth(6f);
        pMarker.setStyle(Paint.Style.STROKE);
        pInner.setColor(COL_BG);
        pTrackF.setColor(0xFF4FC3F7);
        pTrackF.setStrokeWidth(6f);
        pTrackS.setColor(0xFF80CBC4);
        pTrackS.setStrokeWidth(6f);
        pTrackDim.setColor(0xFF3A3F44);
        pTrackDim.setStrokeWidth(6f);
        pDiscBg.setColor(0xFFFFFFFF);
        pDiscBg.setStyle(Paint.Style.FILL);
        pDiscRing.setColor(0xFFD32F2F);
        pDiscRing.setStyle(Paint.Style.STROKE);
        pDiscRing.setStrokeWidth(4f);
        pDiscText.setColor(0xFF000000);
        pDiscText.setTextSize(24f);
        pDiscText.setTextAlign(Paint.Align.CENTER);
        pDiscText.setFakeBoldText(true);

        gesture = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) { return true; }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                autoTrack = false;
                float c = Float.isNaN(centerDist) ? (pos != null ? pos.dist : 0f) : centerDist;
                // dy is (previous - current): a finger moving up is positive, and the axis must
                // follow it, so the window centre moves the other way.
                centerDist = c - dy * (spanMiles / Math.max(1, getHeight()));
                if (centerDist < 0f) centerDist = 0f;
                invalidate();
                return true;
            }
        });

        scale = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                spanMiles = clamp(spanMiles / d.getScaleFactor(), 0.5f, 40f);
                invalidate();
                return true;
            }
        });
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public void setData(RailData d) { this.data = d; if (d != null && pos == null) centerDist = Float.NaN; invalidate(); }

    public void setPos(Locator.Pos p) {
        this.pos = p;
        if (autoTrack && p != null && p.valid) centerDist = p.dist;
        invalidate();
    }

    public void setAutoTrack(boolean v) {
        autoTrack = v;
        if (v && pos != null && pos.valid) centerDist = pos.dist;
        invalidate();
    }

    public boolean isAutoTrack() { return autoTrack; }

    public void setSpeeds(LineSpeeds s) { speeds = s; invalidate(); }

    public void setRuns(SpeedRuns r) { runsData = r; invalidate(); }

    /** Keep the top of the diagram clear of the info bar overlay. */
    public void setTopInset(float px) {
        if (Math.abs(px - topInset) > 1f) {
            topInset = px;
            invalidate();
        }
    }

    /** -1 unknown, 0 slow, 1 fast: highlights the line we believe we are on. */
    public void setSelectedTrack(int track) {
        if (track != selectedTrack) {
            selectedTrack = track;
            invalidate();
        }
    }

    public void setDirection(boolean down) {
        if (down != downDirection) {
            downDirection = down;
            invalidate();
        }
    }

    public void setOptions(boolean markers, boolean wptDist, String filter) {
        showMarkers = markers;
        showWptDist = wptDist;
        groupFilter = filter == null ? "" : filter;
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        scale.onTouchEvent(e);
        gesture.onTouchEvent(e);
        return true;
    }

    /** Speed roundel: white disc, red ring, black number. */
    private void roundel(Canvas c, float x, float y, int mph) {
        if (mph <= 0) return;
        c.drawCircle(x, y, 26f, pDiscBg);
        c.drawCircle(x, y, 26f, pDiscRing);
        c.drawText(String.valueOf(mph), x, y + 9f, pDiscText);
    }

    // ------------------------------------------------- OSM-derived speed runs

    private MaxSpeeds maxSpeeds;
    private String runsLine = null;
    private boolean runsDown = true;
    private final ArrayList<float[]> runs = new ArrayList<>();   // {from, slow, fast}

    public void setMaxSpeeds(MaxSpeeds m) {
        maxSpeeds = m;
        runsLine = null;
        invalidate();
    }

    /** Chainage -> point along the current line, built from the dataset parts. */
    private ArrayList<float[]> profileFor(String line) {
        ArrayList<float[]> prof = new ArrayList<>();
        for (RailData.Part p : data.parts) {
            if (!line.equals(p.line) || p.pts.size() < 2) continue;
            double total = 0;
            double[] cum = new double[p.pts.size()];
            for (int i = 1; i < p.pts.size(); i++) {
                RailData.Pt a = p.pts.get(i - 1), b = p.pts.get(i);
                total += Math.hypot(b.x - a.x, b.y - a.y);
                cum[i] = total;
            }
            if (total <= 0) continue;
            double span = p.end - p.start;
            for (int i = 0; i < p.pts.size(); i++) {
                float c = (float) (p.start + cum[i] / total * span);
                prof.add(new float[]{c, p.pts.get(i).x, p.pts.get(i).y});
            }
        }
        prof.sort((a, b) -> Float.compare(a[0], b[0]));
        return prof;
    }

    private float[] pointAt(ArrayList<float[]> prof, float chainage) {
        if (prof.isEmpty()) return null;
        for (int i = 1; i < prof.size(); i++) {
            float c1 = prof.get(i - 1)[0], c2 = prof.get(i)[0];
            if (chainage >= Math.min(c1, c2) && chainage <= Math.max(c1, c2)) {
                float t = c2 == c1 ? 0f : (chainage - c1) / (c2 - c1);
                float[] a = prof.get(i - 1), b = prof.get(i);
                return new float[]{a[1] + t * (b[1] - a[1]), a[2] + t * (b[2] - a[2])};
            }
        }
        return null;
    }

    /** Rebuild the slow/fast speed runs from the mapped per-track data. */
    private void ensureRuns() {
        if (maxSpeeds == null || data == null || pos == null || pos.line == null) return;
        if (pos.line.equals(runsLine) && runsDown == downDirection) return;

        ArrayList<float[]> prof = profileFor(pos.line);
        if (prof.size() < 2) {
            runsLine = pos.line;
            runsDown = downDirection;
            runs.clear();
            return;
        }

        float from = prof.get(0)[0], to = prof.get(prof.size() - 1)[0];
        if (to < from) {
            float tmp = from;
            from = to;
            to = tmp;
        }
        final float step = 0.1f;                 // sample every tenth of a mile
        ArrayList<float[]> fresh = new ArrayList<>();
        int lastSlow = -2, lastFast = -2;
        for (float c = from; c <= to; c += step) {
            float[] p = pointAt(prof, c);
            float[] q = pointAt(prof, Math.min(c + step, to));
            if (p == null || q == null) continue;
            float dirX = q[0] - p[0], dirY = q[1] - p[1];
            if (!downDirection) {                // travelling towards decreasing chainage
                dirX = -dirX;
                dirY = -dirY;
            }
            double len = Math.hypot(dirX, dirY);
            if (len < 0.5) continue;
            dirX /= len;
            dirY /= len;
            int[] lr = maxSpeeds.sides(p[0], p[1], 90f, dirX, dirY);
            int slow = lr[0], fast = lr[1];
            if (slow == -1 && fast == -1) continue;
            if (slow != lastSlow || fast != lastFast) {
                fresh.add(new float[]{c, slow, fast});
                lastSlow = slow;
                lastFast = fast;
            }
        }
        runs.clear();
        runs.addAll(fresh);
        runsLine = pos.line;
        runsDown = downDirection;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int w = getWidth(), h = getHeight();
        canvas.drawColor(COL_BG);

        if (data == null) {
            centre(canvas, "Loading data...", w, h);
            return;
        }
        if (pos == null) {
            centre(canvas, "Waiting for location...", w, h);
            return;
        }
        if (!pos.inBounds) {
            centre(canvas, "Invalid location", w, h);
            return;
        }

        final float top = 48f + topInset, bottom = h - 48f;
        float centreDist = autoTrack ? pos.dist : (Float.isNaN(centerDist) ? pos.dist : centerDist);
        float half = spanMiles / 2f;
        float start = centreDist - half;
        float end = centreDist + half;
        if (end - start < 0.01f) return;
        final float pxPerMile = (bottom - top) / (end - start);
        final float axisX = 56f;

        // line parts as the spine
        for (RailData.Part p : data.parts) {
            if (p.end < start || p.start > end) continue;
            float yTop = y(p.end, start, pxPerMile, bottom);
            float yBot = y(p.start, start, pxPerMile, bottom);
            canvas.drawRect(axisX, yTop, axisX + 10f,
                    yBot, p.active() ? pAxis : pDim);
        }

        // quarter-mile ticks + whole-mile labels
        int first = (int) Math.ceil(start * 4f);
        int last = (int) Math.floor(end * 4f);
        for (int q = first; q <= last; q++) {
            float d = q / 4f;
            float yy = y(d, start, pxPerMile, bottom);
            if (q % 4 == 0) {
                canvas.drawRect(axisX - 10f, yy - 2f, axisX + 16f, yy + 2f, pAxis);
                canvas.drawText(Math.round(d) + "m", axisX + 24f, yy + 10f, pText);
            } else if (showMarkers) {
                canvas.drawLine(axisX + 10f, yy, axisX + 18f, yy, pDim);
            }
        }

        // two running lines for the direction of travel, roundels from the runs
        // derived by following the OSM ways; the line we think we are on is
        // highlighted and the other is dimmed
        java.util.ArrayList<SpeedRuns.Run> runs = runsData != null && pos != null
                ? runsData.runs(pos.line) : null;
        if (runs != null && !runs.isEmpty()) {
            // use the width of the screen rather than bunching the lines on the left
            final float xSlow = w * 0.56f;
            final float xFast = w * 0.85f;
            canvas.drawLine(xSlow, top, xSlow, bottom,
                    selectedTrack == 1 ? pTrackDim : pTrackS);
            canvas.drawLine(xFast, top, xFast, bottom,
                    selectedTrack == 0 ? pTrackDim : pTrackF);
            pText.setTextSize(28f);
            pText.setTextAlign(Paint.Align.CENTER);
            String dir = downDirection ? "Down" : "Up";
            canvas.drawText(dir + " Slow", xSlow, top - 22f, pText);
            canvas.drawText(dir + " Fast", xFast, top - 22f, pText);
            pText.setTextAlign(Paint.Align.LEFT);

            for (SpeedRuns.Run run : runs) {
                if (run.mph <= 0) continue;
                if (run.to < start || run.from > end) continue;
                float yy = y(run.from, start, pxPerMile, bottom);
                if (yy < top - 4f || yy > bottom + 4f) continue;
                boolean dim = (selectedTrack >= 0 && run.track != selectedTrack);
                float x = run.track == 0 ? xSlow : xFast;
                if (dim) {
                    pDiscText.setAlpha(110);
                    pDiscRing.setAlpha(110);
                    pDiscBg.setAlpha(110);
                }
                roundel(canvas, x, yy, run.mph);
                if (dim) {
                    pDiscText.setAlpha(255);
                    pDiscRing.setAlpha(255);
                    pDiscBg.setAlpha(255);
                }
            }

            float my = y(pos.dist, start, pxPerMile, bottom);
            canvas.drawLine(xSlow - 26f, my, xFast + 26f, my, pMarker);
        }

        // waypoints on the current line
        ArrayList<RailData.Wpt> list = data.byLine.get(pos.line);
        if (list != null) {
            int drawn = 0;
            for (RailData.Wpt wp : list) {
                if (drawn >= 100) break;
                if (wp.dist < start) continue;
                if (wp.dist > end) break;
                if (!wp.added && !groupFilter.isEmpty() && !groupFilter.equals(wp.group)) continue;
                float yy = y(wp.dist, start, pxPerMile, bottom);
                canvas.drawRect(axisX - 2f, yy - 3f, axisX + 22f, yy + 3f, pDim);
                String label = wp.name;
                if (showWptDist && pos.unit != 4) {
                    label = Fmt.dist(wp.dist, pos.unit, false) + " " + wp.name;
                }
                canvas.drawText(label, axisX + 34f, yy + 10f, pText);
                drawn++;
            }
        }

        // position marker
        float yPos = y(pos.dist, start, pxPerMile, bottom);
        if (yPos > top && yPos < bottom) {
            canvas.drawOval(axisX - 18f, yPos - 22f, axisX + 30f, yPos + 22f, pMarker);
            canvas.drawOval(axisX - 8f, yPos - 12f, axisX + 20f, yPos + 12f, pInner);
        }
    }

    private float y(float dist, float start, float pxPerMile, float bottom) {
        return bottom - (dist - start) * pxPerMile;
    }

    private void centre(Canvas c, String s, int w, int h) {
        c.drawText(s, (w - pText.measureText(s)) / 2f, h / 2f, pText);
    }
}
