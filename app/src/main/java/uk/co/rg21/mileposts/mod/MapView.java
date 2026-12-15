package uk.co.rg21.mileposts.mod;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/** Geographic view: track polylines, waypoints and the current position. */
public class MapView extends View {

    private static final int COL_BG = 0xFF101214;

    private RailData data;
    private Locator.Pos pos;

    private float centreX, centreY;
    private TileLayer tiles;
    /** Detailed per-track geometry, drawn only when zoomed in far enough to see it. */
    private TrackDetail detail;
    private TrackPoints posts, nodes;
    private boolean detailTried;
    private long lastDetailLogMs;
    /** Whether the detailed tracks are wanted; on unless switched off. */
    private boolean detailOn = true;
    /** Zoom at which the detail appears, and where posts and nodes follow it. */
    private static final float DETAIL_FROM_MPP = 3.0f;
    private static final float POSTS_FROM_MPP = 0.55f;
    private static final float NODES_FROM_MPP = 0.40f;
    private final android.graphics.Paint pDetail = new android.graphics.Paint();
    /** Dark edge drawn under each track so it stays visible over pale ballast. */
    private final android.graphics.Paint pDetailHalo = new android.graphics.Paint();
    /** Siding and yard track, drawn faint so the running lines read cleanly. */
    private final android.graphics.Paint pDetailFaint = new android.graphics.Paint();
    private final android.graphics.Paint pDetailMid = new android.graphics.Paint();
    private final android.graphics.Paint pPost = new android.graphics.Paint();
    private final android.graphics.Paint pNode = new android.graphics.Paint();
    private final android.graphics.Path detailPath = new android.graphics.Path();
    private boolean satellite = false;
    private float mpp = 2.0f;          // metres per pixel
    private boolean haveCentre;
    private boolean autoTrack = true;
    private boolean headingUp = false;
    private float bearing = 0f;        // displayed rotation, eased toward the target
    private float bearingTarget = 0f;  // direction of travel, degrees from north
    private long lastFrame = 0L;
    private float targetX = Float.NaN, targetY = Float.NaN;
    private long lastPanFrame = 0L;
    /** Where our own position sits vertically: 0.5 = centre, 0.72 = lower down. */
    private static final float ANCHOR_HEADING_UP = 0.80f;
    /** Label outline thickness as a fraction of the text size. */
    private static final float HALO_STROKE_RATIO = 0.13f;
    private float anchorY = 0f;
    /** Sat-nav tilt: view the flat map from above and behind rather than straight down. */
    // Speed-dependent zoom. Slow running needs detail at the front of the train;
    // line speed needs to see the next junction coming.
    private static final float SPEED_ZOOM_SLOW_MPS = 13.4f;   // 30 mph, fully in
    private static final float SPEED_ZOOM_FAST_MPS = 44.7f;   // 100 mph, fully out
    private static final float SPEED_ZOOM_NEAR_MPP = 0.15f;   // the map's own minimum
    private static final float SPEED_ZOOM_FAR_MPP = 1.0f;     // no wider than this
    private static final float TILT_DEG = 55f;
    private static final float TILT_EYE_PX = 9000f;
    private final android.graphics.Matrix tiltMatrix = new android.graphics.Matrix();
    private final android.graphics.Matrix tiltInverse = new android.graphics.Matrix();
    private boolean tiltActive;
    /** Pivot the tilt is applied about, and the pre-tilt distance still safe to draw. */
    private float tiltPivotX, tiltPivotY;
    private float tiltSafeV;      // ahead: negative limit
    /** Pre-tilt screen y of the top and bottom of the visible screen. */
    private float tiltTopPre, tiltBottomPre;
    private float tiltSafeBack;   // behind: positive limit
    private long lastInteraction = 0L;
    private long movingSince = 0L;
    private float speedMps = 0f;
    /** How far the driver has zoomed from the speed-based default, kept across speeds. */
    private float zoomFactor = 1f;
    private long lastZoomFrame;

    public interface FollowListener { void onFollowChanged(boolean following); }
    private FollowListener followListener;
    private String groupFilter = "";

    public interface CandidateListener { void onCandidate(RailData.Wpt w); }

    /** Long-press anywhere on the map: caller decides whether it is a destination or a via. */
    public interface MapLongPressListener { void onMapLongPress(float worldX, float worldY); }

    /** A tap landed on (or near) a named location. */
    public interface LocationTapListener { void onLocationTap(float worldX, float worldY); }
    private LocationTapListener locationTapListener;

    public void setLocationTapListener(LocationTapListener l) { locationTapListener = l; }

    /** Press-and-hold on the blue route line, then drag it somewhere else. */
    public interface RouteDragListener {
        void onRouteDragStart();
        void onRouteDragEnd(float startX, float startY, float endX, float endY);
    }

    private java.util.ArrayList<RailData.Wpt> candidates = new java.util.ArrayList<>();
    private final java.util.ArrayList<android.graphics.RectF> labelRects = new java.util.ArrayList<>();
    private CandidateListener candidateListener;
    private MapLongPressListener longPressListener;
    private RouteDragListener routeDragListener;
    private RailFeatures features;
    private final Paint pCross = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pJunc = new Paint(Paint.ANTI_ALIAS_FLAG);

    private boolean draggingRoute;
    private float dragStartX, dragStartY, dragX, dragY;

    private final Paint pCand = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pLabelBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pRoute = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pWpt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Black outline drawn under label text so it stays legible over imagery. */
    private final Paint pTextHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Town and village names: quieter than station names, with the same halo. */
    private final Paint pPlace = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPlaceMark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pPlaceHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** ELR and mileage, drawn large at the foot of the map. */
    private final Paint pReadout = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pReadoutBg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String readout;
    private String trackLine;
    private final Paint pTrackLine = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Paint pMark = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Dark edge around the train arrow, so it reads against bright imagery. */
    private final Paint pTrainEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path trainPath = new Path();
    /** The countdown line: yellow, with a dark edge so it shows on pale imagery. */
    private final Paint pMarkLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pMarkLineEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Sideways nudge of the drawn marker onto its own track, in metres. */
    private float markerDx, markerDy;
    /** The line drawn across the track where the rear-clear countdown will finish. */
    private boolean markLineOn;
    private float markLineX, markLineY, markLineBearing;
    private final Path path = new Path();

    private final GestureDetector gesture;
    private final ScaleGestureDetector scale;

    public MapView(Context c) {
        super(c);
        pTrack.setColor(0xFFE8E8C8);
        pTrack.setStyle(Paint.Style.STROKE);
        pTrack.setStrokeWidth(2.5f);
        pWpt.setColor(0xFFF2E8A2);
        pCand.setColor(0xFFFF9F1C);
        pBg.setColor(0xFF101214);
        pLabelBg.setColor(0xE6101214);
        pRoute.setColor(0xFF4FC3F7);
        pRoute.setStyle(Paint.Style.STROKE);
        pRoute.setStrokeWidth(7f);
        // The detail sits under the route and under the followed line: it is context, not
        // the subject, and is faded in as the map closes on it.
        pDetail.setColor(0xFFE8E8C8);
        pDetailMid.setColor(0xFFD8D8B8);
        pDetailMid.setStyle(Paint.Style.STROKE);
        pDetailFaint.setColor(0x66E8E8C8);
        pDetailFaint.setStyle(Paint.Style.STROKE);
        pDetail.setStyle(Paint.Style.STROKE);
        pDetail.setStrokeWidth(2f);
        // A dark edge under each track. Against pale ballast a thin cream line disappears,
        // which is why the railway looked absent at the closest zoom even though it was
        // being drawn; the halo makes the same line read on any background.
        pDetailHalo.setColor(0xFF101010);
        pDetailHalo.setStyle(Paint.Style.STROKE);
        pDetailHalo.setStrokeWidth(2f);
        pDetailHalo.setAlpha(110);
        pPost.setStyle(Paint.Style.STROKE);
        pPost.setStrokeWidth(1.5f);
        pPost.setColor(0xFF9FB2BE);
        pNode.setStyle(Paint.Style.STROKE);
        pNode.setStrokeWidth(1.5f);
        pNode.setColor(0xFFB26565);
        pText.setColor(0xFFEDEDED);
        pText.setTextSize(34f);
        // Roboto Medium: heavier than regular without the bulk of a full bold, which
        // is what mapping apps use for labels over imagery
        pText.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        // halo: stroked pass behind the fill, black so pale text survives bright
        // satellite imagery; width and size are synced to pText in drawTextUpright
        pTextHalo.setColor(0xE6000000);
        pTextHalo.setStyle(Paint.Style.STROKE);
        pTextHalo.setStrokeJoin(Paint.Join.ROUND);
        pTextHalo.setStrokeCap(Paint.Cap.ROUND);
        pTextHalo.setStrokeWidth(34f * HALO_STROKE_RATIO);
        // Places are context, not navigation: quieter colour and a lighter weight than
        // station names so they never compete with the railway's own labels.
        pPlace.setColor(0xFFC3CCD4);
        pPlace.setTextSize(28f);
        pPlace.setTypeface(android.graphics.Typeface.create("sans-serif",
                android.graphics.Typeface.NORMAL));
        pPlaceMark.setColor(0xFFC3CCD4);
        pPlaceMark.setStyle(Paint.Style.STROKE);
        pPlaceMark.setStrokeWidth(2.5f);
        pPlaceHalo.setColor(0xE6000000);
        pPlaceHalo.setStyle(Paint.Style.STROKE);
        pReadout.setColor(0xFFFFFFFF);
        pReadout.setTextSize(44f);
        pReadout.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        // same dark translucent family as the speedo badge

        pReadoutBg.setColor(0xCC202327);
        pReadoutBg.setStyle(Paint.Style.FILL);
        pTrackLine.setColor(0xFFE8E8C8);
        pTrackLine.setTextSize(30f);
        pTrackLine.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        pPlaceHalo.setStrokeJoin(Paint.Join.ROUND);
        pPlaceHalo.setStrokeCap(Paint.Cap.ROUND);
        // the train arrow: red so it stands apart from the pale station dots
        pMark.setColor(0xFFFF3B30);
        pTrainEdge.setColor(0xCC000000);
        pTrainEdge.setStyle(Paint.Style.STROKE);
        pTrainEdge.setStrokeWidth(3.5f);
        pTrainEdge.setStrokeJoin(Paint.Join.ROUND);
        pMarkLine.setColor(0xFFFFD24D);
        pMarkLine.setStyle(Paint.Style.STROKE);
        pMarkLine.setStrokeWidth(5.0f);
        pMarkLineEdge.setColor(0xCC000000);
        pMarkLineEdge.setStyle(Paint.Style.STROKE);
        pMarkLineEdge.setStrokeWidth(9.0f);
        pCross.setColor(0xFFFFB74D);
        pCross.setStyle(Paint.Style.STROKE);
        pCross.setStrokeWidth(2.5f);
        pJunc.setColor(0xFF9CCC65);
        pJunc.setStyle(Paint.Style.STROKE);
        pJunc.setStrokeWidth(2.5f);

        gesture = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) { return true; }

            @Override
            public void onLongPress(MotionEvent e) {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                float[] tw2 = new float[2];
                screenToWorld(e.getX(), e.getY(), tw2);
                float wx = tw2[0];
                float wy = tw2[1];

                // holding the blue line means "take the route this way"
                if (routeX != null && routeX.length > 1
                        && distanceToRoutePx(e.getX(), e.getY()) < 48f) {
                    draggingRoute = true;
                    dragStartX = wx;
                    dragStartY = wy;
                    dragX = wx;
                    dragY = wy;
                    if (routeDragListener != null) routeDragListener.onRouteDragStart();
                    invalidate();
                    return;
                }
                if (longPressListener != null) longPressListener.onMapLongPress(wx, wy);
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                // Search pins take precedence while they are up: the user has been told to
                // tap one. This has to be checked before the general location listener,
                // which is always installed and used to swallow every tap.
                if (!candidates.isEmpty() && candidateListener != null) {
                    for (int i = 0; i < labelRects.size() && i < candidates.size(); i++) {
                        if (labelRects.get(i).contains(e.getX(), e.getY())) {
                            candidateListener.onCandidate(candidates.get(i));
                            return true;
                        }
                    }
                    float[] tw2 = new float[2];
                    screenToWorld(e.getX(), e.getY(), tw2);
                    RailData.Wpt best = null;
                    float bestD = Float.MAX_VALUE;
                    for (RailData.Wpt w : candidates) {
                        float d = (float) Math.hypot(w.x - tw2[0], w.y - tw2[1]);
                        if (d < bestD) { bestD = d; best = w; }
                    }
                    if (best != null && bestD / mpp < 60f) {
                        candidateListener.onCandidate(best);
                        return true;
                    }
                }
                if (locationTapListener != null) {
                    float[] tw = new float[2];
                    screenToWorld(e.getX(), e.getY(), tw);
                    locationTapListener.onLocationTap(tw[0], tw[1]);
                    return true;
                }
                return false;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                setFollow(false);
                // GestureDetector reports (previous - current), so a finger moving right/up gives
                // positive dx/dy. Screen y is inverted against world northing, hence the -dy.
                float pdx = dx, pdy = dy;
                if (headingUp) {
                    // the drag arrives in screen pixels; rotate it back into world axes
                    double a = Math.toRadians(bearing);
                    double c = Math.cos(a), s = Math.sin(a);
                    pdx = (float) (dx * c - dy * s);
                    pdy = (float) (dx * s + dy * c);
                }
                centreX += pdx * mpp;
                centreY -= pdy * mpp;
                invalidate();
                return true;
            }
        });
        scale = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                mpp = Math.max(0.15f, Math.min(60f, mpp / d.getScaleFactor()));
                // remember the pinch as a ratio, so the map still opens out with speed
                zoomFactor = Math.max(0.3f, Math.min(4f, mpp / baseMpp()));
                invalidate();
                return true;
            }
        });
    }

    public void setData(RailData d) { data = d; invalidate(); }

    public void setCandidateListener(CandidateListener l) { candidateListener = l; }

    public void setLongPressListener(MapLongPressListener l) { longPressListener = l; }

    public void setRouteDragListener(RouteDragListener l) { routeDragListener = l; }

    public void setFeatures(RailFeatures f) { features = f; invalidate(); }

    /** Shortest distance in pixels from a screen point to the drawn route. */
    private float distanceToRoutePx(float px, float py) {
        if (routeX == null || routeX.length < 2) return Float.MAX_VALUE;
        float[] wpt = new float[2];
        screenToWorld(px, py, wpt);
        float best = Float.MAX_VALUE;
        for (int i = 1; i < routeX.length; i++) {
            float ax = routeX[i - 1], ay = routeY[i - 1];
            float bx = routeX[i], by = routeY[i];
            float vx = bx - ax, vy = by - ay;
            float l2 = vx * vx + vy * vy;
            float t = l2 <= 0f ? 0f : ((wpt[0] - ax) * vx + (wpt[1] - ay) * vy) / l2;
            if (t < 0f) t = 0f;
            else if (t > 1f) t = 1f;
            float d = (float) Math.hypot(wpt[0] - (ax + t * vx), wpt[1] - (ay + t * vy));
            if (d < best) best = d;
        }
        return best / mpp;                 // back to pixels
    }

    public float getMetresPerPixel() { return mpp; }

    /**
     * Jump straight to a world position at a chosen zoom.
     *
     * <p>Looking at somewhere the user picked means they are not asking to follow the
     * train, so this releases follow and restarts the idle timer. Without that the
     * next GPS fix snapped the map straight back to the current position, which made
     * it impossible to pick a search result while the train was moving.
     */
    public void centreOn(float x, float y, float metresPerPixel) {
        setFollow(false);
        lastInteraction = android.os.SystemClock.uptimeMillis();
        movingSince = 0L;
        centreX = x;
        centreY = y;
        haveCentre = true;
        mpp = metresPerPixel;
        invalidate();
    }

    /**
     * Centre on the train, wherever the arrow is drawn. The follow chip used to pass the
     * matched point in, which is the railway rather than the fix, so pressing it took the
     * view back to the line instead of to the arrow.
     */
    public void centreOnTrain(float metresPerPixel) {
        android.util.Log.d("MapDbg", "centreOnTrain: pos=" + (pos == null ? "null"
                : Math.round(pos.x) + "," + Math.round(pos.y) + " valid=" + pos.valid)
                + " raw=" + Math.round(rawX) + "," + Math.round(rawY)
                + " -> " + Math.round(trainX()) + "," + Math.round(trainY())
                + " centre was " + Math.round(centreX) + "," + Math.round(centreY));
        if (pos == null || !pos.valid) return;
        setFollow(false);
        centreX = trainX();
        centreY = trainY();
        targetX = centreX;
        targetY = centreY;
        haveCentre = true;
        mpp = metresPerPixel;
        invalidate();
    }

    /** Show search candidates as pins and frame them on screen. */
    public void setCandidates(java.util.ArrayList<RailData.Wpt> list, boolean fit) {
        candidates = list == null ? new java.util.ArrayList<>() : list;
        if (fit && !candidates.isEmpty()) fitToCandidates();
        invalidate();
    }

    public void clearCandidates() {
        candidates = new java.util.ArrayList<>();
        invalidate();
    }

    private void fitToCandidates() {
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (RailData.Wpt w : candidates) {
            minX = Math.min(minX, w.x); maxX = Math.max(maxX, w.x);
            minY = Math.min(minY, w.y); maxY = Math.max(maxY, w.y);
        }
        centreX = (minX + maxX) / 2f;
        centreY = (minY + maxY) / 2f;
        haveCentre = true;
        setFollow(false);               // do not snap back to the GPS fix
        final float spanX = Math.max(250f, maxX - minX);
        final float spanY = Math.max(250f, maxY - minY);
        // Defer to a layout pass: at search time the view may not be measured yet.
        post(() -> {
            int w = getWidth(), h = getHeight();
            if (w < 50 || h < 50) {
                w = Math.max(w, 1080);
                h = Math.max(h, 1800);
            }
            float needX = spanX / Math.max(1, w - 200);
            float needY = spanY / Math.max(1, h - 500);
            mpp = Math.max(0.4f, Math.min(12f, Math.max(needX, needY)));
            android.util.Log.i("MapView", "fit: span=" + spanX + "x" + spanY
                    + " view=" + getWidth() + "x" + getHeight() + " mpp=" + mpp
                    + " centre=" + centreX + "," + centreY);
            invalidate();
        });
    }

    private float[] routeX, routeY;

    /** Where the drawn route begins and ends, in metres from the train and the destination. */
    private void logRouteEnds(RouteGraph g, RouteGraph.Route r) {
        if (routeX == null || routeX.length < 2 || g == null || r == null) return;
        int n = r.nodes.length;
        float trainX = pos != null && pos.valid ? pos.x : g.nodeX(r.nodes[0]);
        float trainY = pos != null && pos.valid ? pos.y : g.nodeY(r.nodes[0]);
        double start = Math.hypot(routeX[0] - trainX, routeY[0] - trainY);
        double end = Math.hypot(routeX[routeX.length - 1] - g.nodeX(r.nodes[n - 1]),
                routeY[routeY.length - 1] - g.nodeY(r.nodes[n - 1]));
        android.util.Log.d("TrackDetail", "route drawn: begins " + Math.round(start)
                + " m from the train, ends " + Math.round(end) + " m from the destination, "
                + routeX.length + " points");
    }

    /** Highlight the planned route (world coordinates pulled from the graph). */
    public void setRoute(RouteGraph g, RouteGraph.Route r) {
        setRoute(g, r, 0);
    }

    /**
     * @param dirPref 1 travelling up (mileage falling), 2 travelling down (mileage rising),
     *                0 when the direction is not known
     */
    public void setRoute(RouteGraph g, RouteGraph.Route r, int dirPref) {
        setRoute(g, r, dirPref, 0);
    }

    /** The same, also preferring the road the train is actually on. */
    public void setRoute(RouteGraph g, RouteGraph.Route r, int dirPref, int classPref) {
        if (g == null || r == null) {
            routeX = null;
            routeY = null;
        } else {
            // The route is drawn along the ELR line: the graph's own nodes, joined up.
            //
            // Drawing it along the detailed track model was tried and withdrawn. It put the line
            // on the correct individual track where it worked, but the model's tracks are pieces
            // that do not always meet, and every attempt to start or finish the drawn path at a
            // point rather than at a track end either began the line kilometres away from the
            // train, ran it back on itself, or drew it twice. A single line on the centre of the
            // route is worth more than an occasionally precise one that is sometimes wrong.
            routeX = new float[r.nodes.length];
            routeY = new float[r.nodes.length];
            for (int i = 0; i < r.nodes.length; i++) {
                routeX[i] = g.nodeX(r.nodes[i]);
                routeY[i] = g.nodeY(r.nodes[i]);
            }
            logRouteEnds(g, r);
        }
        invalidate();
    }

    /**
     * How far a point is from the drawn route line, in metres.
     *
     * @return the distance, or -1 when there is no route to measure against
     */
    public float distanceToRoute(float x, float y) {
        if (routeX == null || routeX.length < 2) return -1f;
        float best = Float.MAX_VALUE;
        for (int i = 1; i < routeX.length; i++) {
            float ax = routeX[i - 1], ay = routeY[i - 1];
            float bx = routeX[i], by = routeY[i];
            float dx = bx - ax, dy = by - ay;
            float len2 = dx * dx + dy * dy;
            float t = len2 < 0.01f ? 0f : ((x - ax) * dx + (y - ay) * dy) / len2;
            t = Math.max(0f, Math.min(1f, t));
            float px = ax + t * dx, py = ay + t * dy;
            float d = (float) Math.hypot(x - px, y - py);
            if (d < best) best = d;
        }
        return best;
    }

    public void setFilter(String filter) {
        groupFilter = filter == null ? "" : filter;
        invalidate();
    }

    /** The fix exactly as it arrived, before it was matched to a line. */
    private float rawX = Float.NaN, rawY = Float.NaN;


    /**
     * The arrow is drawn where the train actually is, not where the line match put it.
     * Matching decides which line and mileage to report; when the nearest line is 87 m
     * away, drawing the arrow on that line put the train on the wrong side of a station
     * while the offset readout said as much.
     */
    public void setRawPos(float x, float y) {
        rawX = x;
        rawY = y;
    }

    /**
     * Where the train is: the matched point, unless the match is a long way off, in which
     * case the fix. The marker and everything that centres on the train have to agree,
     * or the follow chip lands somewhere other than the arrow.
     */
    private float trainX() {
        // Always the fix when there is one. Switching between the fix and the matched point
        // at a distance threshold made the arrow hop sideways as it crossed that threshold,
        // which is exactly what it looked like: a marker jumping between the rails.
        if (!Float.isNaN(rawX)) return rawX;
        return pos == null ? 0f : pos.x;
    }

    private float trainY() {
        if (!Float.isNaN(rawY)) return rawY;
        return pos == null ? 0f : pos.y;
    }

    public void setPos(Locator.Pos p) {
        pos = p;
        if (p != null && p.valid) {
            if (!haveCentre) {
                centreX = trainX();
                centreY = trainY();
                haveCentre = true;
            }
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (speedMps > 0.3f) {
                if (movingSince == 0L) movingSince = nowMs;
            } else {
                movingSince = 0L;
            }
            // moving for 10 s without being touched: follow the train again. Not while
            // search pins are up, though: the user is choosing somewhere to go.
            if (!autoTrack && movingSince != 0L
                    && nowMs - movingSince > 10000L
                    && nowMs - lastInteraction > 10000L
                    && candidates.isEmpty()) {
                setFollow(true);
                centreX = trainX();
                centreY = trainY();
                targetX = trainX();
                targetY = trainY();
                haveCentre = true;
            }
            if (autoTrack) {
                if (headingUp) {
                    targetX = trainX();
                    targetY = trainY();
                    postInvalidateOnAnimation();
                } else {
                    // north up: snap, exactly as it always did
                    centreX = trainX();
                    centreY = trainY();
                    anchorY = 0f;
                }
            }
        }
        invalidate();
    }

    /**
     * Switch rotation only: no re-centring and no change to following.
     *
     * <p>Used when the map is temporarily shown north-up, for instance while browsing
     * a search result. Restoring heading-up is then a decision for the caller rather
     * than a side effect of this call.
     */
    public void setHeadingUpQuiet(boolean v) {
        if (v != headingUp) {
            headingUp = v;
            anchorY = 0f;
            invalidate();
        }
    }

    /** Rotate the map so the direction of travel points up the screen. */
    public void setHeadingUp(boolean v) {
        if (v != headingUp) {
            headingUp = v;
            // re-centre on the train, and drop any heading-up offset, so the dot
            // sits centred in north-up and low in heading-up
            anchorY = 0f;
            if (pos != null && pos.valid) {
                centreX = trainX();
                centreY = trainY();
                targetX = trainX();
                targetY = trainY();
                haveCentre = true;
            }
            autoTrack = true;
            invalidate();
        }
    }

    public boolean isHeadingUp() { return headingUp; }

    /** Direction of travel in degrees from north, used when heading-up is on. */
    public void setBearing(float deg) {
        if (!Float.isFinite(deg)) {
            if (!warnedBadBearing) {
                warnedBadBearing = true;
                android.util.Log.d("MapDbg", "ignoring non-finite bearing");
            }
            return;
        }
        if (Float.isNaN(deg)) return;
        float d = ((deg % 360f) + 360f) % 360f;
        if (Math.abs(d - bearingTarget) < 0.05f) return;
        bearingTarget = d;
        if (headingUp) postInvalidateOnAnimation();
    }

    /** Called with the current speed so follow mode can resume on its own. */
    public void setSpeed(float mps) {
        if (Math.abs(mps - speedMps) < 0.2f) return;
        speedMps = mps;
        if (headingUp && autoTrack) postInvalidateOnAnimation();
    }

    /** False once the user has panned away from the train. */
    public boolean isFollowing() { return autoTrack; }

    public void setFollowListener(FollowListener l) { followListener = l; }

    private void setFollow(boolean v) {
        if (autoTrack != v) {
            autoTrack = v;
            if (followListener != null) followListener.onFollowChanged(v);
        }
    }

    public void setAutoTrack(boolean v) {
        setFollow(v);
        if (v && pos != null && pos.valid) { centreX = trainX(); centreY = trainY(); }
        invalidate();
    }

    /** Screen pixels to world metres, honouring the heading-up rotation. */
    private void screenToWorld(float sx, float sy, float[] out) {
        float dx = sx - getWidth() / 2f;
        float dy = sy - getHeight() / 2f - (headingUp ? anchorY : 0f);
        if (headingUp) {
            double a = Math.toRadians(bearing);
            double c = Math.cos(a), s = Math.sin(a);
            float rx = (float) (dx * c - dy * s);
            float ry = (float) (dx * s + dy * c);
            dx = rx;
            dy = ry;
        }
        out[0] = centreX + dx * mpp;
        out[1] = centreY - dy * mpp;
    }

    /**
     * Label anchor pushed sideways from a point on the track: the offset is applied
     * perpendicular to the railway in world space, so it rotates with the map and
     * always leaves the line clear.
     */
    private float labelOffsetX(float px) {
        double b = Math.toRadians(pos != null ? pos.bearing : 0f);
        return (float) (Math.cos(b) * px * mpp);
    }

    private float labelOffsetY(float px) {
        double b = Math.toRadians(pos != null ? pos.bearing : 0f);
        return (float) (-Math.sin(b) * px * mpp);
    }

    /**
     * Text that reads horizontally even when the map is rotated, with a black
     * outline so station and junction names stay readable over pale ground,
     * water and bright satellite imagery.
     */
    /**
     * Map-space point to final screen point, undoing the heading rotation and the tilt.
     * Labels are drawn with an identity canvas at the result, so they stay square to the
     * screen instead of lying on the tilted ground.
     */
    private void screenPoint(float[] p) {
        if (!headingUp) return;
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        double b = Math.toRadians(-bearing);
        double cosb = Math.cos(b), sinb = Math.sin(b);
        float dx = p[0] - cx, dy = p[1] - cy;
        float rx = (float) (dx * cosb - dy * sinb) + cx;
        float ry = (float) (dx * sinb + dy * cosb) + cy + anchorY;
        if (tiltActive) {
            float px = cx, py = cy + anchorY;
            float u = rx - px, v = ry - py;
            double th = Math.toRadians(TILT_DEG);
            float s = (float) Math.sin(th), c = (float) Math.cos(th);
            // Reject only what is at or behind the eye, where the projection inverts. The
            // old test allowed a fixed number of pre-tilt pixels ahead, which is 823 px of
            // screen and therefore only ~120 m of ground at the closest zoom: every track
            // was cut off just ahead of the train. Ahead the divisor only grows, so the
            // projection stays well behaved however far the point is.
            float den = TILT_EYE_PX - s * v;
            if (den < 8f) {
                p[0] = -1e6f;
                p[1] = -1e6f;
                return;
            }
            rx = px + TILT_EYE_PX * u / den;
            ry = py + c * TILT_EYE_PX * v / den;
        }
        p[0] = rx;
        p[1] = ry;
    }

    /**
     * Map-space screen point to final screen point, returning false when it lies past the
     * tilt's horizon. Used to draw the long polylines with an identity canvas: leaving
     * them under the perspective meant a stroke near the horizon was scaled without limit
     * and filled the screen with track colour.
     */
    /**
     * The detailed track model, drawn beneath everything else when the map is close enough
     * for individual tracks to be told apart.
     *
     * <p>The extra tracks are context - loops, sidings, the other roads through a station -
     * so they are dimmed and fade in as the map closes, rather than appearing all at once
     * as a change of appearance.
     */
    private boolean drawTrackDetail(Canvas canvas, float halfW, float halfH,
                                    float minX, float minY, float maxX, float maxY) {
        if (!detailTried) {
            detailTried = true;
            TrackDetail d = new TrackDetail();
            if (d.load(getContext().getAssets(), "trackdetail_gb.bin")) {
                detail = d;
                TrackPoints p = new TrackPoints();
                if (p.load(getContext().getAssets(), "mileageposts_gb.bin")) posts = p;
                TrackPoints n = new TrackPoints();
                if (n.load(getContext().getAssets(), "tracknodes_gb.bin")) nodes = n;
            }
        }
        if (!detailOn || detail == null || !detail.isLoaded() || mpp > DETAIL_FROM_MPP) {
            return false;
        }

        float fade = (DETAIL_FROM_MPP - mpp) / (DETAIL_FROM_MPP - 0.5f);
        fade = Math.max(0.3f, Math.min(1f, fade));
        pDetail.setAlpha((int) (232 * fade));
        float detailWidth = mpp < 0.3f ? 3.2f : (mpp < 0.5f ? 2.6f : 1.7f);
        pDetail.setStrokeWidth(detailWidth);
        pDetailHalo.setStrokeWidth(detailWidth + 2.2f);
        pDetailHalo.setAlpha((int) (120 * fade));

        final int[] drawnCount = {0};
        detail.linesIn(minX, minY, maxX, maxY, (xs, ys, n, cls, weight) -> {
            drawnCount[0]++;
            detailPath.reset();
            boolean started = false;
            for (int i = 0; i < n; i++) {
                float[] s = {halfW + (xs[i] - centreX) / mpp,
                        halfH - (ys[i] - centreY) / mpp};
                if (!projectPoint(s)) {
                    started = false;
                    continue;
                }
                if (!started) {
                    detailPath.moveTo(s[0], s[1]);
                    started = true;
                } else {
                    detailPath.lineTo(s[0], s[1]);
                }
            }
            // Every track the same weight. Grading them by kind was wrong in practice: the
            // model numbers its links with instance suffixes that are mostly absent from the
            // published table, so real running lines were drawn as though they were sidings.
            // One weight cannot be wrong in that way.
            canvas.drawPath(detailPath, pDetailHalo);
            canvas.drawPath(detailPath, pDetail);
        });

        // Mileage posts: the authoritative mileage, far enough in that they do not clutter
        if (posts != null && mpp <= POSTS_FROM_MPP) {
            pPost.setAlpha((int) (200 * Math.min(1f, (POSTS_FROM_MPP - mpp) / 0.25f + 0.4f)));
            for (int i = 0, n = posts.count(); i < n; i++) {
                float px = posts.x(i), py = posts.y(i);
                if (px < minX || px > maxX || py < minY || py > maxY) continue;
                float[] s = {halfW + (px - centreX) / mpp, halfH - (py - centreY) / mpp};
                if (!projectPoint(s)) continue;
                canvas.drawLine(s[0] - 3f, s[1], s[0] + 3f, s[1], pPost);
            }
        }
        // Pointwork: where tracks meet, sized by how many do
        if (nodes != null && mpp <= NODES_FROM_MPP) {
            pNode.setAlpha((int) (170 * Math.min(1f, (NODES_FROM_MPP - mpp) / 0.2f + 0.4f)));
            for (int i = 0, n = nodes.count(); i < n; i++) {
                float px = nodes.x(i), py = nodes.y(i);
                if (px < minX || px > maxX || py < minY || py > maxY) continue;
                float[] s = {halfW + (px - centreX) / mpp, halfH - (py - centreY) / mpp};
                if (!projectPoint(s)) continue;
                canvas.drawCircle(s[0], s[1], 2.5f, pNode);
            }
        }
        long nowD = android.os.SystemClock.uptimeMillis();
        if (nowD - lastDetailLogMs > 2000L) {
            lastDetailLogMs = nowD;
            android.util.Log.d("MapDbg", "detail drew " + drawnCount[0] + " tracks, mpp="
                    + mpp + " box=" + Math.round(maxX - minX) + "x" + Math.round(maxY - minY)
                    + " centre=" + Math.round(centreX) + "," + Math.round(centreY)
                    + " stroke=" + pDetail.getStrokeWidth() + " alpha=" + pDetail.getAlpha());
        }
        return true;
    }

    /** Turn the detailed tracks on or off; the map redraws on the next frame. */
    public void setTrackDetail(boolean on) {
        detailOn = on;
        invalidate();
    }

    private boolean projectPoint(float[] p) {
        screenPoint(p);
        // A NaN or infinite coordinate poisons the whole Path, so one bad point used to
        // blank the entire line rather than just that segment. Report it once and drop
        // the point instead.
        if (!Float.isFinite(p[0]) || !Float.isFinite(p[1])) {
            if (!warnedBadPoint) {
                warnedBadPoint = true;
                android.util.Log.d("MapDbg", "dropping a non-finite screen point"
                        + " bearing=" + bearing + " mpp=" + mpp);
            }
            return false;
        }
        return p[0] != -1e6f;
    }

    private boolean warnedBadPoint;
    private boolean warnedBadBearing;
    private long lastNoTrackMs;

    private void drawTextUpright(Canvas c, String s, float x, float y, Paint p) {
        drawTextUpright(c, s, x, y, p, pTextHalo);
    }

    /** Same, with an explicit halo paint for text that uses its own colour and size. */
    private void drawTextUpright(Canvas c, String s, float x, float y, Paint p, Paint halo) {
        halo.setTextSize(p.getTextSize());
        halo.setTextAlign(p.getTextAlign());
        // same typeface as the fill, or the outline traces different glyph shapes
        halo.setTypeface(p.getTypeface());
        halo.setStrokeWidth(p.getTextSize() * HALO_STROKE_RATIO);
        float[] pos = {x, y};
        screenPoint(pos);
        drawTextScreen(c, s, pos[0], pos[1], p, halo);
    }

    /**
     * Draw text in screen coordinates. The halo is sized from the fill paint here so
     * every caller gets one: drawing the fill straight after the outline without this
     * left the outline at stroke width 0 and labels lost their black edging.
     */
    private void drawTextScreen(Canvas c, String s, float x, float y, Paint p, Paint halo) {
        halo.setTextSize(p.getTextSize());
        halo.setTextAlign(p.getTextAlign());
        halo.setTypeface(p.getTypeface());
        halo.setStrokeWidth(p.getTextSize() * HALO_STROKE_RATIO);
        c.save();
        c.setMatrix(null);
        c.drawText(s, x, y, halo);
        c.drawText(s, x, y, p);
        c.restore();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (tiltActive) {
            // The map is drawn through a perspective transform, so a touch has to be
            // mapped back onto the flat map before hit-testing. MotionEvent.transform
            // ignores the perspective terms, so the point is mapped explicitly and the
            // event shifted by the difference instead.
            MotionEvent plain = MotionEvent.obtain(e);
            float[] p = {e.getX(), e.getY()};
            tiltInverse.mapPoints(p);
            plain.offsetLocation(p[0] - e.getX(), p[1] - e.getY());
            boolean handled = handleTouch(plain);
            plain.recycle();
            return handled;
        }
        return handleTouch(e);
    }

    private boolean handleTouch(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            lastInteraction = android.os.SystemClock.uptimeMillis();
        }
        if (draggingRoute) {
            if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                float[] dp = new float[2];
                screenToWorld(e.getX(), e.getY(), dp);
                dragX = dp[0];
                dragY = dp[1];
                invalidate();
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_UP
                    || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                float[] dp2 = new float[2];
                screenToWorld(e.getX(), e.getY(), dp2);
                dragX = dp2[0];
                dragY = dp2[1];
                draggingRoute = false;
                if (e.getActionMasked() == MotionEvent.ACTION_UP && routeDragListener != null) {
                    routeDragListener.onRouteDragEnd(dragStartX, dragStartY, dragX, dragY);
                }
                invalidate();
                return true;
            }
            return true;
        }
        scale.onTouchEvent(e);
        gesture.onTouchEvent(e);
        return true;
    }

    /**
     * Give back what the imagery is holding.
     *
     * <p>Pixels live in native memory, and the tile cache is the biggest single user of it -
     * a hundred and twenty-eight megabytes at its cap. When the phone is in a pocket and the
     * recording runs in the service, none of that imagery can be seen, and holding it is what
     * got the process killed by the low-memory killer overnight. Called when the screen goes
     * away, and when Android says memory is short.
     */
    public void trimMemory(boolean aggressive) {
        if (tiles != null) {
            if (aggressive) tiles.clear();
            else tiles.trimTo(16 * 1024 * 1024);
            android.util.Log.d("Tiles", "trimmed: " + (aggressive ? "cleared" : "to 16 MB"));
        }
    }

    /** The screen is in front again: let the tile cache grow back to its budget. */
    public void restoreTileMemory() {
        if (tiles != null) tiles.restoreMemory();
    }

    public void setSatellite(boolean on) {
        android.util.Log.d("Tiles", "setSatellite " + on);
        satellite = on;
        if (on && tiles == null) {
            tiles = new TileLayer(getContext().getCacheDir());
            tiles.setOnLoaded(new Runnable() {
                @Override
                public void run() {
                    postInvalidateOnAnimation();
                }
            });
        }
        invalidate();
    }

    /**
     * Distance from the bottom of the map to the foot of the readout box, in pixels. The
     * speedo and TL button use the same inset so their bottoms line up with it.
     */
    public static float readoutBottomInsetPx(android.content.Context c) {
        return 14f * c.getResources().getDisplayMetrics().density;
    }
    /** The road under the train, e.g. "Up Main Fast"; null hides the badge. */
    public void setTrackLine(String s) {
        if (s == null ? trackLine == null : s.equals(trackLine)) return;
        trackLine = s;
        invalidate();
    }

    /** The running lines beside a point, leftmost first as seen facing {@code travelDeg}. */
    public java.util.List<TrackDetail.FormationRoad> formationAt(float x, float y,
                                                                 float travelDeg) {
        if (detail == null || !detail.isLoaded()) return new java.util.ArrayList<>();
        return detail.formationAt(x, y, travelDeg);
    }

    /** The road under the train, or null when the fix cannot tell two roads apart. */
    public String trackNameAt(float x, float y) {
        return trackNameUnder(x, y, null);
    }

    /** The same, also returning where that road runs, so the marker can be put on it. */
    public String trackNameUnder(float x, float y, float[] outXY) {
        return trackNameUnder(x, y, 14f, outXY);
    }

    /** The same, with the search radius set by how good the fix is. */
    public String trackNameUnder(float x, float y, float radius, float[] outXY) {
        if (detail == null || !detail.isLoaded()) return null;
        return detail.trackUnder(x, y, radius, 2.0f, outXY);
    }

    /**
     * The road under the train, using the direction of travel to separate two tracks a fix
     * cannot tell apart. Britain runs on the left, so of two roads the one to the left of
     * the way we are going is the one we are on.
     *
     * @param travelDeg direction of travel in degrees from true north, NaN to refuse
     */
    public String trackNameUnder(float x, float y, float radius, float[] outXY,
                                 float travelDeg) {
        if (detail == null || !detail.isLoaded()) return null;
        return detail.trackUnder(x, y, radius, 2.0f, outXY, travelDeg);
    }

    /**
     * The same, keeping to the road already believed to be ours while it is still there.
     *
     * @param preferred the road last reported, or null at the start of a run
     */
    public String trackNameUnder(float x, float y, float radius, float[] outXY,
                                 float travelDeg, String preferred) {
        if (detail == null || !detail.isLoaded()) return null;
        return detail.trackUnder(x, y, radius, 2.0f, outXY, travelDeg, preferred);
    }

    /**
     * The same, ignoring sidings and loops while the train is moving: a train at speed is on
     * a running line, and near a station a siding a few metres away will otherwise win on
     * distance alone whenever the fix has drifted across the formation.
     */
    public String trackNameUnder(float x, float y, float radius, float[] outXY,
                                 float travelDeg, String preferred, boolean preferRunning) {
        if (detail == null || !detail.isLoaded()) return null;
        return detail.trackUnder(x, y, radius, 2.0f, outXY, travelDeg, preferred, preferRunning);
    }

    /**
     * Nudge the marker sideways onto the track it is really on.
     *
     * <p>The line the app routes by is one polyline per ELR - a centre line - so the arrow sits
     * between the rails of a two-track railway. This offset moves only the drawn marker: the
     * position, the chainage and the route are untouched.
     */
    /** Draw a line across the railway at a point, perpendicular to the direction given. */
    public void setMarkLine(float x, float y, float bearingDeg) {
        markLineOn = true;
        markLineX = x;
        markLineY = y;
        markLineBearing = bearingDeg;
        invalidate();
    }

    /** Remove the countdown line. */
    public void clearMarkLine() {
        if (!markLineOn) return;
        markLineOn = false;
        invalidate();
    }

    public void setMarkerOffset(float dx, float dy) {
        if (dx == markerDx && dy == markerDy) return;
        markerDx = dx;
        markerDy = dy;
        invalidate();
    }

    /** ELR and mileage line shown at the foot of the map; null hides it. */
    public void setReadout(String s) {
        if (s == null ? readout == null : s.equals(readout)) return;
        readout = s;
        invalidate();
    }


    public boolean isSatellite() {
        return satellite;
    }

    /**
     * Tilt the map away from straight-down so it reads like a sat-nav view: the ground
     * ahead recedes toward the top of the screen instead of lying flat. Applied in
     * screen space after the heading rotation, pivoting on the train so the train does
     * not move, and the inverse is kept for mapping touches back onto the flat map.
     */
    private void applyTilt(Canvas c, float pivotX, float pivotY) {
        // Explicit perspective instead of Camera.rotateX: the homography below is the
        // pinhole projection of the flat map seen from eye height TILT_EYE_PX with the
        // camera pitched back by TILT_DEG, and it has a positive determinant, so
        // nothing can end up mirrored the way a flipped camera projection would.
        double th = Math.toRadians(TILT_DEG);
        float d = TILT_EYE_PX;
        float sin = (float) Math.sin(th);
        float cos = (float) Math.cos(th);
        // x' = d*u / (d - v*sin),  y' = d*v*cos / (d - v*sin)
        tiltMatrix.setValues(new float[]{
                d, 0f, 0f,
                0f, d * cos, 0f,
                0f, -sin, d
        });
        // canvas order: T(pivot) * M * T(-pivot)
        c.translate(pivotX, pivotY);
        c.concat(tiltMatrix);
        c.translate(-pivotX, -pivotY);
        // Android's Matrix.invert() does not handle the perspective terms, and building
        // the pivot shift with pre/post translate does not compose correctly either, so
        // the whole inverse is written out: q' = pivot + Minv(q - pivot) with
        //   Minv(x,y) = ( cd*x/(cd + s*y), d*y/(cd + s*y) )
        float cd = cos * d;
        float den = cd - sin * pivotY;
        tiltInverse.setValues(new float[]{
                cd, pivotX * sin, pivotX * den - cd * pivotX,
                0f, pivotY * sin + d, pivotY * den - d * pivotY,
                0f, sin, den
        });
        tiltPivotX = pivotX;
        tiltPivotY = pivotY;
        // The homography divides by (d - s*v), so a point far enough ahead flips through
        // the horizon and comes back inverted, drawn as an enormous shape. That is what
        // flickered while moving: geometry sweeping across the singularity. Keep clear of
        // it by a wide margin.
        tiltSafeV = -0.75f * (TILT_EYE_PX / Math.max(0.01f, sin));
        // where the top and bottom of the screen land before the projection, which is
        // how far from the train the imagery has to reach
        tiltTopPre = pivotY + (-pivotY * d) / (cos * d - pivotY * sin);
        float belowPivot = getHeight() - pivotY;
        tiltBottomPre = pivotY + (belowPivot * d) / (cos * d + belowPivot * sin);
        // Behind the pivot the divisor shrinks the other way and flips at d/s, which drew
        // a line sections-worth of track across the whole screen in the track colour.
        tiltSafeBack = 0.80f * (TILT_EYE_PX / Math.max(0.01f, sin));
        tiltActive = true;
    }

    /**
     * True when a point in map screen space is past the tilt's horizon in either
     * direction. Such a point projects through the singularity and comes back inverted,
     * which is how a single stretch of track came to paint the whole screen.
     */
    private boolean tiltOut(float sy) {
        if (!tiltActive) return false;
        float v = sy - tiltPivotY;
        return v < tiltSafeV || v > tiltSafeBack;
    }

    /** The tilt shows far more ground ahead than the plain screen rectangle contains. */
    private float reachScale() {
        return tiltActive ? 3.6f : 1f;
    }

    /**
     * Zoom the map to the speed, only while following in heading-up. Slow running closes
     * right in, so the track under the front of the train is legible; as speed builds the
     * view draws back to a still-readable level at line speed.
     *
     * The change is eased rather than stepped: a train accelerating away would otherwise
     * make the map lurch once per speed band. A pinch multiplies this default instead of
     * replacing it, so a driver who likes a wider view keeps that width at any speed.
     */
    private void applySpeedZoom() {
        if (!headingUp || !autoTrack) {
            lastZoomFrame = 0L;
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        float dt = lastZoomFrame == 0L ? 0.016f
                : Math.min(0.25f, (now - lastZoomFrame) / 1000f);
        lastZoomFrame = now;
        float target;
        if (speedMps <= SPEED_ZOOM_SLOW_MPS) {
            // At a crawl the map belongs fully in, whatever the driver pinched to
            // earlier: a wider view left over from line speed is no use when setting off.
            target = SPEED_ZOOM_NEAR_MPP;
            zoomFactor = 1f;
        } else {
            target = Math.max(0.15f, Math.min(60f, baseMpp() * zoomFactor));
        }
        float alpha = 1f - (float) Math.exp(-dt / 1.5f);
        mpp += (target - mpp) * alpha;
        if (Math.abs(target - mpp) > 1e-3f) postInvalidateOnAnimation();
    }

    /** Metres per pixel the current speed asks for, before the driver's own zoom. */
    private float baseMpp() {
        float t = (speedMps - SPEED_ZOOM_SLOW_MPS)
                / (SPEED_ZOOM_FAST_MPS - SPEED_ZOOM_SLOW_MPS);
        t = Math.max(0f, Math.min(1f, t));
        t = t * t * (3f - 2f * t);        // smoothstep: no kink at either end
        // geometric, so the pull-back feels even across the range
        return (float) Math.exp(Math.log(SPEED_ZOOM_NEAR_MPP) * (1f - t)
                + Math.log(SPEED_ZOOM_FAR_MPP) * t);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(COL_BG);
        if (data == null) return;
        // speed decides how much of the road ahead is worth seeing: close in when
        // crawling, pulled back when running
        applySpeedZoom();
        if (headingUp) {
            // ease the rotation toward the travel direction so it turns smoothly
            // instead of snapping at every polyline vertex
            long now = android.os.SystemClock.uptimeMillis();
            float dt = lastFrame == 0L ? 0.016f : Math.min(0.06f, (now - lastFrame) / 1000f);
            lastFrame = now;
            float diff = ((bearingTarget - bearing + 540f) % 360f) - 180f;
            if (Math.abs(diff) > 0.03f) {
                // exponential ease with a ~0.35 s time constant: the turn is spread
                // over several frames instead of catching up in two or three
                float alpha = 1f - (float) Math.exp(-dt / 0.35f);
                bearing += diff * alpha;
                bearing = ((bearing % 360f) + 360f) % 360f;
                postInvalidateOnAnimation();
            } else if (bearing != bearingTarget) {
                bearing = bearingTarget;
                postInvalidateOnAnimation();
            }
            canvas.save();
            // put our own position lower on the screen so more of the route ahead
            // is visible; the translate is applied before the rotation so it stays
            // a screen-space offset
            float anchorOff = (ANCHOR_HEADING_UP - 0.5f) * getHeight();
            // Canvas transforms compose in call order, so a tilt that must act on the
            // finished screen has to be installed FIRST. Applied after the rotation it
            // would squash along the map's own axes and shear the picture.
            applyTilt(canvas, getWidth() / 2f, getHeight() / 2f + anchorOff);
            canvas.translate(0f, anchorOff);
            anchorY = anchorOff;
            canvas.rotate(-bearing, getWidth() / 2f, getHeight() / 2f);
        } else {
            tiltActive = false;
        }
        if (!haveCentre && pos != null && pos.valid) { centreX = trainX(); centreY = trainY(); haveCentre = true; }
        if (!haveCentre) return;

        if (autoTrack && headingUp && !Float.isNaN(targetX) && haveCentre) {
            long now = android.os.SystemClock.uptimeMillis();
            float dt = lastPanFrame == 0L ? 0.016f
                    : Math.min(0.06f, (now - lastPanFrame) / 1000f);
            lastPanFrame = now;
            float ddx = targetX - centreX, ddy = targetY - centreY;
            float d2 = (float) Math.hypot(ddx, ddy);
            float step = Math.max(0.5f, d2 * (1f - (float) Math.exp(-dt / 0.10f)));
            if (d2 > 0.5f) {
                centreX += ddx / d2 * step;
                centreY += ddy / d2 * step;
                postInvalidateOnAnimation();
            } else {
                centreX = targetX;
                centreY = targetY;
            }
        }

        final int w = getWidth(), h = getHeight();
        final float halfW = w / 2f, halfH = h / 2f;

        // when rotated, the visible area is the diagonal of the screen; the anchor
        // translate in heading-up pushes it a further |anchorY| off centre
        float anchorReach = headingUp ? Math.abs(anchorY) : 0f;
        float reach = (((float) Math.hypot(halfW, halfH) + anchorReach) * mpp + 200f)
                * reachScale();
        float minX = centreX - reach, maxX = centreX + reach;
        float minY = centreY - reach, maxY = centreY + reach;

        if (satellite && tiles != null && data != null) {
            // Work out exactly which part of the flat map the screen is showing, by taking
            // the four screen corners back through the transform the canvas applies. Every
            // estimate of this - a radius, a margin, a screen height - has left a wedge at
            // the top somewhere, because the tilt makes the visible region a trapezoid that
            // nothing as simple as a radius describes.
            float boxMinX = 0f, boxMinY = 0f, boxMaxX = 0f, boxMaxY = 0f;
            if (tiltActive) {
                float[] corner = new float[8];
                for (int i = 0; i < 4; i++) {
                    corner[i * 2] = (i == 1 || i == 3) ? getWidth() : 0f;
                    corner[i * 2 + 1] = (i >= 2) ? getHeight() : 0f;
                }
                tiltInverse.mapPoints(corner);            // screen -> before the tilt
                double b = Math.toRadians(bearing);        // and undo the canvas rotation
                float cb = (float) Math.cos(b), sb = (float) Math.sin(b);
                boxMinX = Float.MAX_VALUE;
                boxMinY = Float.MAX_VALUE;
                boxMaxX = -Float.MAX_VALUE;
                boxMaxY = -Float.MAX_VALUE;
                for (int i = 0; i < 4; i++) {
                    float px = corner[i * 2], py = corner[i * 2 + 1] - anchorY;
                    float dx = px - halfW, dy = py - halfH;
                    float rx = halfW + dx * cb - dy * sb;
                    float ry = halfH + dx * sb + dy * cb;
                    boxMinX = Math.min(boxMinX, rx);
                    boxMaxX = Math.max(boxMaxX, rx);
                    boxMinY = Math.min(boxMinY, ry);
                    boxMaxY = Math.max(boxMaxY, ry);
                }
            }
            tiles.draw(canvas, data.projection, centreX, centreY, mpp,
                    getWidth(), getHeight(), headingUp ? anchorY : 0f,
                    tiltActive ? 2.8f : 1f, tiltActive,
                    boxMinX, boxMinY, boxMaxX, boxMaxY);
        }
        // Both long lines are projected here rather than left to the canvas transform.
        // Under the perspective a stroke near the horizon is scaled without limit, which
        // painted the whole screen in track colour at some zoom levels.
        canvas.save();
        canvas.setMatrix(null);
        // When the detailed tracks are drawn, they are the railway. The single line per ELR
        // was a stand-in for them, and drawing both left a second line running alongside the
        // real ones.
        boolean detailDrawn = drawTrackDetail(canvas, halfW, halfH, minX, minY, maxX, maxY);
        int trackPts = 0;
        for (RailData.Part p : detailDrawn ? java.util.Collections.<RailData.Part>emptyList()
                : data.parts) {
            if (p.maxX < minX || p.minX > maxX || p.maxY < minY || p.minY > maxY) continue;
            path.reset();
            boolean started = false;
            for (RailData.Pt pt : p.pts) {
                float[] s = {halfW + (pt.x - centreX) / mpp, halfH - (pt.y - centreY) / mpp};
                if (!projectPoint(s)) {
                    started = false;   // break the line rather than wrap it
                    continue;
                }
                if (!started) { path.moveTo(s[0], s[1]); started = true; }
                else path.lineTo(s[0], s[1]);
                trackPts++;
            }
            canvas.drawPath(path, pTrack);
        }
        if (trackPts == 0 && pos != null && pos.valid) {
            long now2 = android.os.SystemClock.uptimeMillis();
            if (now2 - lastNoTrackMs > 1000L) {
                lastNoTrackMs = now2;
                android.util.Log.d("MapDbg", "no track drawn: bearing=" + bearing
                        + " mpp=" + mpp + " centre=" + Math.round(centreX) + ","
                        + Math.round(centreY) + " reach=" + Math.round(reach)
                        + " tilt=" + tiltActive + " up=" + headingUp);
            }
        }

        if (routeX != null) {
            path.reset();
            boolean routeStarted = false;
            for (int i = 0; i < routeX.length; i++) {
                float[] s = {halfW + (routeX[i] - centreX) / mpp,
                        halfH - (routeY[i] - centreY) / mpp};
                if (!projectPoint(s)) {
                    routeStarted = false;
                    continue;
                }
                if (!routeStarted) { path.moveTo(s[0], s[1]); routeStarted = true; }
                else path.lineTo(s[0], s[1]);
            }
            canvas.drawPath(path, pRoute);
        }
        canvas.restore();

        // Town and village names come first, underneath everything else: they are
        // context for pinpointing where the train is, and a station label must win the
        // space when the two overlap.
        if (features != null && features.loaded) {
            int townLabels = 0;
            int villageLabels = 0;
            for (RailFeatures.Feature ft : features.items) {
                boolean town = ft.type == RailFeatures.TOWN;
                if (!town && ft.type != RailFeatures.VILLAGE) continue;
                float fx = halfW + (ft.x - centreX) / mpp;
                float fy = halfH - (ft.y - centreY) / mpp;
                float reachPx = ((float) Math.hypot(w, h) / 2f + 40f + anchorReach) * reachScale();
                if (Math.abs(fx - halfW) > reachPx || Math.abs(fy - halfH) > reachPx) continue;
                if (tiltOut(fy)) continue;
                if (town) {
                    // a town is useful further out than a village; one the user added is
                    // always shown, whatever the zoom
                    if (mpp > 45f && !ft.added) continue;
                    canvas.drawCircle(fx, fy, 5f, pPlaceMark);
                    if (!ft.name.isEmpty() && (ft.added || townLabels < 16)) {
                        if (!ft.added) townLabels++;
                        drawTextUpright(canvas, ft.name, fx + 12f, fy - 9f, pPlace, pPlaceHalo);
                    }
                } else {
                    if (mpp > 18f && !ft.added) continue;
                    canvas.drawCircle(fx, fy, 2.5f, pPlaceMark);
                    if (!ft.name.isEmpty() && (ft.added || villageLabels < 14)) {
                        if (!ft.added) villageLabels++;
                        drawTextUpright(canvas, ft.name, fx + 10f, fy - 8f, pPlace, pPlaceHalo);
                    }
                }
            }
        }

        int labels = 0;
        java.util.HashSet<String> seenNames = new java.util.HashSet<>();
        for (RailData.Wpt wp : data.wpts) {
            // a location the user added is always shown: it is not part of the dataset's
            // group scheme, so a group filter is not a reason to hide it
            if (!wp.added && !groupFilter.isEmpty() && !groupFilter.equals(wp.group)) continue;
            if (wp.x < minX || wp.x > maxX || wp.y < minY || wp.y > maxY) continue;
            float wre = ((float) Math.hypot(w, h) / 2f + 40f + anchorReach) * reachScale();
            float wsx0 = halfW + (wp.x - centreX) / mpp;
            float wsy0 = halfH - (wp.y - centreY) / mpp;
            if (Math.abs(wsx0 - halfW) > wre || Math.abs(wsy0 - halfH) > wre) continue;
            if (tiltOut(wsy0)) continue;
            float sx = halfW + (wp.x - centreX) / mpp;
            float sy = halfH - (wp.y - centreY) / mpp;
            // A location the user added is drawn larger and labelled regardless of the
            // label budget: added waypoints sort last in the list, so the 25-label cap
            // meant a new location showed as a bare dot and looked missing.
            canvas.drawCircle(sx, sy, wp.added ? 9f : 6.5f, pWpt);
            // the same station can exist on more than one line: label it once
            boolean dup = !seenNames.add(wp.name);
            if ((wp.added || labels < 25) && !wp.name.isEmpty() && !dup && candidates.isEmpty()) {
                float wox = labelOffsetX(18f) / mpp, woy = labelOffsetY(18f) / mpp;
                drawTextUpright(canvas, wp.name,
                        sx + 18f + wox, sy - 12f - woy, pText);
                labels++;
            }
        }

        float lastLabelY = -10000f;
        labelRects.clear();
        for (RailData.Wpt c : candidates) {
            float cx = halfW + (c.x - centreX) / mpp;
            float cy = halfH - (c.y - centreY) / mpp;
            canvas.drawCircle(cx, cy, 13f, pCand);
            canvas.drawCircle(cx, cy, 7f, pBg);
            String label = c.name.isEmpty() ? c.line : c.name + "   " + c.line;
            float ly = cy + 10f;
            if (Math.abs(ly - lastLabelY) < 36f) ly = lastLabelY + 36f;
            lastLabelY = ly;
            float tw = pText.measureText(label);
            // The chip backs upright text, so it is drawn in the same screen frame as
            // the label; in map space it swung away in heading-up and showed up as a
            // black bar somewhere else entirely.
            float[] chip = {cx + 22f, ly};
            screenPoint(chip);
            canvas.save();
            canvas.setMatrix(null);
            canvas.drawRect(chip[0] - 6f, chip[1] - 26f, chip[0] + tw + 6f, chip[1] + 8f,
                    pLabelBg);
            canvas.restore();
            drawTextUpright(canvas, label, cx + 22f, ly, pText);
            labelRects.add(new android.graphics.RectF(cx + 12f, ly - 34f, cx + 34f + tw, ly + 14f));
        }

        // level crossings and named junctions - data (c) OpenStreetMap contributors (ODbL)
        if (features != null && features.loaded) {
            int named = 0;
            for (RailFeatures.Feature ft : features.items) {
                // places have their own pass above; they are context, not railway features
                if (ft.type == RailFeatures.TOWN || ft.type == RailFeatures.VILLAGE) continue;
                float fx = halfW + (ft.x - centreX) / mpp;
                float fy = halfH - (ft.y - centreY) / mpp;
                float reachPx = ((float) Math.hypot(w, h) / 2f + 40f + anchorReach) * reachScale();
                if (Math.abs(fx - halfW) > reachPx || Math.abs(fy - halfH) > reachPx) continue;
                if (tiltOut(fy)) continue;
                if (ft.type == RailFeatures.CROSSING) {
                    if (mpp > 40 && !ft.added) continue;
                    canvas.drawLine(fx - 7, fy - 7, fx + 7, fy + 7, pCross);
                    canvas.drawLine(fx - 7, fy + 7, fx + 7, fy - 7, pCross);
                    // a crossing the user named should read as a name, not just a cross
                    if (!ft.name.isEmpty() && (ft.added || named < 26)) {
                        if (!ft.added) named++;
                        drawTextUpright(canvas, ft.name, fx + 16f, fy - 15f, pText);
                    }
                } else if (ft.type == RailFeatures.TUNNEL) {
                    if (mpp > 25 && !ft.added) continue;
                    canvas.drawRect(fx - 7, fy - 3, fx + 7, fy + 3, pJunc);
                    canvas.drawRect(fx - 7, fy - 8, fx + 7, fy + 8, pCross);
                    if (!ft.name.isEmpty() && (ft.added || named < 26)) {
                        if (!ft.added) named++;
                        drawTextUpright(canvas, ft.name, fx + 16f, fy - 15f, pText);
                    }
                } else if (ft.type == RailFeatures.SIGNAL_BOX) {
                    if (mpp > 30 && !ft.added) continue;
                    canvas.drawRect(fx - 6, fy - 6, fx + 6, fy + 6, pCross);
                    if ((ft.added || mpp < 20) && !ft.name.isEmpty() && named < 26) {
                        named++;
                        drawTextUpright(canvas, ft.name, fx + 16f, fy - 15f, pText);
                    }
                } else {
                    if (mpp > 70 && !ft.added) continue;
                    Path dia = new Path();
                    dia.moveTo(fx, fy - 9);
                    dia.lineTo(fx + 9, fy);
                    dia.lineTo(fx, fy + 9);
                    dia.lineTo(fx - 9, fy);
                    dia.close();
                    canvas.drawPath(dia, pJunc);
                    if (!ft.name.isEmpty() && (ft.added || (mpp < 45 && named < 26))) {
                        if (!ft.added) named++;
                        drawTextUpright(canvas, ft.name, fx + 16f, fy - 15f, pText);
                    }
                }
            }
        }

        if (draggingRoute) {
            float hx = halfW + (dragX - centreX) / mpp;
            float hy = halfH - (dragY - centreY) / mpp;
            canvas.drawCircle(hx, hy, 16f, pCand);
            canvas.drawCircle(hx, hy, 7f, pBg);
            canvas.drawCircle(hx, hy, 3f, pRoute);
        }

        if (markLineOn) {
            // Across the railway, not along it: a line perpendicular to the direction of
            // travel, so it reads as the point the rear of the train will reach.
            double b = Math.toRadians(markLineBearing);
            float px = (float) Math.cos(b), py = (float) -Math.sin(b);
            float half = 34f;
            float ax = markLineX - px * half, ay = markLineY - py * half;
            float bx = markLineX + px * half, by = markLineY + py * half;
            float x1 = halfW + (ax - centreX) / mpp;
            float y1 = halfH - (ay - centreY) / mpp;
            float x2 = halfW + (bx - centreX) / mpp;
            float y2 = halfH - (by - centreY) / mpp;
            canvas.drawLine(x1, y1, x2, y2, pMarkLineEdge);
            canvas.drawLine(x1, y1, x2, y2, pMarkLine);
        }

        if (pos != null && pos.valid) {
            // The point the whole screen agrees on: the matched place, nudged onto the road
            // it settled on, or the fix when the match is a long way off.
            float sx = halfW + (trainX() - centreX) / mpp + markerDx / mpp;
            float sy = halfH - (trainY() - centreY) / mpp - markerDy / mpp;
            // Arrow, tip pointing along the direction of travel. The canvas is already
            // rotated by -bearing in heading-up, so rotating the arrow by +bearing points
            // it up the screen there and along the track in north-up.
            canvas.save();
            canvas.rotate(bearing, sx, sy);
            trainPath.reset();
            trainPath.moveTo(sx, sy - 21f);          // tip
            trainPath.lineTo(sx + 14f, sy + 15f);    // right rear
            trainPath.lineTo(sx, sy + 7f);           // notch, so it reads as an arrow
            trainPath.lineTo(sx - 14f, sy + 15f);    // left rear
            trainPath.close();
            canvas.drawPath(trainPath, pTrainEdge);
            canvas.drawPath(trainPath, pMark);
            canvas.restore();
        }

            if (headingUp) canvas.restore();
        // ELR and mileage at the foot of the map. Drawn here rather than in a TextView
        // because the map canvas already draws text, and a TextView clipped anything
        // drawn outside its bounds.
        if (readout != null && !readout.isEmpty()) {
            float density = getResources().getDisplayMetrics().density;
            float padH = 14f * density, padV = 6f * density;
            float radius = 10f * density;
            float inset = readoutBottomInsetPx(getContext());
            float tw = pReadout.measureText(readout);
            float rx = (w - tw) / 2f;
            // baseline placed so the foot of the box lands on the shared bottom inset
            float ry = h - inset - pReadout.descent() - padV;
            canvas.drawRoundRect(rx - padH, ry + pReadout.ascent() - padV,
                    rx + tw + padH, ry + pReadout.descent() + padV,
                    radius, radius, pReadoutBg);
            canvas.drawText(readout, rx, ry, pReadout);

            // The road the train is on, in a badge of the same shape directly above the
            // readout: "Up Main Fast", "Down Slow". Nothing is drawn when the tracks are
            // too close for the fix to separate them.
            if (trackLine != null && !trackLine.isEmpty()) {
                float tw2 = pTrackLine.measureText(trackLine);
                float rx2 = (w - tw2) / 2f;
                float gap = 6f * density;
                float ry2 = ry + pReadout.ascent() - padV - gap;
                canvas.drawRoundRect(rx2 - padH, ry2 + pTrackLine.ascent() - padV,
                        rx2 + tw2 + padH, ry2 + pTrackLine.descent() + padV,
                        radius, radius, pReadoutBg);
                canvas.drawText(trackLine, rx2, ry2, pTrackLine);
            }
        }
    }
}