package uk.co.rg21.mileposts.mod;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity implements LocationListener {

    static final String PREFS = "mileposts";

    /**
     * Departures, timetable download, Darwin and VSTP are complete but switched off.
     *
     * The feature is kept whole rather than deleted: flip this to true and the menu
     * entries, the board and the settings card return with no other change. While it is
     * false nothing runs - no timetables are fetched and no feeds are opened.
     */
    private static final boolean DEPARTURES_ENABLED = false;
    private static final int CONFIDENT_CM = 300;
    /** Line speeds are parked: the derived data was not reliable enough to show. */
    private static final boolean SPEEDS_ENABLED = false;
    private static final int REQ_LOC = 7;
    /** Extra metres past the train length before the rear-clear beep, as margin. */
    private static final float MARK_MARGIN_M = 20f;
    /** Below this speed (m/s) the countdown treats the train as not moving. */
    private static final float MARK_MIN_SPEED_MPS = 0.4f;
    /** How much of each fix's track distance the countdown adopts over its own integral. */
    private static final float MARK_RECONCILE_WEIGHT = 0.6f;
    /** Driving the simulation: roughly a modern EMU under power and on the brake. */
    private static final float SIM_ACCEL_MPS2 = 0.70f;
    private static final float SIM_BRAKE_MPS2 = 0.95f;
    /** Rolling resistance when the lever is off, so a coast decays gently. */
    private static final float SIM_COAST_MPS2 = 0.08f;
    private static final float SIM_MAX_MPS = 89.4f;          // 200 mph ceiling
    /** A station within this distance is called out as an approach rather than "Next". */
    private static final float STATION_APPROACH_M = 1609.344f;
    /** How far ahead a stop must be to count as the next one, past the platform we are on. */
    private static final float FIRST_AHEAD_M = 60f;
    /** At or below this speed (m/s) the train counts as stopped, ~2 mph. */
    private static final float STOPPED_MPS = 1.5f;   // ~3.4 mph: a station stand can show 1-2
    /** Heading rate limiting only applies above this speed (5 mph). */
    private static final float YAW_LIMIT_ABOVE_MPS = 2.2352f;
    /**
     * Tightest curve on the network, in metres (RSSB: 150-200 m passenger, 125-150 m
     * freight). Used as the physical floor on curve radius when limiting how fast the
     * heading may change: a train cannot yaw faster than v / R.
     */
    private static final float MIN_CURVE_RADIUS_M = 150f;
    /** Floor for the yaw limit so a slow train can still correct accumulated error. */
    private static final float YAW_MIN_DEG_PER_SEC = 8.0f;
    /** How near a station (metres) counts as being at it. */
    private static final float AT_STATION_RADIUS_M = 200f;

    private RailData data;
    private RailFeatures features;
    private LineSpeeds speeds;
    private MaxSpeeds maxSpeeds;
    private boolean lastIncreasing = true;

    private float lineSpeed2 = -1f;
    private int selectedTrack = -1;
    private android.widget.LinearLayout linePrompt;
    private android.widget.TextView promptSlow;
    private android.widget.TextView promptFast;
    private int lineChoice = 0;          // 0 unknown, 1 slow, 2 fast
    private float choiceX = 0f, choiceY = 0f;
    private final android.os.Handler simHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean simRunning;
    /** Tool asked for by Settings, opened once the screen is up. */
    private String pendingTool;
    private float simDist;
    private float simMph = 100f;
    private float pendingSimMph = -1f;
    /** +1 full brake, -1 full power, 0 off; only meaningful while simulating. */
    private float simLever;
    private float simMps;
    private PowerBrakeView powerBrake;
    /** Passenger information announcements: off unless the driver turns them on. */
    private boolean pisEnabled;
    private PisTts pis;
    /** Cloud voice, used in preference to the device one when a key is configured. */
    private FishTts fish;
    /** What has already been announced for the current route. */
    private String pisWelcomeRoute;
    private String pisApproachedStop;
    private String pisArrivedStop;
    /** Set when PIS is switched on, so the departure announcement starts afresh. */
    private boolean pisPendingWelcome;
    /** The last station the train stood at, to hold calls until we are clear of it. */
    private RailData.Wpt pisLastStation;
    /** Station we have stopped at and are waiting to announce, and since when. */
    private RailData.Wpt pisArrivalPending;
    private long pisArrivalPendingMs;
    /** When the train first looked to be moving away while an arrival was pending. */
    private long pisMovingOffSinceMs;
    /** What the pattern and destination looked like last time, to spot changes. */
    private String pisSnapDest;
    private String pisSnapRoute;
    private final java.util.LinkedHashMap<String, Float> pisSnapAhead =
            new java.util.LinkedHashMap<>();

    /**
     * How long to stand at a platform before saying "This is ...".
     *
     * <p>The countdown starts when the "At [station]" badge appears, because that is what
     * the driver sees and it is reliable; it was the waiting afterwards that failed, as a
     * speed reading that flickered above walking pace wiped the timer before it ran out.
     */
    private static final long PIS_ARRIVAL_DWELL_MS = 10000L;

    /** Set when the network is rebuilt under a route, so it is planned again on the new one. */
    private boolean routeNeedsRebuild;
    /** Owe a second welcome, at the first station reached after switching PIS on. */
    private boolean pisWelcomeAgainAtStop;
    /** The second welcome is due now and is waiting for the speech engine. */
    private boolean pisWelcomeAgainPending;

    /** Synthesised traction whine, only while a simulated run is going. */
    private EngineSound engineSound;
    private boolean simStraight;
    private float simAx, simAy, simBx, simBy, simStraightLen, simStraightDist;
    private String simLineName;
    private float simChainFrom, simChainTo, simChainNow;
    private float[] simPX, simPY, simPCum;
    private float simAlong, simAlongEnd;
    private long lastSimMs;
    /** True when the live route was plotted by the simulator, so stopping it clears it. */
    private boolean simOwnedRoute;
    private long lastLocateMs, lastHeaderMs;
    /** Timestamp of the previous heading update, for the yaw-rate limit. */
    private long lastBearingMs;
    private float lastLocateX, lastLocateY;
    private float lastHeaderX = Float.NaN, lastHeaderY = Float.NaN;
    private float travelBearing = Float.NaN;
    private float lastDist = Float.NaN;
    private float smoothBearing = Float.NaN;
    private float lastPosX = Float.NaN, lastPosY = Float.NaN;
    /** Where the travel bearing was last measured from; a long baseline, not one fix. */
    private float travelAnchorX = Float.NaN, travelAnchorY = Float.NaN;

    /**
     * One GPS fix per second would make the marker step, so the position handed
     * to the views is interpolated at frame rate by {@link FixSmoother}. The
     * authoritative {@link #pos} stays untouched for chainage and the header.
     */
    private final FixSmoother smoother = new FixSmoother();
    /**
     * Gate and steadier for incoming fixes: poor accuracy and impossible jumps are left out,
     * and accepted positions are smoothed before they are matched to the line.
     */
    private final FixFilter fixFilter = new FixFilter();
    private final Locator.Pos renderPos = new Locator.Pos();
    private boolean frameScheduled;
    /** When the frame loop last read the recording state for the auto-resume check. */
    private long lastAutoResumeCheckMs;
    /** True while fixes have stopped arriving. */
    private boolean gpsLost;
    /** Tunnel marker on our current ELR within the arming window, if any. */
    private RailFeatures.Feature armedTunnel;
    /** Set when a GPS loss is attributed to the armed tunnel; cleared by the next fix. */
    private String inTunnelName;
    private long lastFixClockMs;
    private long lastLostHeaderMs;
    /** No fix for this long (ms) counts as losing GPS. */
    /**
     * How long without a fix counts as a loss.
     *
     * Two seconds was far too eager: fixes arrive about once a second, so a single late
     * update - which happens at a stand, while reversing, or under a platform canopy -
     * declared the signal lost. Reversing at Crewe did exactly that, twice.
     */
    private static final long GPS_LOST_MS = 15000L;
    /** Movement above this resumes a paused recording by itself (7 mph). */
    private static final float AUTO_RESUME_MPS = 3.13f;
    /** A GPS speed the chip rates worse than this (m/s, about 7 mph) is not shown. */
    private static final float SPEED_ACCURACY_LIMIT_MPS = 3.0f;
    /** A junction this close to our line is ours, whichever line runs nearest to it. */
    private static final float SHARED_FEATURE_M = 10f;
    /** How many recent road answers are weighed against each other. */
    /** Consecutive fixes with no road found before the badge gives up. */
    private static final int ROAD_MISSES_BEFORE_CLEAR = 8;
    private int roadMisses;

    private static final int ROAD_VOTES = 15;
    /** Notification id for the "recording saved" note. */
    private static final int NOTIFY_SAVED = 4201;
    /** Being within this many metres of a tunnel feature counts as being in it. */
    private static final float IN_TUNNEL_RADIUS_M = 300f;
    /** A tunnel this far ahead along our ELR arms the short loss check (metres). */
    private static final float TUNNEL_ARM_AHEAD_M = 1500f;
    /** Also stay armed after passing the marker, where a long tunnel's fixes often stop. */
    private static final float TUNNEL_ARM_BEHIND_M = 800f;
    /** A gap this long, with a tunnel due, means we have gone into it. */
    private static final long TUNNEL_ENTRY_MS = 4500L;
    /** Re-arm while the fixes are missing, now and then, as the estimate advances. */
    private static final long TUNNEL_ARM_REFRESH_MS = 10000L;
    private final android.view.Choreographer.FrameCallback frameTick =
            new android.view.Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    frameScheduled = false;
                    if (pos == null || lineView == null || mapView == null) return;
                    long now = android.os.SystemClock.elapsedRealtime();
                    long sinceFix = lastFixClockMs > 0L ? now - lastFixClockMs : 0L;
                    gpsLost = lastFixClockMs > 0L && sinceFix > GPS_LOST_MS;
                    updateGpsIcon();

                    // A tunnel is judged on two clocks. Fifteen seconds of silence is a loss
                    // anywhere, and that stays - it is what stopped Crewe being called a
                    // tunnel. But a tunnel due on this line is a different situation: the
                    // fixes stop because we have gone into it, so a short gap is enough, and
                    // waiting the full fifteen seconds meant starting the estimate a third
                    // of a mile late at line speed.
                    boolean armedNow = armedTunnel != null || tunnelProximityName() != null;
                    boolean tunnelEntry = armedNow && lastFixClockMs > 0L
                            && sinceFix > TUNNEL_ENTRY_MS;
                    if (!tunnelEntry) {
                        inTunnelName = null;
                    } else if (inTunnelName == null) {
                        String near = tunnelProximityName();
                        if (near != null) {
                            inTunnelName = near;
                        } else if (armedTunnel != null) {
                            // the marker may still be ahead of us: the estimate has to run
                            // on towards it, or proximity could never become true
                            inTunnelName = tunnelLabel(armedTunnel);
                        }
                    }
                    if (armedNow && sinceFix > TUNNEL_ARM_REFRESH_MS) {
                        // keep re-arming while the fixes are missing, since the position is
                        // advancing and the tunnel we want may be the next one
                        RailFeatures.Feature again = tunnelAheadOnLine();
                        if (again != null) armedTunnel = again;
                    }

                    // a pause left on by mistake must not cost the journey: the service
                    // resumes on movement, and the screen follows it here.
                    // The state is a file written by the service's process: read it once a
                    // second, not on every frame, and only when we are actually moving.
                    if (effectiveSpeedMps() > AUTO_RESUME_MPS
                            && now - lastAutoResumeCheckMs > 1000L) {
                        lastAutoResumeCheckMs = now;
                    }
                    if (lastAutoResumeCheckMs == now
                            && rec.isRecording() && rec.isPaused()) {
                        sendRec(RecordingService.ACTION_RESUME);
                        syncGpxButtons();
                    }
                    smoother.setGpsLost(tunnelEntry);
                    boolean more = smoother.step(now, renderPos);
                    lineView.setPos(renderPos);
                    mapView.setPos(renderPos);
                    stepMarkerOffset();
                    // The arrow is the smoothed position - which the smoother already
                    // dead-reckons every frame - plus the fix's SIDEWAYS offset from the
                    // match, itself smoothed. Applying the whole offset as a fixed vector
                    // let the arrow drift off the rails and snap back as the railway
                    // curved; the along-track part is the matched position's job anyway.
                    if (renderPos != null && renderPos.valid) {
                        // The arrow sits on the smoothed position; the road it is on is
                        // applied as a marker offset, which stepMarkerOffset eases, so it
                        // snaps to the rails without jumping between them.
                        drawnX = renderPos.x;
                        drawnY = renderPos.y;
                    }
                    mapView.setRawPos(Float.isNaN(drawnX) ? rawFixX : drawnX,
                            Float.isNaN(drawnY) ? rawFixY : drawnY);
                    if (tunnelEntry) {
                        // Keep the estimate and the header in step with each other: with
                        // no fixes arriving, mileage, wording and the "next" countdown
                        // would otherwise all freeze at the tunnel mouth.
                        pos.dist = renderPos.dist;
                        pos.x = renderPos.x;
                        pos.y = renderPos.y;
                        if (now - lastLostHeaderMs > 500L) {
                            lastLostHeaderMs = now;
                            updateHeader();
                            updateTitle();
                        }
                    }
                    if (more) scheduleFrame();
                }
            };

    /** Live speed in m/s (GPS or simulated) and the posted line speed when known. */
    private float speedMps;
    /** True once a fix has actually reported a speed. */
    private boolean haveSpeedFix;
    /** Speed implied by moving between the last two fixes, for fixes without one. */
    private float impliedMps;
    private float prevFixX = Float.NaN, prevFixY = Float.NaN;
    /** The last fix exactly as it arrived, before it was matched to a line. */
    private float rawFixX = Float.NaN, rawFixY = Float.NaN;
    /**
     * Where the arrow is actually drawn, eased towards the fix.
     *
     * <p>Each fix lands several metres from the last even when nothing is moving, so
     * drawing the raw one made the arrow hop between the rails and dragged the view up and
     * down with it. This follows the fix closely but refuses to move faster than a train
     * can, and snaps when the fix really has jumped somewhere else.
     */
    private float arrowX = Float.NaN, arrowY = Float.NaN;
    private long arrowMs;
    /** Where the arrow was last drawn: the smoothed position plus the sideways offset. */
    private float drawnX = Float.NaN, drawnY = Float.NaN;
    /** Sideways offset from the matched point, smoothed; the arrow rides on it. */
    private float arrowAcross = Float.NaN;
    /** The averaged fix the line picker is asked about; see updatePickPoint. */
    private float pickX = Float.NaN, pickY = Float.NaN;
    private long pickMs;
    private long arrowOffMs;
    private long prevFixMs;
    private float lineSpeedMph = -1f;
    private android.widget.LinearLayout speedOverlay;
    private android.widget.TextView speedValue;
    private android.widget.TextView speedUnit;
    private android.widget.TextView speedLimit;
    private android.widget.TextView speedLimit2;
    private android.widget.ImageView followChip;
    /** Yellow train-length control: tap to start the rear-clears countdown. */
    private android.widget.TextView trainBtn;
    /** Turns the heading round at a stand: 180 degrees, not a compass. */
    private android.widget.TextView dirBtn;
    /** True while the heading has been turned round by hand at a stand. */
    private boolean manualFlip;
    /** Remaining distance to the destination, above the speedo. */
    private android.widget.LinearLayout destBox;
    private TextView destText;
    /** Configured train length in metres; 0 until the user sets one. */
    private float trainLengthM;
    /** Where the TL button was pressed, so the finish line can be placed either side of it. */
    private float markAnchorDist = Float.NaN;
    /** True once the finish line for the running countdown is actually on the map. */
    private boolean markLineDrawn;
    private boolean markRunning;
    private float markTravelledM;
    private long markLastTickMs;
    /** Chainage, in metres, at the last reconciliation; NaN until the first one. */
    private float markLastChainageM = Float.NaN;
    /** The integrated total at that same moment, to tell what was covered since. */
    private float markLastIntegralM;
    /** Zoom the map was at before a search zoomed in, restored when a route starts. */
    private float preSearchMpp;
    private final android.os.Handler markHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private android.widget.TextView offsetText;
    /** Plain offset readout, along the bottom edge under the TL button. */
    private android.widget.TextView offsetFoot;
    /** The last few answers for which road we are on: one fix is noisy, a run of them is not. */
    private final java.util.ArrayDeque<String> roadVotes = new java.util.ArrayDeque<>();
    private String roadNow;
    /**
     * Set by "Calibrate line": metres to the LEFT of travel from the fix to the road the
     * driver said we are on. NaN when not calibrated. Measured across the direction of
     * travel, so after changing ends it still describes a driver sat on the left; lasts
     * until the app restarts or it is cleared or redone from the same dialog.
     */
    private float calibAcross = Float.NaN;

    /** Where the named road runs, relative to the position, and where the marker is heading. */
    private float roadOffX, roadOffY, markerOffX, markerOffY;
    /** The snapped offset smoothed over a couple of seconds, so it does not follow fix noise. */
    private float roadOffSX = Float.NaN, roadOffSY = Float.NaN;
    private long roadOffMs;
    /** Red satellite, shown above the TL button when no fix has arrived for a while. */
    private android.widget.ImageView gpsLostIcon;
    /** When the activity started, so the icon does not appear before a first fix can. */
    private long startedMs;
    private final android.os.Handler followHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable followTick = new Runnable() {
        @Override
        public void run() {
            if (followChip != null && mapView != null) {
                followChip.setVisibility(mapView.isFollowing() ? View.GONE : View.VISIBLE);
            }
            followHandler.postDelayed(this, 400);
        }
    };
    private Locator.Pos pos;
    private LineView lineView;
    private MapView mapView;
    /** Stack of info badges at the top of the map. */
    private android.widget.LinearLayout infoBar;
    private final java.util.ArrayList<android.widget.TextView> infoViews = new java.util.ArrayList<>();
    private int[] badgePad;
    private int badgeGap;
    private int badgeMaxWidth;
    private SharedPreferences prefs;
    private String dataset;
    private Location lastFix;
    private boolean mapMode;
    private LocationManager lm;
    /** True once the chip has answered: from then on the session is GPS only. */
    private boolean haveGpsFix;
    /** The network is asked once a session and never again. */
    private boolean networkUsedForSession;
    private boolean networkDropped;
    private android.widget.LinearLayout searchBar;
    private android.widget.EditText searchBox;
    private android.widget.TextView searchStatus;
    private android.widget.ListView searchList;
    private final java.util.ArrayList<RailData.Wpt> searchHits = new java.util.ArrayList<>();
    private int searchMode = 0;   // 0 = destination, 1 = via

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        startedMs = android.os.SystemClock.elapsedRealtime();

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        dataset = prefs.getString("dataset", "linedata_gb.txt");
        // The line view was removed from the menu because the app is a map; a fresh install
        // that defaulted to the view with no way back was a dead end.
        mapMode = prefs.getBoolean("mapMode", true);

        FrameLayout root = new FrameLayout(this);
        lineView = new LineView(this);
        mapView = new MapView(this);
        mapView.setTrackDetail(prefs.getBoolean("trackDetail", true));
        mapView.setSatellite(prefs.getBoolean("satellite", true));  // satelliteRestored
        root.addView(lineView, new FrameLayout.LayoutParams(-1, -1));
        root.addView(mapView, new FrameLayout.LayoutParams(-1, -1));
        mapView.setHeadingUp(prefs.getBoolean("headingUp", false));
        // Following again (by chip or by the idle rule) is the cue to restore the
        // heading-up view a search result temporarily turned off.
        mapView.setFollowListener(following -> {
            if (following && temporaryNorthUp) {
                temporaryNorthUp = false;
                mapView.setHeadingUpQuiet(prefs.getBoolean("headingUp", false));
            }
        });
        mapView.setLocationTapListener((tx, ty) -> onMapTap(tx, ty));

        // Info badges: one rounded box per piece of information, stacked at the top.
        // They wrap like the old bar did, so long guidance text is never truncated.
        infoBar = new android.widget.LinearLayout(this);
        infoBar.setOrientation(android.widget.LinearLayout.VERTICAL);
        infoBar.setGravity(Gravity.CENTER_HORIZONTAL);
        float density = getResources().getDisplayMetrics().density;
        int badgePadH = (int) (12 * density), badgePadV = (int) (5 * density);
        badgePad = new int[]{badgePadH, badgePadV};
        badgeGap = (int) (6 * density);
        badgeMaxWidth = getResources().getDisplayMetrics().widthPixels - (int) (40 * density);

        // targetSdk 35 enforces edge-to-edge: keep content clear of the system bars.
        // The theme supplies a real ActionBar, and the decor already lays content below
        // it, so adding its height here left an empty grey strip under the title bar.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        FrameLayout.LayoutParams infoLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        infoLp.topMargin = (int) (8 * density);
        root.addView(infoBar, infoLp);
        lineView.setTopInset(14);
        // keep the follow chip clear of however tall the badge stack happens to be
        infoBar.addOnLayoutChangeListener((hv, hl, ht, hr, hb, hol, hot, hor, hob) -> {
            if (followChip == null || !(followChip.getLayoutParams()
                    instanceof FrameLayout.LayoutParams)) return;
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) followChip.getLayoutParams();
            int wanted = (hb - ht) + infoLp.topMargin + (int) (10 * density);
            if (flp.topMargin != wanted) {
                flp.topMargin = wanted;
                followChip.setLayoutParams(flp);
            }
        });

        searchBar = new android.widget.LinearLayout(this);
        searchBar.setOrientation(android.widget.LinearLayout.VERTICAL);
        searchBar.setBackgroundColor(0xF0181A1C);
        searchBar.setPadding(20, 10, 20, 10);
        searchBar.setVisibility(View.GONE);

        android.widget.LinearLayout searchRow = new android.widget.LinearLayout(this);
        searchRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);

        searchBox = new android.widget.EditText(this);
        searchBox.setSingleLine(true);
        searchBox.setHint("Search stations or junctions");
        searchBox.setTextColor(0xFFFFFFFF);
        searchBox.setHintTextColor(0xFF9AA0A6);
        searchRow.addView(searchBox, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));

        android.widget.Button cancelSearch = new android.widget.Button(this);
        cancelSearch.setText("Cancel");
        cancelSearch.setOnClickListener(v -> hideSearch());
        searchRow.addView(cancelSearch);
        searchBar.addView(searchRow);

        searchStatus = new android.widget.TextView(this);
        searchStatus.setTextSize(13f);
        searchStatus.setTextColor(0xFF9AA0A6);
        searchStatus.setPadding(4, 4, 4, 0);
        searchBar.addView(searchStatus);

        searchList = new android.widget.ListView(this);
        searchList.setVisibility(View.GONE);
        searchBar.addView(searchList, new android.widget.LinearLayout.LayoutParams(-1, 0));
        searchList.setOnItemClickListener((parent, view, position, id) -> pickFromList(position));

        root.addView(searchBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // speed / limit badge, bottom-left, always visible while moving
        int sp = (int) (10 * getResources().getDisplayMetrics().density);
        // shared with the ELR readout: these footers all sit on the same line
        int bottomInset = (int) MapView.readoutBottomInsetPx(this);
        speedOverlay = new android.widget.LinearLayout(this);
        speedOverlay.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        speedOverlay.setGravity(Gravity.CENTER_VERTICAL);
        speedOverlay.setPadding(sp + 6, sp - 2, sp + 8, sp - 2);
        android.graphics.drawable.GradientDrawable badge =
                new android.graphics.drawable.GradientDrawable();
        badge.setColor(0xE6101214);
        badge.setCornerRadius(14 * getResources().getDisplayMetrics().density);
        speedOverlay.setBackground(badge);
        speedOverlay.setVisibility(View.GONE);

        float dens = getResources().getDisplayMetrics().density;
        speedLimit = new TextView(this);
        speedLimit.setTextSize(19);
        speedLimit.setTextColor(0xFF000000);
        speedLimit.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        speedLimit.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable ring =
                new android.graphics.drawable.GradientDrawable();
        ring.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        ring.setColor(0xFFFFFFFF);
        ring.setStroke((int) (3 * dens), 0xFFD32F2F);
        speedLimit.setBackground(ring);
        int disc = (int) (46 * dens);
        android.widget.LinearLayout.LayoutParams discLp =
                new android.widget.LinearLayout.LayoutParams(disc, disc);
        discLp.rightMargin = (int) (12 * dens);
        speedLimit.setLayoutParams(discLp);
        speedLimit.setVisibility(View.GONE);
        speedOverlay.addView(speedLimit);

        // second disc, shown only when we cannot tell the two lines apart
        speedLimit2 = new TextView(this);
        speedLimit2.setTextSize(19);
        speedLimit2.setTextColor(0xFF000000);
        speedLimit2.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        speedLimit2.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable ring2 =
                new android.graphics.drawable.GradientDrawable();
        ring2.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        ring2.setColor(0xFFFFFFFF);
        ring2.setStroke((int) (3 * dens), 0xFFD32F2F);
        speedLimit2.setBackground(ring2);
        android.widget.LinearLayout.LayoutParams disc2Lp =
                new android.widget.LinearLayout.LayoutParams(disc, disc);
        disc2Lp.rightMargin = (int) (6 * dens);
        speedLimit2.setLayoutParams(disc2Lp);
        speedLimit2.setVisibility(View.GONE);
        speedOverlay.addView(speedLimit2, 0);

        speedValue = new TextView(this);
        speedValue.setTextSize(34);
        speedValue.setTextColor(0xFFFFFFFF);
        speedValue.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        speedOverlay.addView(speedValue);

        speedUnit = new TextView(this);
        speedUnit.setText(" mph");
        speedUnit.setTextSize(14);
        speedUnit.setTextColor(0xFFB9BEC3);
        speedUnit.setPadding(0, sp + 6, 0, 0);
        speedOverlay.addView(speedUnit);

        FrameLayout.LayoutParams speedLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.START);
        speedLp.leftMargin = sp * 2;
        speedLp.bottomMargin = bottomInset;
        root.addView(speedOverlay, speedLp);

        // Remaining distance, in a box matched to the speedo: same width, half the
        // height, sitting directly above it. Sized from the speedo once it is measured,
        // since its width depends on the numbers it happens to be showing.
        // The flag gets its own weighted slot so it is centred in the space to the left
        // of the figure, rather than hugging the edge of the box.
        destBox = new android.widget.LinearLayout(this);
        destBox.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        destBox.setGravity(Gravity.CENTER_VERTICAL);
        int destPadH = (int) (7 * dens);
        destBox.setPadding(destPadH, 0, destPadH, 0);
        android.graphics.drawable.GradientDrawable destBg =
                new android.graphics.drawable.GradientDrawable();
        destBg.setColor(0xE6101214);
        destBg.setCornerRadius(10 * dens);
        destBox.setBackground(destBg);
        destBox.setVisibility(View.GONE);

        android.widget.ImageView destFlag = new android.widget.ImageView(this);
        destFlag.setImageResource(R.drawable.ic_flag_chequered);
        destFlag.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        android.widget.LinearLayout.LayoutParams flagLp =
                new android.widget.LinearLayout.LayoutParams(0,
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        destBox.addView(destFlag, flagLp);

        destText = new TextView(this);
        destText.setTextSize(14);
        destText.setTextColor(0xFFFFFFFF);
        destText.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        destText.setSingleLine(true);
        destText.setGravity(Gravity.CENTER);
        destBox.addView(destText, new android.widget.LinearLayout.LayoutParams(-2, -2));
        FrameLayout.LayoutParams destLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.START);
        destLp.leftMargin = sp * 2;
        destLp.bottomMargin = bottomInset;
        root.addView(destBox, destLp);
        speedOverlay.addOnLayoutChangeListener((v, sl, st, sr, sb, osl, ost, osr, osb) -> {
            int sw = sr - sl, sh = sb - st;
            if (sw <= 0 || sh <= 0) return;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) destBox.getLayoutParams();
            int wantH = sh / 2;
            int wantBottom = bottomInset + sh + sp / 2;
            if (offsetText != null) {
                // the countdown sits above whatever is in the bottom-left corner, so the
                // recording stats on the other side can never cover it again
                FrameLayout.LayoutParams olp =
                        (FrameLayout.LayoutParams) offsetText.getLayoutParams();
                int above = wantBottom + wantH + sp / 2;
                if (destBox.getVisibility() != View.VISIBLE) above = wantBottom;
                if (olp.bottomMargin != above) {
                    olp.bottomMargin = above;
                    offsetText.setLayoutParams(olp);
                }
            }
            if (lp.width == sw && lp.height == wantH && lp.bottomMargin == wantBottom) return;
            lp.width = sw;
            lp.height = wantH;
            lp.bottomMargin = wantBottom;
            destBox.setLayoutParams(lp);
        });

        // icon shown only when the map has been panned away from the train
        followChip = new android.widget.ImageView(this);
        followChip.setImageResource(R.drawable.ic_follow_off);
        followChip.setContentDescription(getString(R.string.app_name));
        followChip.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        int chipSize = (int) (44 * getResources().getDisplayMetrics().density);
        followChip.setPadding(chipSize / 5, chipSize / 5, chipSize / 5, chipSize / 5);
        android.graphics.drawable.GradientDrawable iconBg = new android.graphics.drawable.GradientDrawable();
        iconBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        iconBg.setColor(0xE0202327);
        iconBg.setStroke((int) Math.max(1, getResources().getDisplayMetrics().density), 0x66FFFFFF);
        followChip.setBackground(iconBg);
        followChip.setVisibility(View.GONE);
        followHandler.postDelayed(followTick, 400);
        followChip.setOnClickListener(v -> {
            if (mapView != null) {
                // centre first: centreOn deliberately releases follow, so following
                // has to be requested after it
                mapView.centreOnTrain(mapView.getMetresPerPixel());
                mapView.setAutoTrack(true);
            }
            followChip.setVisibility(View.GONE);
        });
        FrameLayout.LayoutParams chipLp = new FrameLayout.LayoutParams(chipSize, chipSize,
                Gravity.TOP | Gravity.END);
        chipLp.topMargin = sp * 2;
        chipLp.rightMargin = sp * 2;
        root.addView(followChip, chipLp);

        // Train-length countdown. Yellow so it is obvious and never mistaken for the
        // follow chip: tap once as the front of the train passes a mark, and it counts
        // down the train's own length so the driver can tell when the rear has cleared.
        trainBtn = new android.widget.TextView(this);
        trainBtn.setTextColor(0xFF1B1B1B);
        trainBtn.setTextSize(14f);
        trainBtn.setGravity(Gravity.CENTER);
        trainBtn.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        android.graphics.drawable.GradientDrawable trainBg =
                new android.graphics.drawable.GradientDrawable();
        trainBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        trainBg.setColor(0xFFFFD24D);
        trainBg.setStroke((int) Math.max(1, getResources().getDisplayMetrics().density),
                0x66000000);
        trainBtn.setBackground(trainBg);
        trainBtn.setOnClickListener(v -> toggleTrainMark());
        int trainSize = (int) (44 * getResources().getDisplayMetrics().density);
        FrameLayout.LayoutParams trainLp = new FrameLayout.LayoutParams(trainSize, trainSize,
                Gravity.BOTTOM | Gravity.END);
        // Centres line up with the recording controls above: those are 52dp wide with a 16dp
        // margin, so their centre is 42dp from the edge; this button is 44dp, so a 20dp
        // margin puts its centre in the same place.
        trainLp.rightMargin = sp * 2;
        // 180 button: turns the heading round at a stand, for a train that has changed ends
        // and is about to leave the way it came. Nothing to do with the phone's compass -
        // that is gone.
        dirBtn = new android.widget.TextView(this);
        dirBtn.setText("180");
        dirBtn.setTextColor(0xFF1B1B1B);
        dirBtn.setTextSize(13f);
        dirBtn.setGravity(Gravity.CENTER);
        dirBtn.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        android.graphics.drawable.GradientDrawable dirBg =
                new android.graphics.drawable.GradientDrawable();
        dirBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        dirBg.setColor(0xFFB9C7D2);
        dirBg.setStroke((int) Math.max(1, getResources().getDisplayMetrics().density),
                0x66000000);
        dirBtn.setBackground(dirBg);
        dirBtn.setOnClickListener(v -> flipHeading());
        FrameLayout.LayoutParams dirLp = new FrameLayout.LayoutParams(trainSize, trainSize,
                Gravity.BOTTOM | Gravity.END);
        // To the left of the TL button, not above it: the recording controls occupy that
        // column and the button disappeared behind the record button when it was there.
        dirLp.rightMargin = sp * 2 + trainSize
                + (int) (10 * getResources().getDisplayMetrics().density);
        dirLp.bottomMargin = bottomInset;
        root.addView(dirBtn, dirLp);
        trainLp.bottomMargin = bottomInset;
        root.addView(trainBtn, trainLp);
        trainLengthM = prefs.getFloat("trainLengthM", 0f);
        // PIS always starts off, whatever the last session left it at
        pisEnabled = false;
        prefs.edit().putBoolean("pis", false).apply();
        // The cloud voice is used when a key is configured; the device voice is the
        // fallback, and is always built so a failed request never leaves silence.
        fish = new FishTts();
        fish.init(this, prefs.getString("fishKey", ""), prefs.getString("fishVoice", ""));
        pis = new PisTts();
        pis.init(this);
        updateTrainBtn();

        // Power/brake lever, shown only while a simulation is running. Down is power,
        // up is brake, the middle is off, the way a driver's controller works.
        powerBrake = new PowerBrakeView(this);
        int pbW = (int) (74 * getResources().getDisplayMetrics().density);
        int pbH = (int) (330 * getResources().getDisplayMetrics().density);
        FrameLayout.LayoutParams pbLp = new FrameLayout.LayoutParams(pbW, pbH,
                Gravity.END | Gravity.CENTER_VERTICAL);
        pbLp.rightMargin = (int) (2 * getResources().getDisplayMetrics().density);
        powerBrake.setVisibility(View.GONE);
        powerBrake.setOnLever(v -> simLever = v);
        root.addView(powerBrake, pbLp);

        // countdown readout, just above the TL button: it takes over this spot while a
        // rear-clear countdown is running, which is why the button can stay small
        offsetText = new android.widget.TextView(this);
        offsetText.setTextSize(22f);
        offsetText.setTextColor(0xFFFFD24D);
        offsetText.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        offsetText.setGravity(Gravity.CENTER);
        android.graphics.drawable.GradientDrawable offBg =
                new android.graphics.drawable.GradientDrawable();
        offBg.setColor(0xE6101214);
        offBg.setCornerRadius(10 * dens);
        offBg.setStroke((int) Math.max(1f, dens), 0x66FFD24D);
        offsetText.setBackground(offBg);
        offsetText.setPadding((int) (12 * dens), (int) (4 * dens),
                (int) (12 * dens), (int) (4 * dens));
        offsetText.setVisibility(View.GONE);
        FrameLayout.LayoutParams offLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.START);
        offLp.leftMargin = sp * 2;
        offLp.bottomMargin = bottomInset + sp;
        root.addView(offsetText, offLp);

        // the plain offset readout lives along the bottom edge, under the TL button
        offsetFoot = new android.widget.TextView(this);
        offsetFoot.setTextSize(12f);
        offsetFoot.setTextColor(0xFFFFFFFF);
        offsetFoot.setGravity(Gravity.CENTER);
        offsetFoot.setVisibility(View.GONE);
        FrameLayout.LayoutParams footLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        footLp.bottomMargin = (int) (2 * getResources().getDisplayMetrics().density);
        root.addView(offsetFoot, footLp);

        // no fix for a while: a red satellite above the button says so
        gpsLostIcon = new android.widget.ImageView(this);
        gpsLostIcon.setImageResource(R.drawable.ic_no_gps);
        gpsLostIcon.setVisibility(View.GONE);
        int gpsSize = (int) (22 * getResources().getDisplayMetrics().density);
        FrameLayout.LayoutParams gpsLp = new FrameLayout.LayoutParams(gpsSize, gpsSize,
                Gravity.BOTTOM | Gravity.END);
        gpsLp.rightMargin = sp * 3 + (trainSize - gpsSize) / 2;
        gpsLp.bottomMargin = bottomInset + trainSize + (int) (24 * getResources()
                .getDisplayMetrics().density);
        root.addView(gpsLostIcon, gpsLp);

        // "which line?" prompt: a slim bar that asks the driver instead of guessing
        linePrompt = new android.widget.LinearLayout(this);
        linePrompt.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        linePrompt.setGravity(Gravity.CENTER_VERTICAL);
        int pp = sp + 2;
        linePrompt.setPadding(pp + 10, pp, pp + 10, pp);
        android.graphics.drawable.GradientDrawable promptBg =
                new android.graphics.drawable.GradientDrawable();
        promptBg.setColor(0xF0202327);
        promptBg.setCornerRadius(sp * 2.5f);
        promptBg.setStroke((int) Math.max(1, dens), 0x66FFFFFF);
        linePrompt.setBackground(promptBg);

        android.widget.TextView promptLabel = new android.widget.TextView(this);
        promptLabel.setText("Which line?");
        promptLabel.setTextSize(14);
        promptLabel.setTextColor(0xFFEDEDED);
        promptLabel.setPadding(0, 0, sp * 2, 0);
        linePrompt.addView(promptLabel);

        promptSlow = new android.widget.TextView(this);
        promptSlow.setTextSize(15);
        promptSlow.setTextColor(0xFFFFFFFF);
        promptSlow.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        promptSlow.setPadding(sp * 2, pp, sp * 2, pp);
        promptSlow.setOnClickListener(v -> chooseLine(1));
        linePrompt.addView(promptSlow);

        promptFast = new android.widget.TextView(this);
        promptFast.setTextSize(15);
        promptFast.setTextColor(0xFFFFFFFF);
        promptFast.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        promptFast.setPadding(sp * 2, pp, sp * 2, pp);
        promptFast.setOnClickListener(v -> chooseLine(2));
        linePrompt.addView(promptFast);

        linePrompt.setVisibility(View.GONE);
        FrameLayout.LayoutParams promptLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        promptLp.topMargin = sp * 10;
        root.addView(linePrompt, promptLp);
        addGpxButtons(root, bottomInset);   // record, stop and the readout, no menu needed

        // An interrupted recording leaves a working copy behind. Offer it back rather than
        // leave the driver wondering where the night went: saved into Downloads under a name
        // that says what it is.
        new Thread(() -> {
            // While a recording runs, its working copy is live and not stale - but copies
            // left by an earlier run still are. Skipping everything while recording is what
            // kept three hours of 14 December out of sight until the next launch.
            String recovered = rec.isRecording()
                    ? rec.recoverLeftovers() : rec.recoverInterrupted();
            if (recovered == null) return;
            runOnUiThread(() -> android.widget.Toast.makeText(this,
                    "Recovered interrupted recording: " + recovered,
                    android.widget.Toast.LENGTH_LONG).show());
        }, "recover-gpx").start();


        searchBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) { applySearch(e.toString()); }
        });

        mapView.setCandidateListener(w -> {
            hideSearch();
            confirmChosenLocation(w);
        });

        mapView.setLongPressListener((wx, wy) -> onMapLongPress(wx, wy));
       mapView.setRouteDragListener(new MapView.RouteDragListener() {
            @Override
            public void onRouteDragStart() {
                android.widget.Toast.makeText(MainActivity.this,
                        "Drag the route where you want it to go",
                        android.widget.Toast.LENGTH_SHORT).show();
            }

            @Override
            public void onRouteDragEnd(float sx, float sy, float ex, float ey) {
                onRouteDragged(sx, sy, ex, ey);
            }
        });

        setContentView(root);
        root.requestApplyInsets();
        applyOptions();
        loadData();
    }

    private int actionBarHeight() {
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.actionBarSize, tv, true)) {
            return getResources().getDimensionPixelSize(tv.resourceId);
        }
        return (int) (56 * getResources().getDisplayMetrics().density);
    }

    private void applyOptions() {
        boolean markers = prefs.getBoolean("markers", true);
        boolean wptDist = prefs.getBoolean("wptdist", true);
        String filter = prefs.getString("filter", "");
        lineView.setOptions(markers, wptDist, filter);
        mapView.setFilter(filter);
        lineView.setVisibility(mapMode ? View.GONE : View.VISIBLE);
        mapView.setVisibility(mapMode ? View.VISIBLE : View.GONE);
        if (trainBtn != null) trainBtn.setVisibility(mapMode ? View.VISIBLE : View.GONE);
        // the readout only belongs on the map; the line view has its own position marks
        if (mapView != null && !mapMode) mapView.setReadout(null);
    }


    // ------------------------------------------------- train-length countdown

    /**
     * Draw the line across the railway where the countdown will finish.
     *
     * <p>It is placed from the chainage at the moment the button was pressed: the train's length
     * plus the margin along the line it is on, which is the same distance the countdown counts.
     */
    private void showMarkLine() {
        if (mapView == null || pos == null || !pos.valid || data == null
                || pos.line == null || pos.line.isEmpty()) {
            return;
        }
        float ahead = (trainLengthM + MARK_MARGIN_M) / 1609.344f;
        // Travelling in the up direction means the chainage is falling, so "ahead" is a
        // subtraction. Adding it regardless put the finish line behind the train whenever
        // the mileage was running the other way.
        if (!facingIncreasing()) ahead = -ahead;
        // Measured from where the button was pressed, not from the train: the mark is a
        // place on the track, and turning the heading round has to move it to the other
        // side of that place rather than leave it where the old direction put it.
        float origin = Float.isNaN(markAnchorDist) ? pos.dist : markAnchorDist;
        float target = origin + ahead;
        float[] xy = new float[2];
        if (!Locator.pointAt(data, pos.line, target, xy)) return;
        // The lookup falls back to the nearest part when the chainage lies outside the one
        // it matched, which can land the line somewhere else entirely. A mark that is not
        // roughly the right distance ahead is worse than no mark at all, so it is dropped.
        // Measured from where the button was pressed, which is where the distance counts
        // from: measured from the train, a retry made after moving off found the line
        // "too close" and dropped it.
        float want = trainLengthM + MARK_MARGIN_M;
        float[] from = new float[2];
        if (!Locator.pointAt(data, pos.line, origin, from)) {
            from[0] = pos.x;
            from[1] = pos.y;
        }
        float got = (float) Math.hypot(xy[0] - from[0], xy[1] - from[1]);
        if (got < want * 0.5f || got > want * 2f) {
            android.util.Log.d("TrainMark", "finish line would be " + Math.round(got)
                    + " m away, expected about " + Math.round(want) + " m: not drawn");
            return;
        }
        // And it has to be in front of the train on the map, not behind it. Chainage alone
        // does not guarantee that when the lookup has fallen back to another part of the
        // line, and a finish line behind the train is exactly what was reported.
        float speedNow = effectiveSpeedMps();
        float travelHdg = currentHeading();
        if (speedNow > 1.5f && got > 15f && !Float.isNaN(travelHdg)) {
            // The way the train is MOVING. pos.bearing is only the way the line happens to
            // be drawn in the data, which is backwards on half the railway and rejected a
            // correct finish line whenever the train ran against it.
            double th = Math.toRadians(travelHdg);
            float forward = (float) (Math.sin(th) * (xy[0] - pos.x)
                    + Math.cos(th) * (xy[1] - pos.y));
            if (forward <= 0f) {
                android.util.Log.d("TrainMark", "finish line would be behind the train: not drawn");
                return;
            }
        }
        mapView.setMarkLine(xy[0], xy[1], pos.bearing);
        markLineDrawn = true;
        android.util.Log.d("TrainMark", "finish line at " + Math.round(want)
                + " m along " + pos.line + (lastIncreasing ? " (increasing)" : " (decreasing)"));
    }

    private void hideMarkLine() {
        markLineDrawn = false;
        if (mapView != null) mapView.clearMarkLine();
    }

    /** Tap: start the countdown, or cancel one already running. */
    private void toggleTrainMark() {
        if (markRunning) {
            markRunning = false;
            markHandler.removeCallbacks(markTick);
            markTravelledM = 0f;
            markAnchorDist = Float.NaN;
            hideMarkLine();
            updateTrainBtn();
            return;
        }
        if (trainLengthM <= 0f) {
            showTrainLengthDialog();
            return;
        }
        markRunning = true;
        markTravelledM = 0f;
        markLastTickMs = 0L;
        markAnchorDist = pos != null && pos.valid ? pos.dist : Float.NaN;
        // start the loop from where we are: the first fix then tells us how far the
        // track says we have gone since pressing the button
        markLastChainageM = pos != null && pos.valid ? pos.dist * 1609.344f : Float.NaN;
        markLastIntegralM = 0f;
        showMarkLine();
        updateTrainBtn();
        markHandler.post(markTick);
    }

    /**
     * Distance is integrated from the platform's speed rather than from position
     * deltas: GPS speed comes from Doppler and is stable to a fraction of a m/s, while
     * differencing 1 Hz positions picks up metres of jitter. Speed alone drifts, though,
     * so every fix also pulls the total towards what the chainage says we covered -
     * see {@link #reconcileMark}. Speed fills the gaps between fixes; the track keeps
     * the running total honest.
     */
    private final Runnable markTick = new Runnable() {
        @Override
        public void run() {
            if (!markRunning) return;
            long now = android.os.SystemClock.elapsedRealtime();
            if (markLastTickMs > 0L) {
                long dt = Math.min(2000L, now - markLastTickMs);
                float v = effectiveSpeedMps();
                if (v < MARK_MIN_SPEED_MPS) v = 0f;
                if (v > 70f) v = 70f;
                markTravelledM += v * dt / 1000f;
            }
            markLastTickMs = now;
            updateTrainBtn();
            if (markTravelledM >= trainLengthM + MARK_MARGIN_M) {
                finishMark();
                return;
            }
            markHandler.postDelayed(this, 100L);
        }
    };

    /** Rear is clear: stop counting, say so in the log, and sound the tone. */
    private void finishMark() {
        if (!markRunning) return;
        markRunning = false;
        markHandler.removeCallbacks(markTick);
        hideMarkLine();
        updateTrainBtn();
        android.util.Log.d("TrainMark", "rear clear at "
                + Math.round(markTravelledM) + " m (length " + trainLengthM
                + " + margin " + MARK_MARGIN_M + ")");
        beep();
    }

    /**
     * Pull the running total towards the distance the chainage says we actually covered
     * since the previous fix. The integral is smooth but blind: a stalled frame loses
     * its interval, a speed bias accumulates, and a tunnel holds a stale speed. The
     * chainage has none of those faults, so each fix hands it a share of the correction.
     *
     * Only the share is taken, not the whole correction, because 1 Hz chainage carries a
     * metre or two of its own noise; a 60% pull converges within a few fixes while that
     * noise shows up as centimetres rather than metres.
     *
     * Fixes taken while stopped are skipped: their chainage difference is jitter, not
     * movement.
     */
    private void reconcileMark() {
        if (!markRunning || pos == null || !pos.valid) return;
        // The line used to get one attempt, at the press. If that fix was poor, or the
        // direction not yet known, the countdown ran on with no line on the map. Keep
        // trying on each fix until it is there.
        if (Float.isNaN(markAnchorDist)) markAnchorDist = pos.dist;
        if (!markLineDrawn) showMarkLine();
        float trackM = pos.dist * 1609.344f;
        if (Float.isNaN(markLastChainageM)) {
            markLastChainageM = trackM;
            markLastIntegralM = markTravelledM;
            return;
        }
        float sinceIntegrated = markTravelledM - markLastIntegralM;
        float trackDelta = trackM - markLastChainageM;
        boolean moving = effectiveSpeedMps() >= MARK_MIN_SPEED_MPS;
        // a re-snap to another line, or a data gap, moves the chainage by miles: leave
        // the total alone and restart the comparison from here
        if (moving && Math.abs(trackDelta) < 200f) {
            float truth = Math.abs(trackDelta);
            float wanted = sinceIntegrated + (truth - sinceIntegrated)
                    * MARK_RECONCILE_WEIGHT;
            markTravelledM += wanted - sinceIntegrated;
        }
        markLastChainageM = trackM;
        markLastIntegralM = markTravelledM;
        // the correction can carry the total past the end between ticks
        if (markTravelledM >= trainLengthM + MARK_MARGIN_M) finishMark();
    }

    private void updateTrainBtn() {
        if (trainBtn != null) trainBtn.setText("TL");
        if (offsetText == null) return;
        if (offsetRunning()) {
            // The countdown takes over the readout above the button, which is the only
            // place it fits legibly once the button itself is this small. The margin is
            // part of the figure being counted down, not something that runs past zero,
            // so the driver reads a single number falling to nought.
            float remaining = trainLengthM + MARK_MARGIN_M - markTravelledM;
            if (remaining < 0f) remaining = 0f;
            offsetText.setTextSize(22f);
            offsetText.setTextColor(0xFFFFD24D);
            offsetText.setText(String.format(java.util.Locale.UK, "%.0f m", remaining));
            offsetText.setVisibility(View.VISIBLE);
            if (offsetFoot != null) offsetFoot.setVisibility(View.GONE);
        } else {
            offsetText.setVisibility(View.GONE);
            updateOffsetFoot();
        }
    }

    private boolean offsetRunning() {
        return markRunning;
    }

    /** The plain offset readout, along the bottom edge under the TL button. */
    private void updateOffsetFoot() {
        if (offsetFoot == null) return;
        if (markRunning || lastFix == null || pos == null) {
            offsetFoot.setVisibility(View.GONE);
            return;
        }
        offsetFoot.setText("offset " + Math.round(pos.offset) + " m   "
                + Fmt.compass(pos.bearing));
        offsetFoot.setVisibility(View.VISIBLE);
    }

    /** Two seconds of a loud tone: the rear-clear cue has to carry in a cab. */
    private void beep() {
        new Thread(() -> {
            final int rate = 44100;
            final int seconds = 2;
            final int frames = rate * seconds;
            short[] buf = new short[frames];
            for (int i = 0; i < frames; i++) {
                buf[i] = (short) (Short.MAX_VALUE * 0.95
                        * Math.sin(2 * Math.PI * 880.0 * i / rate));
            }
            android.media.AudioTrack t = new android.media.AudioTrack(
                    android.media.AudioManager.STREAM_ALARM, rate,
                    android.media.AudioFormat.CHANNEL_OUT_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT,
                    frames * 2, android.media.AudioTrack.MODE_STATIC);
            try {
                t.write(buf, 0, frames);
                t.setVolume(1f);
                t.play();
                Thread.sleep(seconds * 1000L + 400L);
            } catch (Exception ignored) {
                // an audio failure must not take the countdown down with it
            } finally {
                try { t.release(); } catch (Exception ignored) { }
            }
        }).start();
    }

    /** Train length, in metres, starting from whatever is already set. */
    private void showTrainLengthDialog() {
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (density * 18f);

        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setPadding(pad, (int) (density * 8f), pad, 0);

        android.widget.TextView label = new TextView(this);
        label.setText("Length in metres");
        label.setTextSize(13f);
        label.setTextColor(0xFFB9BEC3);
        col.addView(label);

        final android.widget.EditText box = new android.widget.EditText(this);
        box.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        box.setTextSize(30f);
        box.setTextColor(0xFFFFFFFF);
        box.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        box.setGravity(Gravity.CENTER);
        box.setSingleLine(true);
        // show what is set now, and select it so typing simply replaces it
        if (trainLengthM > 0f) {
            box.setText(String.valueOf(Math.round(trainLengthM)));
            box.setSelection(box.getText().length());
        } else {
            box.setHint("e.g. 116");
            box.setHintTextColor(0xFF7A8085);
        }
        android.graphics.drawable.GradientDrawable field =
                new android.graphics.drawable.GradientDrawable();
        field.setColor(0xFF16181B);
        field.setCornerRadius(12 * density);
        field.setStroke((int) Math.max(1, density), 0xFF3A3F44);
        box.setBackground(field);
        int inPad = (int) (density * 10f);
        box.setPadding(inPad, inPad, inPad, inPad);
        android.widget.LinearLayout.LayoutParams fieldLp =
                new android.widget.LinearLayout.LayoutParams(-1, -2);
        fieldLp.topMargin = (int) (density * 6f);
        col.addView(box, fieldLp);

        final android.widget.TextView caption = new TextView(this);
        caption.setTextSize(13f);
        caption.setTextColor(0xFFB9BEC3);
        caption.setPadding(0, (int) (density * 10f), 0, 0);
        android.widget.LinearLayout.LayoutParams capLp =
                new android.widget.LinearLayout.LayoutParams(-1, -2);
        capLp.bottomMargin = (int) (density * 6f);
        col.addView(caption, capLp);

        // say what the countdown will actually run from, margin included
        final Runnable refreshCaption = new Runnable() {
            @Override
            public void run() {
                float v;
                try {
                    v = Float.parseFloat(box.getText().toString().trim());
                } catch (Exception e) {
                    caption.setText("Rear-clear countdown needs a length");
                    return;
                }
                if (v <= 0f) {
                    caption.setText("Rear-clear countdown needs a length");
                    return;
                }
                caption.setText("Rear-clear countdown from "
                        + Math.round(v + MARK_MARGIN_M) + " m");
            }
        };
        box.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable e) { refreshCaption.run(); }
        });
        refreshCaption.run();

        new android.app.AlertDialog.Builder(this)
                .setTitle("Train Length")
                .setView(col)
                .setPositiveButton("Save", (d, w) -> {
                    float v;
                    try {
                        v = Float.parseFloat(box.getText().toString().trim());
                    } catch (Exception e) {
                        return;
                    }
                    if (v <= 0f || v > 2000f) return;
                    trainLengthM = v;
                    prefs.edit().putFloat("trainLengthM", v).apply();
                    updateTrainBtn();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --------------------------------------------------------------- search

    private void showSearch() {
        if (!mapMode) {
            mapMode = true;
            prefs.edit().putBoolean("mapMode", true).apply();
            invalidateOptionsMenu();
            applyOptions();
        }
        searchBar.setVisibility(View.VISIBLE);
        searchBox.setText("");
        searchBox.requestFocus();
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(searchBox, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        if (infoBar != null) infoBar.setVisibility(View.GONE);
        searchStatus.setText("Type a station name");
        mapView.clearCandidates();
    }

    private void hideSearch() {
        searchBar.setVisibility(View.GONE);
        mapView.clearCandidates();
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && searchBox != null) imm.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
        updateHeader();
    }

    /** Filter in the background and drop the hits onto the map as pins. */
    private void applySearch(String raw) {
        String q = raw == null ? "" : raw.trim().toLowerCase();
        java.util.ArrayList<RailData.Wpt> hits = new java.util.ArrayList<>();
        if (data != null && !q.isEmpty()) {
            java.util.ArrayList<RailData.Wpt> found = new java.util.ArrayList<>();
            for (RailData.Wpt w : data.wpts) {
                // every named waypoint is navigable, whatever group it came from
                if (w.name.toLowerCase().contains(q)) found.add(w);
            }
            // OSM junctions and signal boxes are navigable too: wrap them as waypoints
            // so they can be a start, destination or via just like a station
            if (features != null && features.loaded) {
                for (RailFeatures.Feature ft : features.items) {
                    if (ft.name.isEmpty()) continue;
                    if (ft.type != RailFeatures.JUNCTION && ft.type != RailFeatures.SIGNAL_BOX) continue;
                    if (!ft.name.toLowerCase().contains(q)) continue;
                    RailData.Wpt fw = new RailData.Wpt();
                    fw.name = ft.name;
                    fw.x = ft.x;
                    fw.y = ft.y;
                    fw.group = "G02";
                    Locator.Pos lp = Locator.locateXY(data, ft.x, ft.y);
                    fw.line = lp.valid ? lp.line : "";
                    fw.dist = lp.valid ? lp.dist : 0f;
                    found.add(fw);
                }
            }
            float cx = 0f, cy = 0f;
            boolean have = false;
            if (RouteHolder.hasPos) {
                double[] xy = Projection.toGrid(data.projection, RouteHolder.lastLon, RouteHolder.lastLat);
                if (xy != null) {
                    cx = (float) xy[0];
                    cy = (float) xy[1];
                    have = true;
                }
            }
            final float fcx = cx, fcy = cy;
            final boolean fhave = have;
            found.sort((a1, b1) -> Double.compare(
                    matchScore(a1, q, fcx, fcy, fhave), matchScore(b1, q, fcx, fcy, fhave)));
            // Keep the cluster around the best match: a stray far-away name duplicate
            // (London Liverpool Street for a search of "Liverpool") must not frame the country.
            if (!found.isEmpty()) {
                RailData.Wpt best = found.get(0);
                for (RailData.Wpt w : found) {
                    if (hits.size() >= 10) break;
                    if (Math.hypot(w.x - best.x, w.y - best.y) < 25000f) hits.add(w);
                }
            }
        }
        searchHits.clear();
        searchHits.addAll(hits);
        if (q.isEmpty()) {
            showList(false);
            searchStatus.setText("Type a station name");
            return;
        }
        if (hits.isEmpty()) {
            showList(false);
            searchStatus.setText("No matches for \"" + raw.trim() + "\"");
            return;
        }

        java.util.ArrayList<java.util.Map<String, String>> rows = new java.util.ArrayList<>();
        for (RailData.Wpt w : hits) {
            java.util.HashMap<String, String> row = new java.util.HashMap<>();
            row.put("name", w.name);
            row.put("detail", w.line + "   " + Fmt.dist(w.dist, data == null ? 0 : data.unitFor(w.line), false));
            rows.add(row);
        }
        android.widget.SimpleAdapter adapter = new android.widget.SimpleAdapter(this, rows,
                android.R.layout.simple_list_item_2,
                new String[]{"name", "detail"},
                new int[]{android.R.id.text1, android.R.id.text2});
        searchList.setAdapter(adapter);
        showList(true);
        searchStatus.setText(hits.size() + (hits.size() == 1 ? " match" : " matches")
                + (searchMode == 1 ? " - pick the via point" : " - pick one, then tap the pin"));
    }

    /** Station code (CRS) carried in the name, e.g. "Liverpool Lime Street [LIV]" -> LIV. */
    private static String crsOf(RailData.Wpt w) {
        int a = w.name.lastIndexOf('['), b = w.name.lastIndexOf(']');
        return (a >= 0 && b > a) ? w.name.substring(a + 1, b).trim() : "";
    }

    /**
     * Ranking: an exact three-letter station code wins outright, then a code prefix,
     * then a name prefix, then loose matches - ties broken by distance from the user.
     */
    private static double matchScore(RailData.Wpt w, String q, float cx, float cy, boolean have) {
        String qu = q.toUpperCase();
        String crs = crsOf(w).toUpperCase();
        double s;
        if (!crs.isEmpty() && crs.equals(qu)) s = -2e9;
        else if (!crs.isEmpty() && crs.startsWith(qu)) s = -1e9;
        else if (w.name.toLowerCase().startsWith(q)) s = 0;
        else s = 1e9;
        if (have) s += Math.hypot(w.x - cx, w.y - cy);
        return s;
    }

    private void showList(boolean visible) {
        if (searchList == null) return;
        int h = (int) (getResources().getDisplayMetrics().heightPixels * 0.55f);
        android.view.ViewGroup.LayoutParams lp = searchList.getLayoutParams();
        lp.height = visible ? h : 0;
        searchList.setLayoutParams(lp);
        searchList.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** Chosen from the list: fly to it and let the user confirm the exact point on the map. */
    private void pickFromList(int position) {
        if (position < 0 || position >= searchHits.size() || data == null) return;
        RailData.Wpt w = searchHits.get(position);

        showList(false);
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && searchBox != null) imm.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);

        // every duplicate of this place (same name, or within 250 m) becomes a pin to choose from
        java.util.ArrayList<RailData.Wpt> local = new java.util.ArrayList<>();
        for (RailData.Wpt o : data.wpts) {
            if (!"G01".equals(o.group) && !"G02".equals(o.group)) continue;
            if (o.group.equals(w.group) && o.name.equalsIgnoreCase(w.name)) local.add(o);
        }
        if (local.isEmpty()) local.add(w);

        // Browsing a place is far easier north-up: while the map is not following, its
        // rotation has nothing to do with our direction of travel. The preference is
        // untouched and heading-up comes back when following resumes.
        if (mapView.isHeadingUp()) {
            mapView.setHeadingUpQuiet(false);
            temporaryNorthUp = true;
        }
        // the search wants a close look at the destination, but confirming a route
        // should put the map back at the zoom it was driving at
        preSearchMpp = mapView.getMetresPerPixel();
        mapView.centreOn(w.x, w.y, 1.2f);
        mapView.setCandidates(local, false);
        searchStatus.setText(local.size() == 1
                ? "Tap the pin to navigate to " + w.name
                : local.size() + " points match - tap the pin you want");
    }

    /** A pin was chosen: either it becomes the destination, or a via if we are adding one. */
    /**
     * Confirm the place before routing to it. Picking a pin used to start a route
     * straight away, which is easy to do by accident while panning the map; the dialog
     * restates what was picked, where it is on the railway, and how far away it is.
     */
    private void confirmChosenLocation(RailData.Wpt w) {
        if (w == null) return;
        StringBuilder detail = new StringBuilder();
        if (w.line != null && !w.line.isEmpty()) {
            detail.append("Line ").append(w.line).append("   ")
                    .append(mileageText(w.dist)).append("\n");
        }
        if (pos != null && pos.valid) {
            float away = (float) Math.hypot(w.x - pos.x, w.y - pos.y);
            detail.append(dist(away)).append(" from your position");
        }
        boolean via = searchMode == 1;
        new android.app.AlertDialog.Builder(this)
                .setTitle((via ? "Add via point: " : "Navigate to ") + w.name)
                .setMessage(detail.toString().trim())
                .setPositiveButton("Start route", (d, which) -> {
                    onLocationChosen(w);
                    followTrainInHeadingUp();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Back to the driving view: centred on the train, following, heading up. */
    private void followTrainInHeadingUp() {
        if (mapView == null) return;
        float zoom = preSearchMpp > 0f ? preSearchMpp : mapView.getMetresPerPixel();
        preSearchMpp = 0f;
        if (pos != null && pos.valid) {
            mapView.centreOnTrain(zoom);
        }
        // centreOnTrain deliberately releases follow, so ask for it afterwards
        mapView.setAutoTrack(true);
        // a confirmed route means driving, so drop any north-up browsing state
        temporaryNorthUp = false;
        prefs.edit().putBoolean("headingUp", true).apply();
        mapView.setHeadingUp(true);
        invalidateOptionsMenu();
    }

    private void onLocationChosen(RailData.Wpt w) {
        RouteHolder.snapshot();
        if (searchMode == 1) {
            RouteHolder.vias.add(w);
        } else {
            RouteHolder.destination = w;
            RouteHolder.vias.clear();
        }
        searchMode = 0;
        // The search is finished once a pin has been chosen, so close the bar and drop
        // the pins rather than leaving the user to dismiss them.
        hideSearch();
        buildRoute();
    }

    /** Station held by the no-route badge until the train is past it. */
    private RailData.Wpt noRouteHold;
    /** Straight-line distance to that station when it was picked. */
    private float holdStraightM = Float.MAX_VALUE;
    /** Distance to the no-route badge station, measured along the track. */
    private float noRouteAheadM = -1f;
    /** ELR the approach hold was picked on. */
    private String holdLine;
    /** Straight-line distance to the approach hold when it was picked. */
    private float holdApproachStraightM = Float.MAX_VALUE;
    /** ELR the badge hold was picked on. */
    private String badgeLine;
    /** Set when the direction of travel has just flipped, so the bearing can snap. */
    /** GPX recording, and the buttons that drive it without opening a menu. */
    /** The recording, as this process can see it: it lives in the service. */
    private final RecordingMirror rec = new RecordingMirror(this);
    /** The id sent with the stop now waiting for its file, or null. */
    private String pendingStopId;
    private RecButton gpxBtn;
    /** Distance and time of the recording in progress, shown under the buttons. */
    private android.widget.TextView gpxStats;
    private boolean gpxStatsTicking;
    /** Whether the options menu was last built with a recording running. */
    private boolean gpxMenuRecording;
    private android.widget.Button gpxStopBtn;
    private final java.util.HashSet<String> gpxPlacesSeen = new java.util.HashSet<>();
    private float gpxFirstX = Float.NaN, gpxFirstY = Float.NaN;
    private float gpxLastX = Float.NaN, gpxLastY = Float.NaN;

    private boolean directionChanged;
    /** Previous ground-track bearing, used to tell a reversal from an ELR hand-over. */
    private float lastTravelBearing = Float.NaN;
    /** Position when travelBearing was last updated, so a jump is not mistaken for travel. */
    private float lastTravelX = Float.NaN, lastTravelY = Float.NaN;
    /** Line the last fix was matched to, to notice a change of source. */
    private String lineJustMatched = "";

    /** Last "next station" the badge showed, so a change can be logged once. */
    private String lastNextBadge;

    /** Feature the user has asked to move, waiting for the tap that places it. */
    private RailFeatures.Feature pendingMove;

    /** User edits to named locations: DEL / REN / ADD lines in preferences. */
    private static final String LOC_KEY = "locationEdits";

    private java.util.List<String> locEdits() {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        String s = prefs.getString(LOC_KEY, "");
        for (String ln : s.split("\n")) {
            if (!ln.trim().isEmpty()) out.add(ln);
        }
        return out;
    }

    private void saveLocEdits(java.util.List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String ln : list) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(ln);
        }
        prefs.edit().putString(LOC_KEY, sb.toString()).apply();
    }

    /** Rewrite the loaded waypoints to match the user's edits. */
    /** Reset from the pristine copies, then re-apply the overlay. */
    private void resetFromBase() {
        if (data != null && !data.baseWpts.isEmpty()) {
            data.wpts.clear();
            data.wpts.addAll(data.baseWpts);
        }
        if (features != null && !features.baseItems.isEmpty()) {
            features.items.clear();
            features.items.addAll(features.baseItems);
            features.restoreBasePositions();
        }
    }

    private void applyLocationEdits() {
        if (data == null) return;
        resetFromBase();
        java.util.HashSet<String> deleted = new java.util.HashSet<>();
        java.util.HashSet<String> featGone = new java.util.HashSet<>();
        java.util.HashSet<String> featNames = new java.util.HashSet<>();
        java.util.HashMap<String, String> featRenamed = new java.util.HashMap<>();
        java.util.HashMap<String, String> renamed = new java.util.HashMap<>();
        java.util.HashMap<String, float[]> featureMoves = new java.util.HashMap<>();
        java.util.ArrayList<RailData.Wpt> added = new java.util.ArrayList<>();
        java.util.ArrayList<RailFeatures.Feature> addedFeatures = new java.util.ArrayList<>();
        for (String ln : locEdits()) {
            String[] p = ln.split("\t", -1);
            if (p.length >= 3 && p[0].equals("DEL")) {
                deleted.add(p[1] + "|" + p[2]);
            } else if (p.length >= 4 && p[0].equals("REN")) {
                renamed.put(p[1] + "|" + p[2], p[3]);
            } else if (p.length >= 4 && p[0].equals("FDEL")) {
                featGone.add(p[1] + "|" + p[2]);
            } else if (p.length >= 4 && p[0].equals("FREN")) {
                featRenamed.put(p[1] + "|" + p[2], p[3]);
            } else if (p.length >= 4 && p[0].equals("FMOV")) {
                featureMoves.put(p[1], new float[]{Float.parseFloat(p[2]), Float.parseFloat(p[3])});
            } else if (p.length >= 5 && p[0].equals("FADD")) {
                // junctions, tunnels and level crossings are map features, not stations
                RailFeatures.Feature nf = new RailFeatures.Feature();
                nf.type = p[1].isEmpty() ? RailFeatures.JUNCTION : p[1].charAt(0);
                nf.name = p[2];
                try {
                    nf.x = Float.parseFloat(p[3]);
                    nf.y = Float.parseFloat(p[4]);
                } catch (NumberFormatException e) {
                    continue;
                }
                nf.added = true;
                addedFeatures.add(nf);
            } else if (p.length >= 7 && p[0].equals("ADD")) {
                RailData.Wpt nw = new RailData.Wpt();
                nw.line = p[1];
                try { nw.dist = Float.parseFloat(p[2]); } catch (Exception e) { continue; }
                nw.name = p[3];
                try {
                    nw.x = Float.parseFloat(p[4]);
                    nw.y = Float.parseFloat(p[5]);
                } catch (Exception e) { continue; }
                // an entry with no group field predates the station question: treat it as
                // a plain location rather than silently making a station of it
                nw.group = p.length > 6 ? p[6] : ADDED_GROUP;
                nw.added = true;
                if (ADDED_GROUP.equals(nw.group) && data != null
                        && !data.groups.containsKey(ADDED_GROUP)) {
                    data.groups.put(ADDED_GROUP, "Added locations");
                }
                added.add(nw);
            }
        }
        if (features != null && features.loaded) {
            for (int i = features.items.size() - 1; i >= 0; i--) {
                RailFeatures.Feature f = features.items.get(i);
                String k = Math.round(f.x) + "|" + Math.round(f.y);
                // position only: a name is not an identity, and two junctions can share one
                if (featGone.contains(k)) {
                    features.items.remove(i);
                } else {
                    String nn = featRenamed.get(k);
                    if (nn != null) f.name = nn;
                }
            }
            android.util.Log.d("MoveDbg", "apply moves=" + featureMoves.size()
                    + " items=" + features.items.size());
            if (!featureMoves.isEmpty()) {
                for (RailFeatures.Feature f : features.items) {
                    String key = Math.round(f.baseX) + "|" + Math.round(f.baseY);
                    float[] to = featureMoves.get(key);
                    if (to != null) {
                        android.util.Log.d("MoveDbg", "moving " + f.name + " -> "
                                + to[0] + "," + to[1]);
                        f.x = to[0];
                        f.y = to[1];
                    }
                }
                features.reindex();
            }
            for (RailFeatures.Feature nf : addedFeatures) features.add(nf);
            if (mapView != null) mapView.invalidate();
        }
        for (int i = data.wpts.size() - 1; i >= 0; i--) {
            RailData.Wpt w = data.wpts.get(i);
            if (deleted.contains(w.line + "|" + w.dist)) data.wpts.remove(i);
        }
        for (RailData.Wpt w : data.wpts) {
            String nn = renamed.get(w.line + "|" + w.dist);
            if (nn != null) w.name = nn;
        }
        java.util.HashSet<String> have = new java.util.HashSet<>();
        for (RailData.Wpt w : data.wpts) have.add(w.line + "|" + w.dist);
        for (RailData.Wpt w : added) {
            if (have.add(w.line + "|" + w.dist)) data.wpts.add(w);
        }
        java.util.LinkedHashMap<String, java.util.ArrayList<RailData.Wpt>> byLine =
                new java.util.LinkedHashMap<>();
        for (RailData.Wpt w : data.wpts) {
            java.util.ArrayList<RailData.Wpt> list = byLine.get(w.line);
            if (list == null) {
                list = new java.util.ArrayList<>();
                byLine.put(w.line, list);
            }
            list.add(w);
        }
        // nextWaypoint walks these lists in order, so they must stay sorted by
        // chainage: without this the "next" station came out as one further up the line
        for (java.util.ArrayList<RailData.Wpt> list2 : byLine.values()) {
            list2.sort((a1, b1) -> Float.compare(a1.dist, b1.dist));
        }
        data.byLine.clear();
        data.byLine.putAll(byLine);
    }

    /** Nearest named waypoint to a map point, or null. */
    private RailData.Wpt nearestWpt(float x, float y, float maxDist) {
        if (data == null) return null;
        RailData.Wpt best = null;
        float bestD = maxDist;
        for (RailData.Wpt w : data.wpts) {
            float d = (float) Math.hypot(w.x - x, w.y - y);
            if (d < bestD) { bestD = d; best = w; }
        }
        return best;
    }

    /** Tap on the map: offer editing for a named location, or add one here. */
    /** A tap either places a pending move or opens the location sheet. */
    private void onMapTap(float x, float y) {
        if (pendingMove != null) {
            finishMove(pendingMove, x, y);
            return;
        }
        showLocationSheet(x, y);
    }

    /** Arm a move: the next tap on the map sets the new position. */
    private void beginMove(final RailFeatures.Feature f) {
        pendingMove = f;
        String what = f.name == null || f.name.isEmpty() ? "this location" : f.name;
        android.widget.Toast.makeText(this, "Tap where " + what + " should be",
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void finishMove(RailFeatures.Feature f, float x, float y) {
        pendingMove = null;
        java.util.List<String> edits = locEdits();
        String key = Math.round(f.baseX) + "|" + Math.round(f.baseY);
        java.util.ArrayList<String> kept = new java.util.ArrayList<>();
        for (String ln : edits) {
            String[] p = ln.split("\\t", -1);
            if (p.length >= 2 && p[0].equals("FMOV") && p[1].equals(key)) continue;
            kept.add(ln);
        }
        kept.add("FMOV\t" + key + "\t" + Math.round(x) + "\t" + Math.round(y));
        android.util.Log.d("MoveDbg", "saved: " + kept.get(kept.size() - 1)
                + " key=" + key);
        saveLocEdits(kept);
        applyLocationEdits();
        if (mapView != null) mapView.invalidate();
        if (lineView != null) lineView.invalidate();
        if (pos != null && pos.valid) updateHeader();
        android.widget.Toast.makeText(this, "Moved", android.widget.Toast.LENGTH_SHORT).show();
    }


    // ------------------------------------------------------------------ departures

    private Timetable timetable;

    /** The board dialog currently on screen, so a redraw replaces rather than stacks. */
    private android.app.AlertDialog boardDialog;

    /** Window edges in minutes relative to now; the +/- buttons move them. */
    private int boardStartMin = -10;
    private int boardEndMin = 60;

    /** Darwin's TIPLOC -> {CRS, name}, once loaded from the reference file. */
    private java.util.LinkedHashMap<String, String[]> darwinRef;

    /** Live state per headcode, from the movement feed while a board is open. */
    private final java.util.HashMap<String, String> liveStatus = new java.util.HashMap<>();
    private final java.util.HashSet<String> liveCancelled = new java.util.HashSet<>();
    private NrodClient nrod;
    private NrodClient nrodVstp;


    /**
     * Departures for the station the user is at, or the last one they looked at.
     *
     * One screen, one data path: this is the only place a board is built, so there is no
     * second implementation to drift out of use. If the timetable is not on the device it
     * is fetched first, with progress, and the board opens when it is ready.
     */
    /** Throw away the cached timetable and fetch it again, from Darwin when keys are set. */
    private void refreshTimetable() {
        int removed = 0;
        java.io.File[] files = getFilesDir().listFiles();
        if (files != null) {
            for (java.io.File f : files) {
                String n = f.getName();
                if (n.startsWith("timetable-") || n.startsWith("tiplocs-")) {
                    if (f.delete()) removed++;
                }
            }
        }
        android.util.Log.d("BoardDbg", "refreshed: removed " + removed + " cached files");
        showDepartures();
    }

    private void showDepartures() {
        boardStartMin = -10;
        boardEndMin = 60;
        if (timetable == null) timetable = new Timetable(getFilesDir());
        if (timetable.haveToday()) {
            openBoardForNearest();
            return;
        }
        final String u = prefs.getString("nrodUser", "").trim();
        final String p = prefs.getString("nrodPass", "");
        if (u.isEmpty() || p.isEmpty()) {
            showMessage("Add your Network Rail username and password in Settings first.");
            return;
        }
        final android.app.ProgressDialog pd = new android.app.ProgressDialog(this);
        pd.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        pd.setMax(100);
        pd.setMessage("Downloading today's timetable\u2026");
        pd.setCancelable(false);
        pd.show();
        new Thread(() -> {
            String error = null;
            int kept = 0;
            try {
                // CIF first: it is the full working timetable, including the non-passenger
                // and departmental trains Darwin does not carry (Derby R.T.C. departures).
                runOnUiThread(() -> pd.setMessage("Downloading full timetable…"));
                kept = timetable.download(u, p, (msg, pct) -> runOnUiThread(() -> {
                    pd.setMessage(msg);
                    pd.setProgress(pct);
                }));

                // Then Darwin, appended: its journeys are the CURRENT state of the
                // passenger plan, with overlays applied and cancellations resolved.
                String dk = prefs.getString("darwinKey", "").trim();
                String ds = prefs.getString("darwinSecret", "");
                if (!dk.isEmpty() && !ds.isEmpty()) {
                    runOnUiThread(() -> pd.setMessage("Adding Darwin services…"));
                    int dar = new DarwinS3(getFilesDir())
                            .downloadTimetable(dk, ds, timetable.indexFile(), true);
                    android.util.Log.d("BoardDbg", "merged CIF=" + kept + " Darwin=" + dar);
                    kept += dar;
                }
            } catch (Exception e) {
                error = e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage());
            }
            final String err = error;
            final int n = kept;
            runOnUiThread(() -> {
                pd.dismiss();
                if (err != null) {
                    showMessage("Timetable download failed: " + err);
                    return;
                }
                android.util.Log.d("BoardDbg", "downloaded schedules=" + n);
                openBoardForNearest();
            });
        }, "cif-download").start();
    }

    /** Nearest station, else the last one used, else the first the timetable knows. */
    private void openBoardForNearest() {
        String tiploc = null;
        String label = null;

        RailData.Wpt here = atStationWpt != null && "G01".equals(atStationWpt.group)
                ? atStationWpt : null;
        if (here == null && pos != null && pos.valid && data != null) {
            float best = 3000f;
            for (RailData.Wpt w : data.wpts) {
                if (!"G01".equals(w.group)) continue;
                float d = (float) Math.hypot(w.x - pos.x, w.y - pos.y);
                if (d < best) { best = d; here = w; }
            }
        }
        if (here != null) {
            tiploc = tiplocForStation(here.name);
            label = stationLabel(here.name);
        }
        android.util.Log.d("BoardDbg", "nearest=" + (here == null ? "none" : here.name)
                + " tiploc=" + tiploc + " posValid=" + (pos != null && pos.valid));

        if (tiploc == null) {
            tiploc = prefs.getString("lastBoardTiploc", "");
            label = prefs.getString("lastBoardName", "");
            if (!tiploc.isEmpty()) android.util.Log.d("BoardDbg", "using last board " + tiploc);
        }
        if (tiploc == null || tiploc.isEmpty()) {
            showBoardPicker();
            return;
        }
        showBoard(tiploc, label, false);
    }

    /** "Atherstone [ATH]" -> "Atherstone". */
    private static String stationLabel(String n) {
        if (n == null) return "";
        int i = n.indexOf(" [");
        return i > 0 ? n.substring(0, i) : n;
    }


    /** Darwin reference data, loaded once; empty when it has not been fetched. */
    private java.util.LinkedHashMap<String, String[]> darwinRef() {
        if (darwinRef == null) {
            darwinRef = new DarwinS3(getFilesDir()).loadCached();
            android.util.Log.d("BoardDbg", "darwin reference entries=" + darwinRef.size());
        }
        return darwinRef;
    }

    /** Display name for a TIPLOC: Darwin first, timetable second, code last. */
    private String nameOf(String tiploc,
                          java.util.LinkedHashMap<String, String> fallback) {
        String[] d = darwinRef().get(tiploc);
        if (d != null && d[1] != null && !d[1].isEmpty()) return d[1];
        String n = fallback == null ? null : fallback.get(tiploc);
        return n == null || n.isEmpty() ? tiploc : n;
    }

    /** The three-letter station code in "Atherstone [ATH]", or null. */
    private static String crsOf(String stationName) {
        if (stationName == null) return null;
        int a = stationName.indexOf('[');
        int b = stationName.indexOf(']', a + 1);
        if (a < 0 || b < 0 || b - a < 2) return null;
        String c = stationName.substring(a + 1, b).trim();
        return c.length() == 3 ? c.toUpperCase(java.util.Locale.UK) : null;
    }

    /** TIPLOC whose description matches a station name. */
    private String tiplocForStation(String stationName) {
        String want = stationLabel(stationName).trim().toLowerCase(java.util.Locale.UK);
        if (want.isEmpty()) return null;

        // A CRS code is exact: "Atherstone [ATH]" finds the TIPLOC whose CRS is ATH,
        // whatever Darwin calls the place.
        String crs = crsOf(stationName);
        if (crs != null) {
            for (java.util.Map.Entry<String, String[]> e : darwinRef().entrySet()) {
                if (crs.equals(e.getValue()[0])) {
                    android.util.Log.d("BoardDbg", "tiploc by CRS " + crs + " -> " + e.getKey()
                            + " (" + e.getValue()[1] + ")");
                    return e.getKey();
                }
            }
        }
        for (java.util.Map.Entry<String, String[]> e : darwinRef().entrySet()) {
            String n = e.getValue()[1];
            if (n != null && n.trim().toLowerCase(java.util.Locale.UK).equals(want)) {
                return e.getKey();
            }
        }
        for (java.util.Map.Entry<String, String[]> e : darwinRef().entrySet()) {
            String n = e.getValue()[1];
            if (n != null && n.trim().toLowerCase(java.util.Locale.UK).startsWith(want)) {
                return e.getKey();
            }
        }
        java.util.LinkedHashMap<String, String> names = timetable.tiplocs();
        for (java.util.Map.Entry<String, String> e : names.entrySet()) {
            if (e.getValue().trim().toLowerCase(java.util.Locale.UK).equals(want)) return e.getKey();
        }
        for (java.util.Map.Entry<String, String> e : names.entrySet()) {
            String d = e.getValue().trim().toLowerCase(java.util.Locale.UK);
            if (d.startsWith(want + " ") || d.contains(want)) {
                android.util.Log.d("BoardDbg", "loose tiploc " + stationName + " -> "
                        + e.getKey() + " (" + e.getValue() + ")");
                return e.getKey();
            }
        }
        android.util.Log.d("BoardDbg", "no tiploc for " + stationName);
        return null;
    }

    /** The board itself: one implementation, windowed, with drawn rows. */
    // board state, so the dialog is built once and then only repainted
    private String boardTiploc = "";
    private String boardName = "";
    private java.util.LinkedHashMap<String, String> boardNames;
    private java.util.ArrayList<Timetable.Service> boardAll = new java.util.ArrayList<>();
    private final java.util.ArrayList<Timetable.Service> boardRows = new java.util.ArrayList<>();
    private final java.util.ArrayList<Integer> boardRowTimes = new java.util.ArrayList<>();
    private android.widget.BaseAdapter boardAdapter;
    private android.widget.TextView boardRange;

    /**
     * Open the departure board.
     *
     * The dialog is created once. Pressing the hour buttons recalculates the window and
     * repaints the existing list, rather than building another dialog - the earlier
     * version stacked dialogs, which is why Close appeared to undo a step.
     */
    private void showBoard(final String tiploc, final String name, final boolean wide) {
        prefs.edit().putString("lastBoardTiploc", tiploc)
                .putString("lastBoardName", name == null ? "" : name).apply();

        boardTiploc = tiploc;
        boardName = name == null ? "" : name;
        boardNames = timetable.tiplocs();
        boardAll = timetable.at(tiploc);

        if (boardDialog != null && boardDialog.isShowing()
                && tiploc.equals(boardLastShown)) {
            refreshBoard();                 // same station: just repaint
            return;
        }
        boardLastShown = tiploc;

        boardAdapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return boardRows.size(); }
            @Override public Object getItem(int i) { return boardRows.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public android.view.View getView(int i, android.view.View cv,
                                                        android.view.ViewGroup parent) {
                return boardRow(i);
            }
        };

        android.widget.ListView list = new android.widget.ListView(this);
        list.setDivider(null);
        list.setAdapter(boardAdapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            if (pos >= 0 && pos < boardRows.size()) {
                showService(boardRows.get(pos), boardNames);
            }
        });
        startLiveOverlay(list);
        startVstpOverlay();

        float dp = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding((int) (8 * dp), (int) (8 * dp), (int) (8 * dp), (int) (8 * dp));

        boardRange = new android.widget.TextView(this);
        boardRange.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        boardRange.setTextColor(0xFF9AA1A8);
        boardRange.setPadding((int) (12 * dp), 0, 0, (int) (4 * dp));
        box.addView(boardRange);

        android.widget.Button minus = new android.widget.Button(this);
        minus.setText("\u2212  1 hour");
        minus.setOnClickListener(v -> {
            // Reach an hour further BACK in time: both buttons widen the window, one
            // towards earlier departures and one towards later, rather than one undoing
            // the other.
            boardStartMin -= 60;
            if (boardStartMin < -24 * 60) boardStartMin = -24 * 60;
            refreshBoard();
        });
        box.addView(minus);

        box.addView(list, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1100));

        android.widget.Button plus = new android.widget.Button(this);
        plus.setText("+  1 hour");
        plus.setOnClickListener(v -> {
            boardEndMin += 60;
            refreshBoard();
        });
        box.addView(plus);

        boardDialog = new android.app.AlertDialog.Builder(this)
                .setTitle(boardName.isEmpty() ? tiploc : boardName)
                .setView(box)
                .setNeutralButton("Change station", (d, w) -> showBoardPicker())
                .setNegativeButton("Close", null)
                .create();
        boardDialog.show();
        refreshBoard();
    }

    private String boardLastShown = "";

    /** Recompute the window and repaint the existing dialog. */
    /** VSTP is the operative plan, Darwin the current one, CIF the working timetable. */
    private static int rank(String source) {
        if ("V".equals(source)) return 3;
        if ("D".equals(source)) return 2;
        return 1;
    }

    private void refreshBoard() {
        int now = nowMinutes();
        int from = now + boardStartMin;
        int to = now + boardEndMin;

        java.util.HashMap<String, java.util.ArrayList<Integer>> seen = new java.util.HashMap<>();
        java.util.ArrayList<Timetable.Service> shown = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> mins = new java.util.ArrayList<>();

        for (Timetable.Service s : boardAll) {
            Timetable.Call here = null;
            for (Timetable.Call c : s.calls) {
                if (c.tiploc.equalsIgnoreCase(boardTiploc)) { here = c; break; }
            }
            if (here == null || here.pass) continue;
            String tm = Timetable.timeAt(here, true);
            if (tm.isEmpty()) continue;
            int m = minutesOf(tm);
            if (m < 0 || !inWindow(m, from, to)) continue;

            java.util.ArrayList<Integer> already = seen.get(s.headcode);
            if (already == null) {
                already = new java.util.ArrayList<>();
                seen.put(s.headcode, already);
            }
            int clash = -1;
            for (Integer idx : already) {
                if (Math.abs(mins.get(idx) - m) <= 3) { clash = idx; break; }
            }
            if (clash >= 0) {
                // Same train from both feeds. Darwin knows the operator, the public times
                // and which points are passes, so it wins; the working timetable copy is
                // only useful when Darwin has nothing for that train.
                if (rank(s.source) > rank(shown.get(clash).source)) {
                    android.util.Log.d("BoardDbg", "preferring Darwin for " + s.headcode
                            + " " + m + " over uid=" + shown.get(clash).uid);
                    shown.set(clash, s);
                    mins.set(clash, m);
                } else {
                    android.util.Log.d("BoardDbg", "duplicate dropped " + s.headcode + " " + m
                            + " uid=" + s.uid + " src=" + s.source);
                }
                continue;
            }
            already.add(shown.size());
            shown.add(s);
            mins.add(m);
        }

        Integer[] order = new Integer[shown.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> Integer.compare(mins.get(a), mins.get(b)));

        boardRows.clear();
        boardRowTimes.clear();
        for (Integer i : order) {
            boardRows.add(shown.get(i));
            boardRowTimes.add(mins.get(i));
        }

        if (boardRange != null) {
            boardRange.setText(formatHHMM(from) + "  \u2013  " + formatHHMM(to)
                    + "   (" + boardRows.size() + ")");
        }
        if (boardAdapter != null) boardAdapter.notifyDataSetChanged();

        android.util.Log.d("BoardDbg", "board " + boardTiploc + " now=" + (now / 60) + ":"
                + String.format(java.util.Locale.UK, "%02d", now % 60)
                + " services=" + boardAll.size() + " inWindow=" + boardRows.size()
                + " from=" + formatHHMM(from) + " to=" + formatHHMM(to));
    }

    /** One row of the board, drawn rather than inflated from a layout. */
    private android.view.View boardRow(int i) {
        float dp = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setPadding((int) (16 * dp), (int) (12 * dp), (int) (16 * dp), (int) (12 * dp));
        row.setBackgroundColor(i % 2 == 0 ? 0xFF1A1E22 : 0xFF14171A);

        android.widget.TextView time = new android.widget.TextView(this);
        time.setText(formatHHMM(boardRowTimes.get(i)));
        time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f);
        time.setTextColor(0xFFEDEFF2);
        time.setTypeface(android.graphics.Typeface.MONOSPACE);
        time.setWidth((int) (78 * dp));
        row.addView(time);

        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        Timetable.Service s = boardRows.get(i);

        android.widget.TextView dest = new android.widget.TextView(this);
        dest.setText(nameOf(s.destination, boardNames));
        dest.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f);
        dest.setTextColor(0xFFEDEFF2);
        col.addView(dest);

        String line = s.headcode + (s.operator.isEmpty() ? "" : "   " + s.operator);
        if (liveCancelled.contains(s.headcode)) {
            line = line + "   CANCELLED";
        } else if (liveStatus.containsKey(s.headcode)) {
            line = line + "   " + liveStatus.get(s.headcode);
        }
        android.widget.TextView sub = new android.widget.TextView(this);
        sub.setText(line);
        sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        boolean bad = liveCancelled.contains(s.headcode)
                || (liveStatus.get(s.headcode) != null
                    && liveStatus.get(s.headcode).contains("late"));
        sub.setTextColor(bad ? 0xFFFFB4A9 : 0xFF9AA1A8);
        col.addView(sub);

        row.addView(col, new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** The full booked schedule of one service. */
    /**
     * The full booked schedule of one service.
     *
     * Drawn rather than printed: a header carrying the headcode, operator and the
     * origin to destination line, then a scrollable list where each call has its time in
     * the same monospace column as the board, its name, and calling points separated from
     * passing points by weight and colour rather than parentheses.
     */
    private void showService(final Timetable.Service s,
                             java.util.LinkedHashMap<String, String> names) {
        float dp = getResources().getDisplayMetrics().density;

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding((int) (8 * dp), (int) (12 * dp), (int) (8 * dp), 0);

        android.widget.LinearLayout header = new android.widget.LinearLayout(this);
        header.setOrientation(android.widget.LinearLayout.VERTICAL);
        header.setPadding((int) (12 * dp), 0, (int) (12 * dp), (int) (10 * dp));

        android.widget.TextView head = new android.widget.TextView(this);
        head.setText(s.headcode + (s.operator.isEmpty() ? "" : "   " + s.operator));
        head.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f);
        head.setTextColor(0xFFEDEFF2);
        header.addView(head);

        android.widget.TextView route = new android.widget.TextView(this);
        String orig = s.calls.isEmpty() ? "" : nameOf(s.calls.get(0).tiploc, names);
        String dest = s.calls.isEmpty() ? ""
                : nameOf(s.calls.get(s.calls.size() - 1).tiploc, names);
        route.setText(orig + "  \u2192  " + dest);
        route.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f);
        route.setTextColor(0xFF9AA1A8);
        route.setPadding(0, (int) (2 * dp), 0, 0);
        header.addView(route);
        box.addView(header);

        final java.util.ArrayList<Timetable.Call> calls = new java.util.ArrayList<>(s.calls);
        android.widget.ListView list = new android.widget.ListView(this);
        list.setDivider(null);
        list.setAdapter(new android.widget.BaseAdapter() {
            @Override public int getCount() { return calls.size(); }
            @Override public Object getItem(int i) { return calls.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public android.view.View getView(int i, android.view.View cv,
                                                        android.view.ViewGroup parent) {
                float d = getResources().getDisplayMetrics().density;
                Timetable.Call c = calls.get(i);
                String tm = Timetable.timeAt(c, true);
                if (tm.isEmpty()) tm = Timetable.timeAt(c, false);

                android.widget.LinearLayout row = new android.widget.LinearLayout(MainActivity.this);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setPadding((int) (16 * d), (int) (10 * d),
                        (int) (16 * d), (int) (10 * d));
                row.setBackgroundColor(i % 2 == 0 ? 0xFF1A1E22 : 0xFF14171A);

                android.widget.TextView time = new android.widget.TextView(MainActivity.this);
                // a passing point has no time of its own; an empty column reads better
                // than a row of dashes
                time.setText(c.pass ? "" : formatHHMM(minutesOf(tm)));
                time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f);
                time.setTypeface(android.graphics.Typeface.MONOSPACE);
                time.setTextColor(c.pass ? 0xFF6E767D : 0xFFEDEFF2);
                time.setWidth((int) (72 * d));
                row.addView(time);

                android.widget.TextView name = new android.widget.TextView(MainActivity.this);
                name.setText(nameOf(c.tiploc, boardNames));
                name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, c.pass ? 13f : 15f);
                name.setTextColor(c.pass ? 0xFF7C848B : 0xFFEDEFF2);
                if (c.pass) name.setTypeface(null, android.graphics.Typeface.ITALIC);
                row.addView(name, new android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                return row;
            }
        });
        box.addView(list, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 1150));

        new android.app.AlertDialog.Builder(this)
                .setTitle("Service " + s.headcode)
                .setView(box)
                .setPositiveButton("Close", null)
                .show();
    }

    /** Station search, styled like the board rather than the stock list. */
    private void showBoardPicker() {
        // Darwin's reference table, not the CIF side table: the Darwin timetable does not
        // write the latter, so the picker had nothing to list.
        // Darwin's reference table names most places, but the working timetable carries
        // locations it does not - yards, depots, signal boxes, Derby R.T.C. - so the list
        // is the union of the reference data and every location in the index.
        final java.util.LinkedHashMap<String, String> names = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, String[]> e : darwinRef().entrySet()) {
            String n = e.getValue()[1];
            names.put(e.getKey(), n == null || n.isEmpty() ? e.getKey() : n);
        }
        names.putAll(timetable.tiplocs());
        int unnamed = 0;
        for (String code : timetable.locations()) {
            if (!names.containsKey(code)) { names.put(code, code); unnamed++; }
        }
        int darwinNames = 0, codeOnly = 0;
        for (java.util.Map.Entry<String, String> e : names.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()
                    || e.getValue().equals(e.getKey())) codeOnly++;
            else darwinNames++;
        }
        android.util.Log.d("BoardDbg", "picker total=" + names.size()
                + " named=" + darwinNames + " codeOnly=" + codeOnly
                + " addedFromIndex=" + unnamed
                + " cifTable=" + timetable.tiplocs().size());
        android.util.Log.d("BoardDbg", "picker entries=" + names.size());
        final java.util.ArrayList<String> codes = new java.util.ArrayList<>(names.keySet());
        codes.sort((a, b) -> {
            String na = names.get(a), nb = names.get(b);
            return (na == null ? a : na).compareToIgnoreCase(nb == null ? b : nb);
        });

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        float dp = getResources().getDisplayMetrics().density;
        box.setPadding((int) (12 * dp), (int) (8 * dp), (int) (12 * dp), 0);

        final android.widget.EditText filter = new android.widget.EditText(this);
        filter.setHint("Station or location");
        filter.setSingleLine(true);
        box.addView(filter);

        final android.widget.ListView list = new android.widget.ListView(this);
        list.setDivider(null);
        final java.util.ArrayList<String> shown = new java.util.ArrayList<>();
        final android.widget.BaseAdapter ad = new android.widget.BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int i) { return shown.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public android.view.View getView(int i, android.view.View cv, android.view.ViewGroup parent) {
                float d = getResources().getDisplayMetrics().density;
                android.widget.LinearLayout row = new android.widget.LinearLayout(MainActivity.this);
                row.setOrientation(android.widget.LinearLayout.VERTICAL);
                row.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
                row.setBackgroundColor(i % 2 == 0 ? 0xFF1A1E22 : 0xFF14171A);
                String code = shown.get(i);
                String nm = names.get(code);
                android.widget.TextView main = new android.widget.TextView(MainActivity.this);
                main.setText(nm == null || nm.isEmpty() ? code : nm);
                main.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f);
                main.setTextColor(0xFFEDEFF2);
                row.addView(main);
                android.widget.TextView sub = new android.widget.TextView(MainActivity.this);
                sub.setText(code);
                sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
                sub.setTextColor(0xFF9AA1A8);
                row.addView(sub);
                return row;
            }
        };
        list.setAdapter(ad);

        Runnable refresh = () -> {
            String q = filter.getText().toString().trim().toLowerCase(java.util.Locale.UK);
            shown.clear();
            for (String code : codes) {
                String nm = names.get(code);
                String row = (nm == null ? code : nm) + " " + code;
                if (!q.isEmpty() && !row.toLowerCase(java.util.Locale.UK).contains(q)) continue;
                shown.add(code);
                if (shown.size() >= 100) break;
            }
            ad.notifyDataSetChanged();
        };
        filter.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) { refresh.run(); }
        });
        refresh.run();
        box.addView(list, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 900));

        final android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("Choose station")
                .setView(box)
                .setNegativeButton("Cancel", null)
                .create();
        list.setOnItemClickListener((p, v, pos2, id) -> {
            dlg.dismiss();
            showBoard(shown.get(pos2), nameOf(shown.get(pos2), names), false);
        });
        dlg.show();
    }


    /**
     * Listen briefly to the movement feed and annotate the board with what it reports.
     *
     * The booked time is never replaced: a departed or delayed train keeps its scheduled
     * departure and gains a status beside it ("4 late", "departed", "cancelled"), which is
     * what a passenger board does and what keeps the timetable readable.
     *
     * TRUST reports a variation as text, so that is used directly rather than comparing
     * timestamps - its timestamps run an hour fast during British Summer Time, and a
     * status string sidesteps that entirely.
     */
    /**
     * Listen for Very Short Term Planning schedules while the board is open.
     *
     * These are the trains created or amended today, which the daily timetable files
     * cannot contain - a 16:13 alteration is not in a file generated at 02:05. Anything
     * heard is stored and the board repainted, so a new working appears without leaving
     * the screen.
     */
    private void startVstpOverlay() {
        final String u = prefs.getString("nrodUser", "").trim();
        final String p = prefs.getString("nrodPass", "");
        if (u.isEmpty() || p.isEmpty()) return;
        if (nrodVstp != null && nrodVstp.isRunning()) return;   // already listening

        nrodVstp = new NrodClient(new NrodClient.Listener() {
            @Override public void onStatus(String msg) {
                android.util.Log.d("VstpDbg", msg);
                if (msg.startsWith("Signed in")) {
                    new android.os.Handler(getMainLooper()).postDelayed(() -> {
                        if (nrodVstp != null) { nrodVstp.close(); nrodVstp = null; }
                        android.util.Log.d("VstpDbg", "window closed");
                    }, 20000L);
                }
            }
            @Override public void onMessage(String dest, String body) {
                int n = VstpFeed.ingest(timetable.vstpFile(), body);
                if (n > 0) {
                    android.util.Log.d("VstpDbg", "ingested " + n);
                    runOnUiThread(() -> {
                        boardAll = timetable.at(boardTiploc);
                        refreshBoard();
                    });
                }
            }
            @Override public void onError(String msg) {
                android.util.Log.d("VstpDbg", "error " + msg);
            }
        });
        nrodVstp.connect(NrodClient.DEFAULT_HOST, NrodClient.DEFAULT_PORT, u, p,
                NrodClient.TOPIC_VSTP);
    }

    private void startLiveOverlay(final android.widget.ListView list) {
        final String u = prefs.getString("nrodUser", "").trim();
        final String p = prefs.getString("nrodPass", "");
        if (u.isEmpty() || p.isEmpty()) return;          // no credentials: timetable only

        liveStatus.clear();
        liveCancelled.clear();
        if (nrod != null) {
            nrod.close();
            nrod = null;
        }
        nrod = new NrodClient(new NrodClient.Listener() {
            @Override public void onStatus(String msg) {
                android.util.Log.d("LiveDbg", msg);
                if (msg.startsWith("Signed in")) {
                    // collect for twenty seconds from the moment the subscription exists,
                    // not from the moment connect() was called
                    new android.os.Handler(getMainLooper()).postDelayed(() -> {
                        if (nrod != null) { nrod.close(); nrod = null; }
                        android.util.Log.d("LiveDbg", "snapshot done statuses="
                                + liveStatus.size() + " cancelled=" + liveCancelled.size());
                        runOnUiThread(() -> { });
                    }, 20000L);
                }
            }
            @Override public void onMessage(String dest, String body) {
                if (ingestLive(body)) {
                    runOnUiThread(() -> {
                        android.widget.BaseAdapter a =
                                (android.widget.BaseAdapter) list.getAdapter();
                        if (a != null) a.notifyDataSetChanged();
                    });
                }
            }
            @Override public void onError(String m) {
                android.util.Log.d("LiveDbg", "error " + m);
            }
        });
        nrod.connect(NrodClient.DEFAULT_HOST, NrodClient.DEFAULT_PORT, u, p,
                NrodClient.TOPIC_MOVEMENTS);


    }

    /** @return true when something changed that the board should redraw for. */
    private boolean ingestLive(String body) {
        if (body == null || body.length() < 2) return false;
        boolean changed = false;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(body);
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject rec = arr.optJSONObject(i);
                if (rec == null) continue;
                org.json.JSONObject h = rec.optJSONObject("header");
                org.json.JSONObject b = rec.optJSONObject("body");
                if (b == null) continue;
                String type = h == null ? "" : h.optString("msg_type", "");
                String head = b.optString("train_id", "").trim();
                if (head.isEmpty()) continue;
                if ("0002".equals(type)) {
                    if (liveCancelled.add(head)) changed = true;
                } else if ("0003".equals(type)) {
                    String v = b.optString("variation_status", "").trim();
                    String type2 = b.optString("event_type", "").trim();
                    String status;
                    if ("DEPARTURE".equals(type2)) status = "departed";
                    else if (v.isEmpty() || "ON TIME".equalsIgnoreCase(v)) status = "on time";
                    else if (v.toUpperCase(java.util.Locale.UK).startsWith("LATE")) status = v.toLowerCase(java.util.Locale.UK);
                    else if (v.toUpperCase(java.util.Locale.UK).startsWith("EARLY")) status = v.toLowerCase(java.util.Locale.UK);
                    else status = v.toLowerCase(java.util.Locale.UK);
                    String prev = liveStatus.put(head, status);
                    if (!status.equals(prev)) changed = true;
                }
            }
        } catch (Exception ignored) {
        }
        return changed;
    }

    private static int nowMinutes() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        return c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE);
    }

    /** "0605H" -> 365. */
    private static int minutesOf(String t) {
        if (t == null) return -1;
        String d = t.replaceAll("[^0-9]", "");
        if (d.length() < 3) return -1;
        if (d.length() == 3) d = "0" + d;
        try {
            return Integer.parseInt(d.substring(0, 2)) * 60 + Integer.parseInt(d.substring(2, 4));
        } catch (Exception e) {
            return -1;
        }
    }

    private static String formatHHMM(int minutes) {
        if (minutes < 0) return "--:--";
        return String.format(java.util.Locale.UK, "%02d:%02d",
                (minutes / 60) % 24, minutes % 60);
    }

    /** Window comparison that survives the wrap past midnight. */
    private static boolean inWindow(int m, int from, int to) {
        int f = ((from % 1440) + 1440) % 1440;
        int tt = ((to % 1440) + 1440) % 1440;
        int mm = ((m % 1440) + 1440) % 1440;
        if (f <= tt) return mm >= f && mm <= tt;
        return mm >= f || mm <= tt;
    }

    private void showLocationSheet(float x, float y) {
        if (data == null) return;
        RailData.Wpt wpt = nearestWpt(x, y, 250f);
        RailFeatures.Feature feat = nearestFeature(x, y, 250f);
        float wd = wpt == null ? Float.MAX_VALUE : (float) Math.hypot(wpt.x - x, wpt.y - y);
        float fd = feat == null ? Float.MAX_VALUE : (float) Math.hypot(feat.x - x, feat.y - y);
        final RailData.Wpt wNear = fd < wd ? null : wpt;
        final RailFeatures.Feature fNear = fd < wd ? feat : null;
        String name = wNear != null ? wNear.name : (fNear != null ? fNear.name : null);
        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        if (name != null) {
            labels.add("Navigate here");
            if (RouteHolder.destination != null) labels.add("Add as via");
            labels.add("Rename \u201c" + name + "\u201d");
            if (fNear != null) labels.add("Move \u201c" + name + "\u201d");
            labels.add("Delete \u201c" + name + "\u201d");
        }
        labels.add("Add a location here");
        labels.add("Close");
        String[] items = labels.toArray(new String[0]);
        new android.app.AlertDialog.Builder(this)
                .setTitle(name != null ? name : "Add a location")
                .setItems(items, (dlg, which) -> {
                    String pick = items[which];
                    if (pick.equals("Close")) return;
                    if (pick.startsWith("Move ")) {
                        if (fNear != null) beginMove(fNear);
                        return;
                    }
                    if (pick.equals("Add as via")) {
                        RailData.Wpt via = wNear;
                        if (via == null && fNear != null) {
                            via = new RailData.Wpt();
                            via.name = fNear.name;
                            via.x = fNear.x;
                            via.y = fNear.y;
                            via.group = "G02";
                            Locator.Pos lp = Locator.locateXY(data, fNear.x, fNear.y);
                            via.line = lp.valid ? lp.line : "";
                            via.dist = lp.valid ? lp.dist : 0f;
                        }
                        if (via != null && RouteHolder.destination != null) {
                            RouteHolder.snapshot();
                            RouteHolder.vias.add(via);
                            buildRoute();
                        }
                        return;
                    }
                    if (pick.equals("Navigate here")) {
                        // a junction only exists as a map feature, so wrap it as a
                        // waypoint before routing to it
                        RailData.Wpt dest = wNear;
                        if (dest == null && fNear != null) {
                            dest = new RailData.Wpt();
                            dest.name = fNear.name;
                            dest.x = fNear.x;
                            dest.y = fNear.y;
                            dest.group = "G02";
                            Locator.Pos lp = Locator.locateXY(data, fNear.x, fNear.y);
                            dest.line = lp.valid ? lp.line : "";
                            dest.dist = lp.valid ? lp.dist : 0f;
                        }
                        if (dest != null) {
                            RouteHolder.snapshot();
                            RouteHolder.destination = dest;
                            RouteHolder.vias.clear();
                            buildRoute();
                            followTrainInHeadingUp();
                        }
                    } else if (pick.startsWith("Rename")) {
                        if (wNear != null) renameLocation(wNear); else renameFeature(fNear);
                    } else if (pick.startsWith("Delete")) {
                        if (wNear != null) deleteLocation(wNear); else deleteFeature(fNear);
                    } else if (pick.equals("Add a location here")) {
                        addLocationAt(x, y);
                    }
                })
                .show();
    }

    /** Group for locations the user adds that are not stations. */
    private static final String ADDED_GROUP = "G99";

    private void addLocationAt(final float x, final float y) {
        final android.widget.EditText box = new android.widget.EditText(this);
        box.setHint("Location name");
        // What the user is adding decides both how it is drawn and whether it counts as
        // a station, so ask. Stations feed the stops and "At ..."; junctions, tunnels and
        // level crossings are map features with their own symbols and never a stop; a
        // plain location is just a name on the map.
        final android.widget.RadioGroup kinds = new android.widget.RadioGroup(this);
        kinds.setOrientation(android.widget.RadioGroup.VERTICAL);
        final String[] kindNames = {"Station", "Junction", "Tunnel", "Level crossing",
                "Town/Village", "Other location"};
        for (int i = 0; i < kindNames.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setId(i + 1);
            rb.setText(kindNames[i]);
            rb.setTextSize(16f);
            kinds.addView(rb);
        }
        kinds.check(kindNames.length);   // default: not a station
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (density * 12f);
        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setPadding(pad, pad / 2, pad, pad / 2);
        col.addView(box);
        android.widget.TextView prompt = new android.widget.TextView(this);
        prompt.setText("What is it?");
        prompt.setTextSize(14f);
        prompt.setPadding(0, pad, 0, 0);
        col.addView(prompt);
        col.addView(kinds);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Add a location")
                .setView(col)
                .setPositiveButton("Add", (dlg, id) -> {
                    String name = box.getText().toString().trim();
                    if (name.isEmpty()) return;
                    // snap to the nearest track so a new location sits on the railway
                    float ax = x, ay = y;
                    RouteGraph gph = RouteHolder.graph;
                    if (gph != null) {
                        RouteGraph.Snap sn = gph.snapToNetwork(x, y);
                        if (sn != null && sn.offTrack <= 400f) {
                            ax = sn.x;
                            ay = sn.y;
                        }
                    }
                    int kind = kinds.getCheckedRadioButtonId();
                    java.util.List<String> edits = locEdits();
                    // 1 station, 2 junction, 3 tunnel, 4 level crossing, 5 town/village,
                    // 6 other location. The railway ones are features, the rest waypoints.
                    char featureType = kind == 2 ? RailFeatures.JUNCTION
                            : kind == 3 ? RailFeatures.TUNNEL
                            : kind == 4 ? RailFeatures.CROSSING
                            : kind == 5 ? RailFeatures.TOWN : 0;
                    if (featureType != 0) {
                        edits.add("FADD\t" + featureType + "\t" + name
                                + "\t" + ax + "\t" + ay);
                    } else {
                        Locator.Pos at = Locator.locateXY(data, ax, ay);
                        edits.add("ADD\t" + (at.valid ? at.line : "") + "\t"
                                + (at.valid ? at.dist : 0f) + "\t" + name
                                + "\t" + ax + "\t" + ay + "\t"
                                + (kind == 1 ? "G01" : ADDED_GROUP));
                    }
                    saveLocEdits(edits);
                    applyLocationEdits();
                    refreshAfterEdit();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void refreshAfterEdit() {
        stationCells = null;
        // Everything below holds direct references to Wpt objects resolved from the old
        // waypoint set. Without clearing them, a location the user has just deleted keeps
        // being announced: the route's resolved stop list, the held pick, and the station
        // we thought we were standing at.
        routeStopsCache = null;
        stickyPick = null;
        stickyAlong = 0f;
        lastPickName = null;
        atStationWpt = null;
        RouteHolder.data = data;
        if (mapView != null) {
            mapView.setData(data);
            if (features != null) mapView.setFeatures(features);
        }
        if (lineView != null) lineView.setData(data);
        if (pos != null && pos.valid) updateHeader();
    }

    private void renameFeature(final RailFeatures.Feature f) {
        final android.widget.EditText box = new android.widget.EditText(this);
        box.setText(f.name);
        box.setSelection(box.getText().length());
        new android.app.AlertDialog.Builder(this)
                .setTitle("Rename location")
                .setView(box)
                .setPositiveButton("Save", (dlg, id) -> {
                    String name = box.getText().toString().trim();
                    if (name.isEmpty()) return;
                    java.util.List<String> edits = locEdits();
                    edits.add("FREN\t" + Math.round(f.x) + "\t" + Math.round(f.y)
                            + "\t" + name);
                    saveLocEdits(edits);
                    f.name = name;
                    applyFeatureEdits();
                    if (mapView != null) mapView.invalidate();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void deleteFeature(final RailFeatures.Feature f) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Delete " + f.name + "?")
                .setMessage("This removes the name from the map permanently.")
                .setPositiveButton("Delete", (dlg, id) -> {
                    java.util.List<String> edits = locEdits();
                    // Drop any FADD for the same spot first: leaving it in makes the
                    // overlay recreate the location immediately after the FDEL, so
                    // deleting a feature the user added looked like it did nothing.
                    for (int i = edits.size() - 1; i >= 0; i--) {
                        String[] p = edits.get(i).split("\t", -1);
                        if (p.length < 5 || !p[0].equals("FADD")) continue;
                        try {
                            float ex = Float.parseFloat(p[3]);
                            float ey = Float.parseFloat(p[4]);
                            if (Math.hypot(ex - f.x, ey - f.y) < 2f) edits.remove(i);
                        } catch (NumberFormatException ignored) {
                            // a malformed line is not ours to delete
                        }
                    }
                    edits.add("FDEL\t" + Math.round(f.x) + "\t" + Math.round(f.y)
                            + "\t" + f.name);
                    saveLocEdits(edits);
                    applyFeatureEdits();
                    // a feature can be a route destination too ("Navigate here" wraps
                    // one as a waypoint), so the route has to let go of it as well
                    RailData.Wpt gone = new RailData.Wpt();
                    gone.name = f.name;
                    gone.x = f.x;
                    gone.y = f.y;
                    dropDeletedFromRoute(gone);
                    if (mapView != null) mapView.invalidate();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showLocationSettings(float x, float y, RailData.Wpt dropped) {
        // whichever named thing is genuinely closest wins: a waypoint and an OSM
        // feature can sit on the same spot, and picking by type rather than distance
        // meant deleting the wrong one
        RailData.Wpt wptCand = nearestWpt(x, y, 250f);
        RailFeatures.Feature featCand = nearestFeature(x, y, 250f);
        float wptD = wptCand == null ? Float.MAX_VALUE
                : (float) Math.hypot(wptCand.x - x, wptCand.y - y);
        float featD = featCand == null ? Float.MAX_VALUE
                : (float) Math.hypot(featCand.x - x, featCand.y - y);
        final RailData.Wpt near = featD < wptD ? null : wptCand;
        final RailFeatures.Feature feat = featD < wptD ? featCand : null;
        String title = near != null ? near.name
                : (feat != null ? feat.name : "No named location here");
        String msg = near != null
                ? near.line + "  " + Fmt.dist(near.dist, pos == null ? 0 : pos.unit, false)
                : (feat != null ? "map feature" : "Nearest named location is over 250 m away.");
        String[] items = {"Rename this location", "Delete this location",
                "Add a new location here", "Close"};
        new android.app.AlertDialog.Builder(this)
                .setTitle(near == null ? title : title + "  -  " + msg)
                .setItems(items, (dlg, which) -> {
                    if (which == 0) {
                        if (near != null) {
                            renameLocation(near);
                        } else if (feat != null) {
                            renameFeature(feat);
                        }
                    } else if (which == 1) {
                        if (near != null) {
                            deleteLocation(near);
                        } else if (feat != null) {
                            deleteFeature(feat);
                        }
                    } else if (which == 2) {
                        addLocationHere(dropped);
                    }
                })
                .show();
    }

    private void renameLocation(final RailData.Wpt w) {
        final android.widget.EditText box = new android.widget.EditText(this);
        box.setText(w.name);
        box.setSelection(box.getText().length());
        new android.app.AlertDialog.Builder(this)
                .setTitle("Rename location")
                .setView(box)
                .setPositiveButton("Save", (dlg, id) -> {
                    String name = box.getText().toString().trim();
                    if (name.isEmpty()) return;
                    java.util.List<String> edits = locEdits();
                    edits.add("REN\t" + w.line + "\t" + w.dist + "\t" + name);
                    saveLocEdits(edits);
                    applyLocationEdits();
                    refreshAfterEdit();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void deleteLocation(final RailData.Wpt w) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Delete " + w.name + "?")
                .setMessage("This removes the name from the map permanently.")
                .setPositiveButton("Delete", (dlg, id) -> {
                    java.util.List<String> edits = locEdits();
                    // drop any ADD for the same spot first: leaving it in means the
                    // overlay recreates the location immediately after the DEL
                    String addTag = "ADD\t" + w.line + "\t" + w.dist + "\t";
                    for (int i = edits.size() - 1; i >= 0; i--) {
                        if (edits.get(i).startsWith(addTag)) edits.remove(i);
                    }
                    edits.add("DEL\t" + w.line + "\t" + w.dist);
                    saveLocEdits(edits);
                    applyLocationEdits();
                    dropDeletedFromRoute(w);
                    refreshAfterEdit();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addLocationHere(final RailData.Wpt at) {
        final android.widget.EditText box = new android.widget.EditText(this);
        box.setHint("Location name");
        new android.app.AlertDialog.Builder(this)
                .setTitle("Add a location")
                .setView(box)
                .setPositiveButton("Add", (dlg, id) -> {
                    String name = box.getText().toString().trim();
                    if (name.isEmpty()) return;
                    java.util.List<String> edits = locEdits();
                    edits.add("ADD\t" + at.line + "\t" + at.dist + "\t" + name
                            + "\t" + at.x + "\t" + at.y + "\t" + at.group);
                    saveLocEdits(edits);
                    applyLocationEdits();
                    refreshAfterEdit();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Nearest named OSM feature (junction, crossing, signal box) or null. */
    private RailFeatures.Feature nearestFeature(float x, float y, float maxDist) {
        if (features == null || !features.loaded) return null;
        RailFeatures.Feature best = null;
        float bestD = maxDist;
        for (RailFeatures.Feature f : features.items) {
            if (f.name.isEmpty()) continue;
            float d = (float) Math.hypot(f.x - x, f.y - y);
            if (d < bestD) { bestD = d; best = f; }
        }
        return best;
    }

    private static String featureKey(RailFeatures.Feature f) {
        return Math.round(f.x) + "|" + Math.round(f.y);
    }

    /** Apply FREN / FDEL records to the loaded feature list. */
    private void applyFeatureEdits() {
        if (features == null || !features.loaded) return;
        java.util.HashSet<String> gone = new java.util.HashSet<>();
        java.util.HashSet<String> featNames = new java.util.HashSet<>();
        java.util.HashMap<String, String> renamed = new java.util.HashMap<>();
        for (String ln : locEdits()) {
            String[] p = ln.split("\t", -1);
            if (p.length >= 4 && p[0].equals("FDEL")) {
                // Delete the one that was tapped, by where it is. The record carries the
                // name too, so the file can be read, and matching on that deleted every
                // feature of the same name - two junctions sharing a name are two places.
                try {
                    Float.parseFloat(p[1]);
                    Float.parseFloat(p[2]);
                    gone.add(p[1] + "|" + p[2]);
                } catch (NumberFormatException e) {
                    // a record written before coordinates were stored: the name is all
                    // there is, and only such old records may fall back to it
                    if (!p[1].isEmpty()) featNames.add(p[1]);
                }
            }
            else if (p.length >= 4 && p[0].equals("FREN")) renamed.put(p[1] + "|" + p[2], p[3]);
        }
        if (gone.isEmpty() && renamed.isEmpty()) return;
        int byPosition = 0, byName = 0;
        for (int i = features.items.size() - 1; i >= 0; i--) {
            RailFeatures.Feature f = features.items.get(i);
            String k = featureKey(f);
            if (gone.contains(k)) {
                features.items.remove(i);
                byPosition++;
                continue;
            }
            if (featNames.contains(f.name)) {
                // reachable only from a record too old to carry coordinates
                features.items.remove(i);
                byName++;
                continue;
            }
            String nn = renamed.get(k);
            if (nn != null) f.name = nn;
        }
        android.util.Log.d("LocEdit", "FDEL removed " + byPosition + " by position, "
                + byName + " by name (old records only)");
        // lookups read the spatial index rather than the list, so it has to be rebuilt or
        // a deleted junction keeps turning up in the approach badges
        features.reindex();
        // an armed tunnel may be the one that has just gone
        armedTunnel = null;
    }

    /** Long-press: snap to the nearest track, show where that is, then ask what to do. */
    private void onMapLongPress(float x, float y) {
        final RouteGraph g = RouteHolder.graph;
        if (data == null || g == null) return;
        hideSearch();

        final RouteGraph.Snap snapped = g.snapToNetwork(x, y);
        if (snapped == null || snapped.offTrack > 400f) {
            android.widget.Toast.makeText(this, "No track near that point",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        final Locator.Pos where = Locator.locateXY(data, snapped.x, snapped.y);
        String desc = where.valid
                ? where.line + "  " + Fmt.dist(where.dist, where.unit, false)
                : snapped.line;
        String near = nearestStationName(snapped.x, snapped.y, 600f);
        if (near != null) desc += "\nnear " + near;
        if (snapped.offTrack > 30f) desc += "\n(" + Math.round(snapped.offTrack) + " m from the track)";

        final RailData.Wpt w = new RailData.Wpt();
        w.x = snapped.x;
        w.y = snapped.y;
        w.group = "G01";
        w.line = where.valid ? where.line : snapped.line;
        w.dist = where.valid ? where.dist : 0f;
        w.name = near != null ? "near " + near
                : (w.line.isEmpty() ? "Dropped pin" : w.line + " point");

        java.util.ArrayList<RailData.Wpt> preview = new java.util.ArrayList<>();
        preview.add(w);
        mapView.setCandidates(preview, false);
        mapView.centreOn(snapped.x, snapped.y, mapView.getMetresPerPixel());

        final String[] actions = {"Navigate here", "Add as via", "Cancel"};
        new android.app.AlertDialog.Builder(this)
                .setTitle(desc)
                .setItems(actions, (dlg, which) -> {
                    if (which == 0) {
                        mapView.clearCandidates();
                        searchMode = 0;
                        RouteHolder.snapshot();
                        RouteHolder.destination = w;
                        RouteHolder.vias.clear();
                        buildRoute();
                        followTrainInHeadingUp();
                    } else if (which == 1) {
                        mapView.clearCandidates();
                        searchMode = 0;
                        if (RouteHolder.destination == null) {
                            android.widget.Toast.makeText(this, "Set a destination first",
                                    android.widget.Toast.LENGTH_SHORT).show();
                            return;
                        }
                        RouteHolder.snapshot();
                        RouteHolder.vias.add(w);
                        buildRoute();
                    } else {
                        mapView.clearCandidates();
                    }
                })
                .setOnDismissListener(d -> mapView.clearCandidates())
                .show();
    }

    private String nearestStationName(float x, float y, float radius) {
        String best = null;
        float bestD = radius * radius;
        for (RailData.Wpt o : data.wpts) {
            if (!"G01".equals(o.group)) continue;
            float dx = o.x - x, dy = o.y - y;
            float d = dx * dx + dy * dy;
            if (d < bestD) { bestD = d; best = o.name; }
        }
        return best;
    }

    // A route that is no longer where the train is has to be replanned, the way a car
    // sat nav does. The stops are left alone: a diversion only changes the announcements
    // if the pattern itself changes, which is decided in announcePatternChange().
    private long lastOffRouteCheckMs;
    private long lastRecalcMs;
    private int offRouteHits;
    private long lastOffRouteLogMs;
    private static final float OFF_ROUTE_M = 220f;
    private static final long RECALC_MIN_GAP_MS = 45000L;

    private void checkOffRoute() {
        if (RouteHolder.route == null || RouteHolder.destination == null) {
            offRouteHits = 0;
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastOffRouteCheckMs < 2000L) return;
        lastOffRouteCheckMs = now;
        if (data == null || !RouteHolder.hasPos) return;
        float x, y;
        if (RouteHolder.simulating) {
            x = RouteHolder.simX;
            y = RouteHolder.simY;
        } else {
            double[] xy = Projection.toGrid(data.projection, RouteHolder.lastLon,
                    RouteHolder.lastLat);
            if (xy == null) return;
            x = (float) xy[0];
            y = (float) xy[1];
        }
        float away = mapView.distanceToRoute(x, y);
        if (now - lastOffRouteLogMs > 10000L) {
            lastOffRouteLogMs = now;
            android.util.Log.d("RouteDbg", "route check: " + Math.round(away)
                    + " m from the line, hits=" + offRouteHits);
        }
        if (away < 0f || away < OFF_ROUTE_M) {
            offRouteHits = 0;
            return;
        }
        // Two minutes of fixes have to agree: a single stray one is not a diversion.
        if (++offRouteHits < 3) return;
        offRouteHits = 0;
        if (now - lastRecalcMs < RECALC_MIN_GAP_MS) return;
        lastRecalcMs = now;
        android.util.Log.d("RouteDbg", "off route by " + Math.round(away)
                + " m: recalculating from the train, " + RouteHolder.vias.size() + " via(s)");
        showMessage("Recalculating route");
        buildRoute();
    }

    /** List the via points on the live route and let the user drop any of them. */
    private void editRoute() {
        final java.util.ArrayList<RailData.Wpt> vias = RouteHolder.vias;
        String destLabel = RouteHolder.destination == null ? "destination"
                : RouteHolder.destination.name;

        float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * dp);

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        android.widget.TextView head = new android.widget.TextView(this);
        head.setText(vias.isEmpty()
                ? "Destination: " + destLabel + "\n\nNo via points on this route yet."
                : "Destination: " + destLabel);
        box.addView(head);

        final java.util.ArrayList<android.widget.CheckBox> boxes = new java.util.ArrayList<>();
        for (int i = 0; i < vias.size(); i++) {
            android.widget.CheckBox cb = new android.widget.CheckBox(this);
            cb.setText("Via " + (i + 1) + ": " + vias.get(i).name);
            cb.setPadding(0, (int) (8 * dp), 0, 0);
            boxes.add(cb);
            box.addView(cb);
        }

        new android.app.AlertDialog.Builder(this)
                .setTitle("Edit route")
                .setView(box)
                .setPositiveButton(vias.isEmpty() ? "Close" : "Remove selected", (d, w) -> {
                    RouteHolder.snapshot();
                    int removed = 0;
                    for (int i = boxes.size() - 1; i >= 0; i--) {
                        if (boxes.get(i).isChecked()) {
                            vias.remove(i);
                            removed++;
                        }
                    }
                    if (removed > 0) {
                        android.widget.Toast.makeText(this,
                                removed + (removed == 1 ? " via removed" : " vias removed"),
                                android.widget.Toast.LENGTH_SHORT).show();
                        buildRoute();
                    }
                })
                .setNeutralButton("Add via...", (d, w) -> {
                    searchMode = 1;
                    showSearch();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** The blue line was dragged: force the route through the point it was dropped on. */
    private void onRouteDragged(float startX, float startY, float endX, float endY) {
        final RouteGraph g = RouteHolder.graph;
        final RouteGraph.Route r = RouteHolder.route;
        if (g == null || r == null || data == null) return;

        // where on the route was it grabbed, and which line was that?
        float d = 0f;
        float best = Float.MAX_VALUE;
        String dragLine = "";
        for (int i = 0; i < r.nodes.length; i++) {
            float dx = g.nodeX(r.nodes[i]) - startX;
            float dy = g.nodeY(r.nodes[i]) - startY;
            float dd = dx * dx + dy * dy;
            if (dd < best) { best = dd; d = r.cum[i]; dragLine = r.lines[i]; }
        }

        // stay on the line being dragged: a nudge should not hop onto a neighbouring route
        RouteGraph.Snap snapped = g.snapToNetworkOnLine(endX, endY, dragLine);
        if (snapped == null || snapped.offTrack > 400f) {
            android.widget.Toast.makeText(this, "No track near there",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        int insertAt = RouteHolder.vias.size();
        for (int k = 1; k <= RouteHolder.vias.size() && k < r.stopCum.length; k++) {
            if (d <= r.stopCum[k]) { insertAt = k - 1; break; }
        }

        Locator.Pos where = Locator.locateXY(data, snapped.x, snapped.y);
        String near = nearestStationName(snapped.x, snapped.y, 600f);
        RailData.Wpt w = new RailData.Wpt();
        w.x = snapped.x;
        w.y = snapped.y;
        w.group = "G01";
        w.line = where.valid ? where.line : snapped.line;
        w.dist = where.valid ? where.dist : 0f;
        w.name = near != null ? "near " + near
                : (w.line.isEmpty() ? "Route point" : w.line + " point");

        android.util.Log.i("Route", "drag d=" + Math.round(d) + " grabbedLine=" + dragLine
                + " snapped=(" + Math.round(snapped.x) + "," + Math.round(snapped.y) + ") line="
                + snapped.line + " off=" + Math.round(snapped.offTrack)
                + " insertAt=" + insertAt + " vias=" + RouteHolder.vias.size());
        RouteHolder.vias.add(insertAt, w);
        android.widget.Toast.makeText(this, "Route now via " + w.name,
                android.widget.Toast.LENGTH_SHORT).show();
        buildRoute();
    }

    /** The stop being headed for when the shunt happens. */
    private RailData.Wpt stopAfter(RouteGraph.Route r, int nodeIndex,
                                   java.util.List<RailData.Wpt> chain) {
        float at = r.cum[nodeIndex];
        for (int k = 1; k <= chain.size() && k < r.stopCum.length; k++) {
            if (r.stopCum[k] >= at) return chain.get(k - 1);
        }
        return chain.get(chain.size() - 1);
    }

    /** Human description of where a change of ends would happen. */
    private String reversalPlace(RouteGraph g, RouteGraph.Route r, int idx) {
        if (idx < 0 || idx >= r.nodes.length) return "on the route";
        float x = g.nodeX(r.nodes[idx]), y = g.nodeY(r.nodes[idx]);
        Locator.Pos p = Locator.locateXY(data, x, y);
        String near = nearestStationName(x, y, 800f);
        String chainage = p.valid ? p.line + " " + Fmt.dist(p.dist, p.unit, false) : "";
        if (near != null && !chainage.isEmpty()) return "near " + near + " (" + chainage + ")";
        if (near != null) return "near " + near;
        return chainage.isEmpty() ? "on the route" : "at " + chainage;
    }

    /** Direct route needs a change of ends: ask, with the numbers, instead of guessing. */
    private void askAllowReversal(RailData.Wpt stop, String place, float revX, float revY,
                                  RouteGraph.Route strict, RouteGraph.Route direct, RailData.Wpt dest) {
        if (isFinishing()) return;
        StringBuilder msg = new StringBuilder();
        msg.append("The direct way to ").append(dest.name)
           .append(" needs a change of ends ").append(place).append(".");
        if (direct != null) {
            msg.append(String.format("%n%nDirect: %.1f mi", direct.total / 1609.344f));
        }
        if (strict != null) {
            msg.append(String.format("%nAvoiding it: %.1f mi", strict.total / 1609.344f));
        }

        new android.app.AlertDialog.Builder(this)
                .setTitle("Change of ends needed")
                .setMessage(msg)
                .setPositiveButton("Use direct route", (d, w) ->
                        askReverseStation(stop, revX, revY, strict, direct, dest))
                .setNegativeButton("Avoid it", (d, w) -> {
                    if (strict != null) {
                        applyRoute(strict, dest);
                    } else {
                        RouteHolder.restore();
                        applyRoute();
                    }
                })
                .show();
    }

    /** The user chose the direct route: ask which station the train will change ends at. */
    private void askReverseStation(RailData.Wpt stop, float revX, float revY,
                                   RouteGraph.Route strict, RouteGraph.Route direct,
                                   RailData.Wpt dest) {
        final java.util.ArrayList<RailData.Wpt> cands = new java.util.ArrayList<>();
        for (float radius : new float[]{1500f, 5000f, 15000f}) {
            cands.clear();
            for (RailData.Wpt o : data.wpts) {
                if (!"G01".equals(o.group)) continue;
                if (Math.hypot(o.x - revX, o.y - revY) <= radius) cands.add(o);
            }
            if (cands.size() >= 3) break;
        }

        if (cands.isEmpty()) {
            android.widget.Toast.makeText(this, "No station near the reversal point",
                    android.widget.Toast.LENGTH_SHORT).show();
            stop.allowReversal = true;
            applyRoute(direct != null ? direct : strict, dest);
            return;
        }

        final float fx = revX, fy = revY;
        cands.sort((a1, b1) -> Float.compare(
                (float) Math.hypot(a1.x - fx, a1.y - fy),
                (float) Math.hypot(b1.x - fx, b1.y - fy)));

        final String[] labels = new String[cands.size()];
        for (int i = 0; i < cands.size(); i++) {
            RailData.Wpt w = cands.get(i);
            float d = (float) Math.hypot(w.x - fx, w.y - fy);
            labels[i] = String.format("%s  -  %.1f mi away  (%s %s)", w.name,
                    d / 1609.344f, w.line,
                    Fmt.dist(w.dist, data.unitFor(w.line), false));
        }

        new android.app.AlertDialog.Builder(this)
                .setTitle("Where will you reverse?")
                .setItems(labels, (d, which) -> {
                    RailData.Wpt rev = cands.get(which);
                    rev.allowReversal = true;
                    int idx = RouteHolder.vias.indexOf(stop);
                    if (idx < 0) idx = RouteHolder.vias.size();
                    RouteHolder.vias.add(idx, rev);
                    android.widget.Toast.makeText(this, "Reversing at " + rev.name,
                            android.widget.Toast.LENGTH_SHORT).show();
                    buildRoute();
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    RouteHolder.restore();
                    applyRoute();
                })
                .show();
    }

    /** Route: current position -> each via in turn -> destination. */
    private void buildRoute() {
        stickyPick = null;
        stickyAlong = 0f;
        lastPickName = null;
        final RailData.Wpt dest = RouteHolder.destination;
        final RouteGraph g = RouteHolder.graph;
        if (dest == null) return;
        if (g == null || data == null) {
            RouteHolder.restore();
            applyRoute();
            showMessage("Route network still loading");
            return;
        }
        if (!RouteHolder.hasPos) {
            RouteHolder.restore();
            applyRoute();
            showMessage("Waiting for a GPS fix");
            return;
        }
        double[] xy = RouteHolder.simulating
                ? new double[]{RouteHolder.simX, RouteHolder.simY}
                : Projection.toGrid(data.projection, RouteHolder.lastLon, RouteHolder.lastLat);
        if (xy == null) {
            RouteHolder.restore();
            applyRoute();
            showMessage("Projection not supported for this dataset");
            return;
        }

        showMessage(RouteHolder.vias.isEmpty()
                ? "Routing to " + dest.name + "..."
                : "Routing via " + RouteHolder.vias.size() + " stop(s) to " + dest.name + "...");

        final int startNode = snapNode(g, (float) xy[0], (float) xy[1]);
        final java.util.ArrayList<RailData.Wpt> chain = new java.util.ArrayList<>(RouteHolder.vias);
        chain.add(dest);

        new Thread(() -> {
            RouteGraph.Route strict = chainRoute(g, chain, startNode, false);
            RouteGraph.Route direct = chainRoute(g, chain, startNode, true);
            android.util.Log.d("RouteDbg", "to " + dest.name
                    + " strict=" + (strict == null ? "none" : Math.round(strict.total / 1609.344f) + " mi")
                    + " direct=" + (direct == null ? "none" : Math.round(direct.total / 1609.344f) + " mi"));
            runOnUiThread(() -> chooseRoute(g, chain, strict, direct, dest));
        }, "map-router").start();
    }

    /** Build the whole chain, optionally allowing changes of ends. */
    private RouteGraph.Route chainRoute(RouteGraph g, java.util.ArrayList<RailData.Wpt> chain,
                                        int startNode, boolean allowReversal) {
        RouteGraph.Route acc = null;
        java.util.ArrayList<Float> marks = new java.util.ArrayList<>();
        int from = startNode;
        RailData.Wpt prev = null;
        for (RailData.Wpt w : chain) {
            boolean permissive = allowReversal
                    || (prev != null && prev.allowReversal) || w.allowReversal;
            // A station recorded twice - once each side of a buffer stop - must be
            // reached from whichever side the network can actually get to. Trying each
            // candidate node and keeping the shortest leg stops Ormskirk being routed
            // from the far side via Preston.
            int to = snapNode(g, w.x, w.y);
            RouteGraph.Route leg = permissive
                    ? g.routeAllowReversal(from, to) : g.route(from, to);
            int tried = 0;
            for (int cand : g.nodesNear(w.x, w.y, 60f)) {
                if (cand == to) continue;
                if (++tried > 6) break;          // a handful of candidates is plenty
                RouteGraph.Route tryLeg = permissive
                        ? g.routeAllowReversal(from, cand) : g.route(from, cand);
                if (tryLeg == null) continue;
                if (leg == null || tryLeg.total + 1f < leg.total) {
                    leg = tryLeg;
                    to = cand;
                }
            }
            prev = w;
            if (leg == null) return null;
            acc = acc == null ? leg : g.concat(acc, leg);
            marks.add(acc.total);
            from = to;
        }
        if (acc == null) return null;
        float[] sc = new float[marks.size() + 1];
        sc[0] = 0f;
        for (int i = 0; i < marks.size(); i++) sc[i + 1] = marks.get(i);
        acc.stopCum = sc;
        return acc;
    }

    private int snapNode(RouteGraph g, float x, float y) {
        RouteGraph.Snap s = g.snapToNetwork(x, y);
        return s == null ? g.nearestNode(x, y) : s.node;
    }

    /** Prefer the reversal-free route, but offer the direct one when it is much shorter. */
    private void chooseRoute(RouteGraph g, java.util.ArrayList<RailData.Wpt> chain,
                             RouteGraph.Route strict, RouteGraph.Route direct, RailData.Wpt dest) {
        if (strict == null && direct == null) {
            // Nothing could be planned to the new destination. Leaving the destination
            // changed while the old route stays drawn is the worst of both: the badges and
            // the announcements then come from one route and the destination from another.
            RouteHolder.restore();
            applyRoute();
            showMessage("No route to " + dest.name);
            return;
        }

        int badStrict = strict == null ? -1 : g.firstReversal(strict);
        int badDirect = direct == null ? -1 : g.firstReversal(direct);
        RouteGraph.Route revOn = badStrict >= 0 ? strict : (badDirect >= 0 ? direct : null);
        int revIdx = badStrict >= 0 ? badStrict : badDirect;
        RailData.Wpt culprit = revOn == null ? null : stopAfter(revOn, revIdx, chain);
        String place = revOn == null ? "on the route" : reversalPlace(g, revOn, revIdx);
        float revX = revOn == null ? 0f : g.nodeX(revOn.nodes[revIdx]);
        float revY = revOn == null ? 0f : g.nodeY(revOn.nodes[revIdx]);

        boolean strictUsable = strict != null && badStrict < 0;
        boolean directWorthIt = direct != null && strict != null
                && direct.total < strict.total - Math.max(3000f, strict.total * 0.10f);

        if (culprit != null && culprit.allowReversal) {
            applyRoute(strict != null ? strict : direct, dest);
            return;
        }
        // only ask when the direct route is actually worth it; if both need a change
        // of ends there is nothing to choose, so take the shorter and mark it
        if (culprit != null && directWorthIt && !strictUsable) {
            askAllowReversal(culprit, place, revX, revY, strict, direct, dest);
            return;
        }
        RouteGraph.Route chosen = strictUsable ? strict : (direct != null ? direct : strict);
        if (chosen != null && culprit != null) chosen.requiresReversal = true;
        applyRoute(chosen, dest);
    }

    private void applyRoute(RouteGraph.Route r, RailData.Wpt dest) {
        if (r != null) {
            StringBuilder seq = new StringBuilder();
            String last = null;
            for (String ln : r.lines) {
                if (ln == null || ln.equals(last)) continue;
                if (seq.length() > 0) seq.append(" > ");
                seq.append(ln);
                last = ln;
            }
            android.util.Log.d("RouteDbg", "applied " + Math.round(r.total / 1609.344f)
                    + " mi to " + dest.name + " via " + seq);
        }
        stickyPick = null;
        stickyAlong = 0f;
        lastPickName = null;
        if (r == null) return;
        r.startName = "my position";
        r.endName = dest.line == null || dest.line.isEmpty()
                ? dest.name : dest.name + " (" + dest.line + ")";
        RouteHolder.route = r;
        routeNeedsRebuild = false;
        // a new route gets a clean pattern: every stop ticked
        skippedStops.clear();
        routeStopsCache = null;
        applyRoute();
        // pendingSimMph is -1 when no run is waiting; 0 is a legitimate starting speed
        // now that the lever provides the power
        if (pendingSimMph >= 0f) {
            simMph = pendingSimMph;
            pendingSimMph = -1f;
            startRouteSimulation();
        }
    }
    @Override
    public void onBackPressed() {
        if (searchBar != null && searchBar.getVisibility() == View.VISIBLE) {
            hideSearch();
            return;
        }
        super.onBackPressed();
    }

    private void loadData() {
        final String file = dataset;
        showMessage("Loading " + file + " ...");
        new Thread(() -> {
            try {
                final RailData d = RailData.load(MainActivity.this, file);
                final java.util.ArrayList<JunctionIndex.Junction> j =
                        JunctionIndex.load(MainActivity.this, d);
                runOnUiThread(() -> {
                    data = d;
                    RouteHolder.data = d;
                    lineView.setData(d);
                    mapView.setData(d);
                    updateHeader();
                    if (lastFix != null) onLocationChanged(lastFix);
                    new Thread(() -> {
                        String feat = "linedata_gb.txt".equals(file) ? "features_gb.txt" : null;
                        if (feat != null) {
                            // town/village names and the junction TIPLOCs that OSM does
                            // not map ship as their own files, GB only
                            final RailFeatures rf = RailFeatures.loadAll(getAssets(),
                                    d.projection, feat, "places_gb.txt",
                                    "tiploc_junctions_gb.txt");
                            final LineSpeeds ls = LineSpeeds.load(getAssets(), "speeds_gb.txt");
                            final MaxSpeeds ms = MaxSpeeds.load(getAssets(), "maxspeed_gb.txt");
                            runOnUiThread(() -> {
                                features = rf;
                                applyLocationEdits();
                                applyOsmJunctionNames();
                                speeds = ls;
                                maxSpeeds = ms;
                                mapView.setFeatures(rf);
                                lineView.setSpeeds(ls);
                                lineView.setMaxSpeeds(ms);
                                lineView.setRuns(SpeedRuns.load(getAssets(), "lineruns_gb.txt"));
                                recomputeLineSpeed();
                                updateSpeedOverlay();
                            });
                        }
                        final RouteGraph g = RouteGraph.build(d);
                        RouteHolder.graph = g;
                        runOnUiThread(() -> {
                            // A route is a list of node numbers in the graph that made it.
                            // Rebuilding the graph - which happens whenever the activity is
                            // recreated, so on coming back from another app - leaves those
                            // numbers pointing at different places, and drawing the old
                            // route against the new graph is what threw lines across the
                            // map and out to sea. Throw it away and plan it again.
                            if (RouteHolder.route != null) {
                                android.util.Log.d("RouteDbg",
                                        "graph rebuilt: discarding the route drawn against the old one");
                                RouteHolder.route = null;
                                routeNeedsRebuild = true;
                                applyRoute();
                                if (RouteHolder.hasPos) buildRoute();
                            }
                        });
                    }, "graph-builder").start();
                });
            } catch (Exception e) {
                runOnUiThread(() -> showMessage("Failed to load " + file + ": " + e));
            }
        }, "dataset-loader").start();

        // The data may have been replaced since the last run: everything derived from it is
        // discarded before anything reads it, so no part of the app can be using an older
        // copy of a name than another.
        new Thread(() -> {
            String changed = Dataset.check(this, prefs);
            if (changed != null) runOnUiThread(() -> showMessage(changed));
        }, "dataset-check").start();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        pendingTool = intent == null ? null : intent.getStringExtra("open");
    }

    protected void onResume() {
        super.onResume();
        if (pendingTool != null) {
            final String what = pendingTool;
            pendingTool = null;
            getIntent().removeExtra("open");
            getWindow().getDecorView().postDelayed(() -> openTool(what), 700L);
        }
        // Coming back from the notification, or from the launcher: if a recording is
        // still live, make sure the service behind it is too, and show its state.
        if (rec.isRecording()) {
            sendRec(RecordingService.ACTION_START);   // make sure the service is still up
            syncGpxButtons();
            askForBackgroundLocation();
        } else if (pendingStopId == null && rec.hasFinishedFile()) {
            // Stopped from the notification, which has no dialog: the service wrote the file
            // under the names it worked out, and nobody filed it. File it now rather than
            // leave it in app storage to be lost.
            android.util.Log.d("GpxUi", "filing a recording stopped from the notification: "
                    + rec.finishedName());
            fileFinishedRecording();
        }
        String ds = prefs.getString("dataset", "linedata_gb.txt");
        if (!ds.equals(dataset)) {
            dataset = ds;
            data = null;
            loadData();
        }
        applyOptions();
        // A low-memory trim may have shrunk the tile cache; the screen being in front
        // again means it may have its share back.
        if (mapView != null) mapView.restoreTileMemory();
        if (RouteHolder.route != null) applyRoute();
        startLocation();
    }

    /**
     * Ask for background location once, the first time a recording starts.
     *
     * <p>Android 14+ will not let a location foreground service start from the background -
     * which is exactly what the watchdog does after a kill - unless the app may access
     * location in the background. Asking at the moment recording begins is the only point
     * where the request makes sense to the person answering it.
     */
    private void askForBackgroundLocation() {
        if (android.os.Build.VERSION.SDK_INT < 29) return;
        if (checkSelfPermission("android.permission.ACCESS_BACKGROUND_LOCATION")
                == android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        if (prefs.getBoolean("askedBgLocation", false)) return;
        prefs.edit().putBoolean("askedBgLocation", true).apply();
        new android.app.AlertDialog.Builder(this)
                .setTitle("Keep recording if the app is killed")
                .setMessage("Android only lets the recording restart itself in the background"
                        + " if Railway Toolkit can use your location all the time.\n\n"
                        + "Choose \"Allow all the time\" on the next screen - otherwise a"
                        + " recording that is killed stays stopped until you notice.")
                .setPositiveButton("Open settings", (d, w) -> {
                    try {
                        startActivity(new android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    /** Draw the planned route and put the map in front of it. */
    private void applyRoute() {
        // Up is falling mileage, down is rising: the route should keep to roads in the
        // direction it is going rather than the first track that happens to fit.
        // Which side of the railway to draw the route on. Mileage direction was standing in
        // for the railway's Up and Down, and on the North Staffordshire line they disagree:
        // Crewe to Derby is the Up direction there, and the route was being drawn on the Down
        // roads. The road the train is actually on settles it - and on four tracks it also
        // says which of the pair, so the highlight stays on the third line across.
        int classPref = TrackDetail.classNamed(roadNow);
        int dirPref = TrackDetail.directionOfClass(classPref);
        if (dirPref == 0) dirPref = lastIncreasing ? 2 : 1;
        mapView.setRoute(RouteHolder.graph, RouteHolder.route, dirPref, classPref);
        if (RouteHolder.route != null && !mapMode) {
            mapMode = true;
            prefs.edit().putBoolean("mapMode", true).apply();
            invalidateOptionsMenu();
            applyOptions();
        }
        updateHeader();
        updateTitle();
        invalidateOptionsMenu();
    }

    /**
     * The system asking for memory back before it starts killing.
     *
     * <p>It asks in increasing severity; answering means the process survives. Overnight the
     * phone is in a pocket with the screen off, so the imagery is worth nothing and its
     * pixels - the largest single user of memory in the app - are given up entirely.
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (mapView == null) return;
        boolean aggressive = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND;
        mapView.trimMemory(aggressive);
        android.util.Log.d("MemDbg", "onTrimMemory " + level
                + (aggressive ? " (cleared imagery)" : " (trimmed)"));
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (mapView != null) mapView.trimMemory(true);
        android.util.Log.d("MemDbg", "onLowMemory: imagery cleared");
    }

    @Override
    protected void onPause() {
        super.onPause();
        // stop the interpolation frame loop: nothing needs drawing off screen
        cancelFrame();
        // and the simulated whine has no business playing over whatever comes next
        if (engineSound != null) engineSound.stop();
        // Off screen with the recording running in the service, the imagery is dead weight:
        // free it so the low-memory killer has no reason to take the process overnight.
        if (mapView != null) mapView.trimMemory(true);
        android.util.Log.d("MemDbg", "onPause: imagery cleared");
        // The location updates are deliberately left registered. Releasing the receiver on
        // every pause made it re-acquire from cold on return - five to twenty seconds of
        // apparent "no GPS" in open air, where a tracker that keeps its listener never sees
        // a gap. They are released in onDestroy, when the screen really is going away.
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        if (lm != null) {
            try {
                lm.removeUpdates(this);
                lm.removeUpdates(networkListener);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * A quick fix from the network to start with, then GPS for the rest of the session.
     *
     * <p>Waiting for a first GPS fix can take a minute or more, and until then the map has
     * nothing to centre on. So at the start of a session the network is asked for a fix - it
     * answers in a second or two, though only to a few hundred metres - and it is used for
     * the very first position only. As soon as a GPS fix arrives the network updates are
     * removed, and they stay removed for the rest of the session: a network fix that is
     * hundreds of metres out is fine to centre a map with and no good at all for deciding
     * which line we are on.
     */
    private void startLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
            return;
        }
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);

        if (!haveGpsFix && !networkUsedForSession) {
            networkUsedForSession = true;
            try {
                // a last-known network position is usually already there, and costs nothing
                Location last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (last != null && lastFix == null) {
                    android.util.Log.d("LocDbg", "seeded from network: "
                            + Math.round(last.getAccuracy()) + " m");
                    lastFix = last;
                    onLocationChanged(last);
                }
            } catch (Exception ignored) {
            }
            try {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 0L, 0f, networkListener);
            } catch (Exception ignored) {
            }
        }
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this);
        } catch (Exception ignored) {
        }
    }

    /** Once GPS is answering there is no further need for the network. */
    private void dropNetworkLocation() {
        if (lm == null || networkDropped) return;
        networkDropped = true;
        try {
            lm.removeUpdates(networkListener);
        } catch (Exception ignored) {
        }
        android.util.Log.d("LocDbg", "GPS in: network updates removed for this session");
    }

    /** The network listener only exists to answer the first fix, then it is taken away. */
    private final LocationListener networkListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (haveGpsFix) return;
            // MainActivity.this, not this: inside the listener the bare call resolves to
            // the listener's own method and recursed until the stack gave out
            MainActivity.this.onLocationChanged(loc);
        }

        @Override public void onStatusChanged(String p, int s, Bundle b) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOC) startLocation();
    }

    @Override
    public void onLocationChanged(Location loc) {
        String provider = loc.getProvider();
        if (LocationManager.NETWORK_PROVIDER.equals(provider)) {
            // a network fix is only ever the first position of a session
            if (haveGpsFix) return;
        } else if (LocationManager.GPS_PROVIDER.equals(provider)) {
            if (!haveGpsFix) {
                haveGpsFix = true;
                dropNetworkLocation();
                fixFilter.reset();      // the network seed is not a position to smooth from
            }
        }
        if (lastFix != null && loc.getTime() < lastFix.getTime()) return;
        lastFix = loc;
        // while simulating, the real fix is only remembered for when the run ends:
        // applying it made the view flick back to the train's true position mid-run
        if (simRunning || RouteHolder.simulating) {
            RouteHolder.hasPos = true;
            RouteHolder.lastLat = loc.getLatitude();
            RouteHolder.lastLon = loc.getLongitude();
            return;
        }
        // not every fix from the chip carries a speed; keeping the last one stops the
        // readout reading as "stopped", which would both zero it and claim we are
        // standing at whatever station happens to be alongside
        // The speed shown is the chip's own Doppler speed, nothing derived. Two kinds of
        // reading are not used: one from a fix more than a few seconds old (a fix replayed
        // after loading data or ending a simulation would put back a minutes-old speed), and
        // one the chip itself rates as poor, where the last good speed is the truer reading.
        // SpeedDbg logs both, so a jump seen on a run can be checked against what came in.
        long fixAgeMs = (android.os.SystemClock.elapsedRealtimeNanos()
                - loc.getElapsedRealtimeNanos()) / 1_000_000L;
        boolean poorSpeed = loc.hasSpeedAccuracy()
                && loc.getSpeedAccuracyMetersPerSecond() > SPEED_ACCURACY_LIMIT_MPS;
        if (loc.hasSpeed() && fixAgeMs < 3000L && !poorSpeed) {
            float was = speedMps;
            speedMps = loc.getSpeed();
            // A speed within twice its own uncertainty is noise, not movement. Indoors the
            // chip reports 1-2 m/s at +/-2 m/s, which read as a few mph and pushed the arrow
            // along the line while the phone sat on a desk.
            if (loc.hasSpeedAccuracy()
                    && speedMps <= 2f * loc.getSpeedAccuracyMetersPerSecond()) {
                speedMps = 0f;
            }
            haveSpeedFix = true;
            if (Math.abs(speedMps - was) > 2.2f) {      // a jump of 5 mph or more in a second
                android.util.Log.d("SpeedDbg", "speed " + Math.round(was * 2.23694f) + " -> "
                        + Math.round(speedMps * 2.23694f) + " mph (raw "
                        + Math.round(loc.getSpeed() * 2.23694f) + " mph +/-"
                        + (loc.hasSpeedAccuracy() ? Math.round(
                                loc.getSpeedAccuracyMetersPerSecond() * 2.23694f) : -1)
                        + ", hAcc " + Math.round(loc.getAccuracy()) + " m)");
            }
        } else if (loc.hasSpeed() && poorSpeed) {
            android.util.Log.d("SpeedDbg", "ignored " + Math.round(loc.getSpeed() * 2.23694f)
                    + " mph +/-" + Math.round(loc.getSpeedAccuracyMetersPerSecond() * 2.23694f));
        }
        if (data == null) {
            RouteHolder.hasPos = true;
            RouteHolder.lastLat = loc.getLatitude();
            RouteHolder.lastLon = loc.getLongitude();
            updateHeader();
            return;
        }
        double[] xy = Projection.toGrid(data.projection, loc.getLongitude(), loc.getLatitude());
        if (xy == null) { updateHeader(); return; }
        // Leave out fixes too poor to trust or that jump impossibly far, and steady the ones
        // that pass before they are matched to the line. Noise would otherwise move the
        // position, the mileage and the recorded points together.
        long nowMs = android.os.SystemClock.elapsedRealtime();
        float hAccM = loc.hasAccuracy() ? loc.getAccuracy() : Float.NaN;
        float[] kept = fixFilter.accept((float) xy[0], (float) xy[1], hAccM, speedMps, nowMs);
        if (kept == null) {
            android.util.Log.d("LocDbg", "fix left out: +/-"
                    + (Float.isNaN(hAccM) ? "?" : Math.round(hAccM)) + " m");
            return;
        }
        RouteHolder.hasPos = true;
        RouteHolder.lastLat = loc.getLatitude();
        RouteHolder.lastLon = loc.getLongitude();
        // A fix with no speed still says where we are, so infer one from the ground
        // covered since the previous fix and "stopped" stays answerable.
        if (!Float.isNaN(prevFixX) && prevFixMs > 0L && nowMs > prevFixMs) {
            float moved = (float) Math.hypot(kept[0] - prevFixX, kept[1] - prevFixY);
            impliedMps = moved * 1000f / (nowMs - prevFixMs);
        }
        rawFixX = kept[0];
        rawFixY = kept[1];
        updatePickPoint(rawFixX, rawFixY);
        updateArrowOffset(rawFixX, rawFixY);
        prevFixX = kept[0];
        prevFixY = kept[1];
        prevFixMs = nowMs;
        lastFixClockMs = nowMs;
        gpsLost = false;
        applyPosition(kept[0], kept[1]);
        if (routeNeedsRebuild && RouteHolder.destination != null
                && RouteHolder.route == null) {
            buildRoute();          // the network was rebuilt under the route
        }
        // re-arm on the next tunnel on this ELR while we still have a real position
        armedTunnel = tunnelAheadOnLine();
    }


    // ---------------------------------------------------------------- GPX logging

    /**
     * Recording is owned by {@link RecordingService}, not by this screen.
     *
     * The screen starts, pauses and stops it, and asks where the train went. Positions
     * arrive in the session from whichever is in front - the activity while it is visible,
     * the service when the phone is locked - so nothing is lost in a pocket.
     */
    private void startGpx() {
        if (rec.isRecording()) {
            // already recording: this press means pause or resume, never a fresh start
            toggleGpxPause();
            return;
        }
        gpxPlacesSeen.clear();
        clearRecordingDetails();          // a new journey starts with a blank form

        android.content.Intent i = new android.content.Intent(this, RecordingService.class)
                .putExtra("action", RecordingService.ACTION_START)
                .putExtra(RecordingService.EXTRA_DATASET, dataset);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }

        gpxStopBtn.setVisibility(View.VISIBLE);
        syncGpxButtons();
        // The service writes its state a moment after this press, in its own process. Watch
        // for it rather than waiting a second for the tick, so pause and stop appear at once.
        for (int d = 1; d <= 10; d++) {
            gpxBtn.postDelayed(this::syncGpxButtons, 200L * d);
        }
        android.widget.Toast.makeText(this, "Recording started",
                android.widget.Toast.LENGTH_SHORT).show();
        ensureBatteryExemption();
    }

    /**
     * Ask to be left alone by the battery optimiser.
     *
     * <p>A foreground location service is the right mechanism, but Samsung's power saving
     * will still throttle location updates once the screen has been off a while, and the
     * symptom is a recording with holes in it. The exemption is the documented way to be
     * treated as a tracker; asked once, in context, when a recording is first started.
     */
    private void ensureBatteryExemption() {
        if (android.os.Build.VERSION.SDK_INT < 23) return;
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        if (prefs.getBoolean("batteryPrompted", false)) return;
        prefs.edit().putBoolean("batteryPrompted", true).apply();
        new android.app.AlertDialog.Builder(this)
                .setTitle("Keep the recording reliable")
                .setMessage("Android's power saving can hold back location updates once the "
                        + "screen has been off for a while, which leaves gaps in a recording."
                        + "\n\nAllowing unrestricted battery use for this app prevents that.")
                .setPositiveButton("Allow", (d, w) -> requestBatteryExemption())
                .setNegativeButton("Not now", null)
                .show();
    }

    /** The system dialog for this app, or the list when that dialog is unavailable. */
    private void requestBatteryExemption() {
        try {
            startActivity(new android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new android.content.Intent(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private void toggleGpxPause() {
        if (!rec.isRecording()) return;
        boolean nowPaused;
        if (rec.isPaused()) {
            sendRec(RecordingService.ACTION_RESUME);
            nowPaused = false;
        } else {
            sendRec(RecordingService.ACTION_PAUSE);
            nowPaused = true;
        }
        // The service is told by intent, so its state changes a moment after this returns.
        // Painting from it now left the button showing the old state until the next press,
        // which is exactly how the pause button appeared not to change. Show the state that
        // was asked for at once, then take the service's word for it shortly afterwards.
        gpxBtn.setState(nowPaused ? RecButton.PAUSED : RecButton.RECORDING);
        gpxBtn.postDelayed(this::syncGpxButtons, 400L);
        android.widget.Toast.makeText(this, nowPaused ? "Recording paused" : "Recording resumed",
                android.widget.Toast.LENGTH_SHORT).show();
    }

    private void sendRec(String action) {
        startService(new android.content.Intent(this, RecordingService.class)
                .putExtra("action", action));
    }

    /** Stop: confirm first, since the button sits next to pause and a slip costs a run. */
    private void stopGpx() {
        if (!rec.isRecording()) return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("Stop recording?")
                .setMessage(rec.pointCount()
                        + " points so far. You will be asked for the headcode next.")
                .setPositiveButton("Stop", (d, w) -> confirmStopGpx())
                .setNegativeButton("Keep recording", null)
                .show();
    }

    private void confirmStopGpx() {
        if (!rec.isRecording()) return;

        float dp = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (20 * dp), (int) (16 * dp), (int) (20 * dp), (int) (4 * dp));

        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("Finish recording");
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22f);
        title.setTextColor(0xFFEDEFF2);
        box.addView(title);

        android.widget.TextView sub = new android.widget.TextView(this);
        sub.setText(rec.pointCount() + " points  \u00b7  "
                + GpxRecorder.local(rec.startMs()));
        sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        sub.setTextColor(0xFF9AA1A8);
        sub.setPadding(0, (int) (2 * dp), 0, (int) (14 * dp));
        box.addView(sub);

        // Where the recording begins and ends, filled in from what the app worked out and
        // editable: a place name is the one part of the title only the driver can be sure of.
        // Anything entered while recording is filled in here, so the driver confirms it
        // rather than typing it in again; the places fall back to what the app worked out.
        final String autoFrom = rec.startPlace() == null ? "" : rec.startPlace().trim();
        final String autoTo = rec.endPlace() == null ? "" : rec.endPlace().trim();
        String savedFrom = prefs.getString("recFrom", "").trim();
        String savedTo = prefs.getString("recTo", "").trim();
        final android.widget.EditText from = gpxField(box, "From", "e.g. Crewe",
                savedFrom.isEmpty() ? autoFrom : savedFrom);
        final android.widget.EditText to = gpxField(box, "To", "e.g. Stafford",
                savedTo.isEmpty() ? autoTo : savedTo);

        // A shift can carry more than one headcode: the box can be added to as often as
        // needed, and the recording keeps them all.
        LinearLayout headBox = new LinearLayout(this);
        headBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(headBox);
        final java.util.ArrayList<android.widget.EditText> heads =
                headFields(headBox, prefs.getString("recHead", ""));

        android.widget.Button addHead = new android.widget.Button(this);
        addHead.setText("Add another headcode");
        addHead.setOnClickListener(v -> {
            android.widget.EditText extra = gpxField(headBox, "Headcode", "3Q99");
            heads.add(extra);
            extra.requestFocus();
        });
        box.addView(addHead);

        final android.widget.EditText l1 = gpxField(box, "Traction", "43303",
                prefs.getString("recLoco1", ""));
        final android.widget.EditText l2 = gpxField(box, "Second locomotive", "optional",
                prefs.getString("recLoco2", ""));

        android.widget.TextView note = new android.widget.TextView(this);
        note.setText(gpxDestinationNote());
        note.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        note.setTextColor(0xFF7C848B);
        note.setPadding(0, (int) (6 * dp), 0, (int) (4 * dp));
        box.addView(note);

        new android.app.AlertDialog.Builder(this)
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    StringBuilder codes = new StringBuilder();
                    for (android.widget.EditText e : heads) {
                        String c = e.getText().toString().trim();
                        if (c.isEmpty()) continue;
                        if (codes.length() > 0) codes.append(", ");
                        codes.append(c);
                    }
                    finishGpx(codes.toString(),
                            l1.getText().toString().trim(),
                            l2.getText().toString().trim(),
                            from.getText().toString().trim(),
                            to.getText().toString().trim());
                    clearRecordingDetails();
                })
                .setNegativeButton("Discard", (d, w) -> {
                    sendRec(RecordingService.ACTION_DISCARD);   // stop, and write nothing
                    clearRecordingDetails();
                    resetGpxButtons();
                })
                .setCancelable(false)
                .show();
    }

    /**
     * Pre-enter the details normally asked for when stopping, while recording continues.
     *
     * <p>Stored in the screen's preferences, not the session: the recorder is another
     * process, and the details only need to survive until the stop dialog fills them in
     * (and the screen being recreated in the meantime). Cleared when a recording starts and
     * after the stop dialog is answered, so a later journey does not inherit them.
     */
    private void showRecordingDetails() {
        if (!rec.isRecording()) {
            showMessage("No recording is in progress");
            return;
        }

        float dp = getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) (20 * dp), (int) (16 * dp), (int) (20 * dp), (int) (4 * dp));

        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("Recording details");
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22f);
        title.setTextColor(0xFFEDEFF2);
        box.addView(title);

        android.widget.TextView sub = new android.widget.TextView(this);
        sub.setText(rec.pointCount() + " points  \u00b7  "
                + GpxRecorder.local(rec.startMs())
                + "\nSaved now and filled in when you stop. The recording continues.");
        sub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        sub.setTextColor(0xFF9AA1A8);
        sub.setPadding(0, (int) (2 * dp), 0, (int) (14 * dp));
        box.addView(sub);

        final String autoFrom = rec.startPlace() == null ? "" : rec.startPlace().trim();
        String savedFrom = prefs.getString("recFrom", "").trim();
        String savedTo = prefs.getString("recTo", "").trim();
        final android.widget.EditText from = gpxField(box, "From", "e.g. Crewe",
                savedFrom.isEmpty() ? autoFrom : savedFrom);
        // The current place is not the destination: leave To blank unless the driver has
        // already typed one, and let the stop dialog fill in where the recording ended.
        final android.widget.EditText to = gpxField(box, "To", "blank = where you finish",
                savedTo);

        LinearLayout headBox = new LinearLayout(this);
        headBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(headBox);
        final java.util.ArrayList<android.widget.EditText> heads =
                headFields(headBox, prefs.getString("recHead", ""));

        android.widget.Button addHead = new android.widget.Button(this);
        addHead.setText("Add another headcode");
        addHead.setOnClickListener(v -> {
            android.widget.EditText extra = gpxField(headBox, "Headcode", "3Q99");
            heads.add(extra);
            extra.requestFocus();
        });
        box.addView(addHead);

        final android.widget.EditText l1 = gpxField(box, "Traction", "43303",
                prefs.getString("recLoco1", ""));
        final android.widget.EditText l2 = gpxField(box, "Second locomotive", "optional",
                prefs.getString("recLoco2", ""));

        new android.app.AlertDialog.Builder(this)
                .setView(box)
                .setPositiveButton("Save", (d, w) -> {
                    StringBuilder codes = new StringBuilder();
                    for (android.widget.EditText e : heads) {
                        String c = e.getText().toString().trim();
                        if (c.isEmpty()) continue;
                        if (codes.length() > 0) codes.append(", ");
                        codes.append(c);
                    }
                    // A From left as the app named it is not stored, so the stop dialog reads
                    // the same start the app worked out. To is only what was typed here; left
                    // blank, the stop dialog fills in where the recording ended.
                    String fromText = from.getText().toString().trim();
                    prefs.edit()
                            .putString("recHead", codes.toString())
                            .putString("recLoco1", l1.getText().toString().trim())
                            .putString("recLoco2", l2.getText().toString().trim())
                            .putString("recFrom", fromText.equals(autoFrom) ? "" : fromText)
                            .putString("recTo", to.getText().toString().trim())
                            .apply();
                    showMessage("Details saved - they will be filled in when you stop.");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Headcode boxes for a details form, one per saved code, or one blank. */
    private java.util.ArrayList<android.widget.EditText> headFields(
            LinearLayout headBox, String saved) {
        java.util.ArrayList<android.widget.EditText> heads = new java.util.ArrayList<>();
        if (saved != null && !saved.trim().isEmpty()) {
            for (String part : saved.split(",")) {
                String c = part.trim();
                if (!c.isEmpty()) heads.add(gpxField(headBox, "Headcode", "1Q47", c));
            }
        }
        if (heads.isEmpty()) heads.add(gpxField(headBox, "Headcode", "1Q47"));
        return heads;
    }

    /** Forget the details pre-entered for the recording. */
    private void clearRecordingDetails() {
        prefs.edit().remove("recHead").remove("recLoco1").remove("recLoco2")
                .remove("recFrom").remove("recTo").apply();
    }

    /** Where this recording will land, in the words of the setting that chose it. */
    private String gpxDestinationNote() {
        String gpx = prefs.getString("gpxFolderName", "");
        String csv = prefs.getString("csvFolderName", "");
        String gpxWhere = (gpx == null || gpx.isEmpty())
                ? "Downloads/Railway Toolkit" : gpx;
        String csvWhere = (csv == null || csv.isEmpty()) ? "the app's own folder" : csv;
        return "GPX to " + gpxWhere + "; CSV to " + csvWhere + ".";
    }

    /** A labelled field on a rounded dark background. */
    private android.widget.EditText gpxField(LinearLayout box, String label, String hint) {
        return gpxField(box, label, hint, null);
    }

    /**
     * A labelled box, optionally holding a value as real text.
     *
     * <p>Passing a value as the hint showed it greyed and unselected, which looks like text
     * already there but is not: it disappears on the first keystroke and cannot be added to.
     * A value belongs in the field, with the hint behind it.
     */
    private android.widget.EditText gpxField(LinearLayout box, String label, String hint,
                                             String value) {
        float dp = getResources().getDisplayMetrics().density;

        android.widget.TextView l = new android.widget.TextView(this);
        l.setText(label);
        l.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        l.setTextColor(0xFF9AA1A8);
        l.setPadding(0, (int) (10 * dp), 0, (int) (4 * dp));
        box.addView(l);

        android.widget.EditText e = new android.widget.EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF7C848B);
        e.setTextColor(0xFFEDEFF2);
        e.setSingleLine(true);
        e.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f);
        e.setPadding((int) (14 * dp), (int) (10 * dp), (int) (14 * dp), (int) (10 * dp));
        if (value != null && !value.isEmpty()) {
            e.setText(value);
            e.setSelection(value.length());     // cursor at the end, ready to add to it
        }

        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setColor(0xFF1A1E22);
        g.setStroke((int) dp, 0x33FFFFFF);
        e.setBackground(g);
        box.addView(e);
        return e;
    }

    /**
     * Stop the recording in the service and file what it writes.
     *
     * <p>The details the driver confirmed travel with the stop, because the service owns the
     * recording now. It writes the finished GPX and CSV into app storage; this process then
     * copies them where the driver chose, which is the only place the folder grant exists.
     */
    private void finishGpx(String headcode, String loco1, String loco2,
                           String fromPlace, String toPlace) {
        android.content.Intent stop = new android.content.Intent(this, RecordingService.class)
                .putExtra("action", RecordingService.ACTION_STOP)
                .putExtra("stopId", pendingStopId = String.valueOf(System.currentTimeMillis()))
                .putExtra("headcode", headcode)
                .putExtra("loco1", loco1)
                .putExtra("loco2", loco2)
                .putExtra("from", fromPlace)
                .putExtra("to", toPlace);
        try {
            startService(stop);        // the service is already running: no FGS start needed
        } catch (Exception e) {
            startForegroundService(stop);
        }
        resetGpxButtons();
        android.util.Log.d("GpxUi", "stop sent to the service with the details");
        awaitFinishedFile(0);
    }

    /** Poll for the file the service is writing, then file it. */
    private void awaitFinishedFile(int attempt) {
        // Only the file this stop asked for: an older hand-off still lying in the state was
        // found first and filed with the old run's name, and the new file was then lost.
        if (rec.hasFinishedFile() && pendingStopId != null
                && pendingStopId.equals(rec.finishedId())) {
            pendingStopId = null;
            android.util.Log.d("GpxUi", "finished file appeared: " + rec.finishedName());
            fileFinishedRecording();
            return;
        }
        // Two minutes: usually a file write, but after Android has killed the recorder the
        // service first loads the line data and reads the whole journey back in.
        if (attempt > 240) {
            android.util.Log.w("GpxUi", "no finished file after 120 s");
            pendingStopId = null;
            showMessage("The recording was stopped but its file did not appear.");
            return;
        }
        if (attempt == 0) android.util.Log.d("GpxUi", "waiting for the finished file");
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> awaitFinishedFile(attempt + 1), 500);
    }

    /** Copy the finished GPX and CSV where the driver chose, then tidy up. */
    private void fileFinishedRecording() {
        String name = rec.finishedName();
        String base = name.endsWith(".gpx") ? name.substring(0, name.length() - 4) : name;
        try {
            String folder = prefs.getString("gpxFolderUri", "");
            android.net.Uri uri = null;
            String where = "Downloads/Railway Toolkit";
            String problem = null;
            if (!folder.isEmpty()) {
                try {
                    uri = rec.saveFinishedToFolder(android.net.Uri.parse(folder), name);
                    where = prefs.getString("gpxFolderName", "your chosen folder");
                } catch (Exception e) {
                    problem = e.getMessage();     // a cloud folder can refuse a file
                }
            }
            if (uri == null) uri = rec.saveFinishedToDownloads(name);

            String csvFolder = prefs.getString("csvFolderUri", "");
            String csvWhere = "app storage";
            if (!csvFolder.isEmpty()) {
                try {
                    if (rec.saveFinishedCsvToFolder(android.net.Uri.parse(csvFolder), base + ".csv")) {
                        csvWhere = prefs.getString("csvFolderName", "your chosen folder");
                    }
                } catch (Exception ignored) {
                }
            }
            rec.clearFinishedFiles();
            rec.clearWorkingCopy();
            android.util.Log.d("GpxUi", "filed " + name + " to " + where
                    + " (csv: " + csvWhere + ", problem: " + problem + ")");
            shareOrDone(uri, name, csvWhere, where, problem);
        } catch (Exception e) {
            android.util.Log.w("GpxUi", "filing failed: " + e);
            showMessage("Could not save the recording: " + e.getMessage());
        }
    }
    private static String safeName(String s) {
        return s.replaceAll("[\\\\/:*?\"<>|]", "-")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Say the file is written, without standing in the way.
     *
     * A dialog asking Done or Share was a step for its own sake: the file is already on
     * disk by then. A notification reports the same facts, quietly, and the recording
     * buttons are free to start the next run.
     */
    private void shareOrDone(android.net.Uri uri, String name, String csvWhere,
                             String where, String problem) {
        String text = where + " \u00b7 CSV in " + csvWhere;
        if (problem != null) text = "Saved to Downloads (your folder refused it: " + problem + ")";

        android.app.NotificationManager nm =
                (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            toast("Saved: " + name);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    "saved", "Saved recordings", android.app.NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Confirms a recording has been written to storage");
            nm.createNotificationChannel(ch);
        }

        android.app.PendingIntent open = android.app.PendingIntent.getActivity(this, 0,
                new android.content.Intent(this, MainActivity.class),
                android.app.PendingIntent.FLAG_IMMUTABLE
                        | android.app.PendingIntent.FLAG_UPDATE_CURRENT);

        // Share stays available as an action, so the dialog was not the only way to send it.
        android.app.PendingIntent share = android.app.PendingIntent.getActivity(this, 1,
                new android.content.Intent(this, MainActivity.class)
                        .setAction(android.content.Intent.ACTION_SEND)
                        .setType("application/gpx+xml")
                        .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                        .putExtra(android.content.Intent.EXTRA_SUBJECT, name)
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION),
                android.app.PendingIntent.FLAG_IMMUTABLE
                        | android.app.PendingIntent.FLAG_UPDATE_CURRENT);

        android.app.Notification n = new android.app.Notification.Builder(this, "saved")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Recording saved")
                .setContentText(name)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(
                        name + "\n" + text))
                .setContentIntent(open)
                .addAction(new android.app.Notification.Action.Builder(
                        null, "Share", share).build())
                .setAutoCancel(true)
                .build();
        nm.notify(NOTIFY_SAVED, n);
        android.util.Log.d("GpxDbg", "notified saved " + name + " to " + where);
    }

    private void toast(String text) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show();
    }

    private void resetGpxButtons() {
        if (gpxBtn == null) return;
        syncGpxButtons();
    }

    /**
     * Two controls: one button that changes with the recording, and the stop.
     *
     * <p>There were three - record, pause, stop - and the pause button's own state was only
     * refreshed when the screen redrew, so pausing left it looking like a pause button and
     * the obvious thing to press was the record button, which started a new recording over
     * the one in progress. The record button now carries all three states itself: a red
     * button when idle, two bars while recording, a triangle when paused.
     */
    private void addGpxButtons(FrameLayout root, int bottomInset) {
        float dp = getResources().getDisplayMetrics().density;

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setGravity(Gravity.CENTER_HORIZONTAL);

        int size = (int) (52 * dp);
        gpxBtn = new RecButton(this);
        gpxStopBtn = gpxButton("\u25A0");

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.bottomMargin = (int) (10 * dp);
        bar.addView(gpxBtn, lp);
        bar.addView(gpxStopBtn, new LinearLayout.LayoutParams(size, size));
        gpxStopBtn.setVisibility(View.GONE);

        gpxStats = new android.widget.TextView(this);
        gpxStats.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f);
        gpxStats.setTextColor(0xFFFFFFFF);
        gpxStats.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        gpxStats.setGravity(Gravity.CENTER);
        // the same rounded dark box the badges use, so it reads as one of them
        android.graphics.drawable.GradientDrawable statsBg =
                new android.graphics.drawable.GradientDrawable();
        statsBg.setColor(0xCC202327);
        statsBg.setCornerRadius(9 * dp);
        gpxStats.setBackground(statsBg);
        gpxStats.setPadding((int) (12 * dp), (int) (6 * dp),
                (int) (12 * dp), (int) (6 * dp));
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        statsLp.topMargin = (int) (6 * dp);
        statsLp.gravity = Gravity.CENTER_HORIZONTAL;
        bar.addView(gpxStats, statsLp);
        gpxStats.setVisibility(View.GONE);

        // Sit the controls immediately above the TL button rather than at a guessed height.
        // The bar is anchored by its bottom, and its bottom-most visible child is the
        // readout while recording, or the record button when idle, so either way the thing
        // the driver looks at is the thing just above TL.
        int tlSize = (int) (44 * dp);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.RIGHT | Gravity.BOTTOM);
        blp.rightMargin = (int) (16 * dp);
        blp.bottomMargin = bottomInset + tlSize + (int) (8 * dp);
        root.addView(bar, blp);

        gpxBtn.setOnClickListener(v -> startGpx());
        gpxStopBtn.setOnClickListener(v -> stopGpx());
        syncGpxButtons();
    }

    /** Miles covered and time spent recording, refreshed once a second. */
    private void updateGpxStats() {
        if (gpxStats == null) return;
        if (!rec.isRecording()) {
            gpxStats.setVisibility(View.GONE);
            return;
        }
        long ms = rec.elapsedMs();
        long h = ms / 3600000L, m = (ms / 60000L) % 60L, sec = (ms / 1000L) % 60L;
        String time = h > 0
                ? String.format(java.util.Locale.UK, "%d:%02d:%02d", h, m, sec)
                : String.format(java.util.Locale.UK, "%d:%02d", m, sec);
        gpxStats.setText(String.format(java.util.Locale.UK, "%s\n%.1f mi", time,
                rec.miles()));
        gpxStats.setVisibility(View.VISIBLE);
        checkRecorderRestart();
        checkRecorderAlive();
    }

    private long lastRevivePokeMs;

    /**
     * The recorder publishes its state once a second while fixes arrive. If it has said
     * nothing for two minutes it may have been killed with nothing bringing it back - or the
     * train is in a tunnel. Asking the service to revive is harmless if it is alive, so ask.
     */
    private void checkRecorderAlive() {
        if (rec.stateAgeMs() < 120000L) return;
        long now = System.currentTimeMillis();
        if (now - lastRevivePokeMs < 60000L) return;
        lastRevivePokeMs = now;
        android.util.Log.w("GpxUi", "recorder quiet for " + rec.stateAgeMs() / 1000L
                + " s: asking it to come back if it has gone");
        android.content.Intent i = new android.content.Intent(this, RecordingService.class)
                .putExtra("action", RecordingService.ACTION_START)
                .putExtra(RecordingService.EXTRA_REVIVE, true)
                .putExtra(RecordingService.EXTRA_REVIVE_BY, "screen")
                .putExtra(RecordingService.EXTRA_DATASET, dataset);
        try {
            startForegroundService(i);
        } catch (Exception e) {
            android.util.Log.w("GpxUi", "could not poke the recorder: " + e);
        }
    }

    /** Say, once, that Android stopped the recorder and it carried on - and the gap. */
    private void checkRecorderRestart() {
        long at = rec.restartedAtMs();
        if (at <= 0L || prefs.getLong("restartNoticeFor", 0L) == at) return;
        prefs.edit().putLong("restartNoticeFor", at).apply();
        java.text.SimpleDateFormat t =
                new java.text.SimpleDateFormat("HH:mm", java.util.Locale.UK);
        long from = rec.gapFromMs();
        String msg = "Android stopped the recorder"
                + (from > 0L ? " at " + t.format(new java.util.Date(from)) : "")
                + " and it restarted at " + t.format(new java.util.Date(at)) + ".\n\n"
                + "The recording carries on as one journey, including everything before the "
                + "restart. There are no positions for the gap, which is noted in the file.";
        new android.app.AlertDialog.Builder(this)
                .setTitle("Recording restarted")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show();
    }

    /** The record button, drawn in whichever of its three states is current. */
    private final class RecButton extends android.widget.Button {
        static final int IDLE = 0, RECORDING = 1, PAUSED = 2;
        private int state = IDLE;

        RecButton(android.content.Context c) {
            super(c);
            setText("");
            setPadding(0, 0, 0, 0);
            setBackground(null);
        }

        void setState(int s) {
            if (state != s) {
                state = s;
                invalidate();
            }
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float dp = getResources().getDisplayMetrics().density;
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f;

            android.graphics.drawable.GradientDrawable circle =
                    new android.graphics.drawable.GradientDrawable();
            circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            circle.setColor(state == IDLE ? 0xCCB3261E
                    : state == RECORDING ? 0xCC1B5E20 : 0xCCB26A00);
            circle.setStroke((int) (2 * dp), 0x66FFFFFF);
            circle.setBounds(0, 0, (int) w, (int) h);
            circle.draw(canvas);

            android.graphics.Paint paint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setColor(0xFFEDEFF2);
            paint.setStyle(android.graphics.Paint.Style.FILL);

            if (state == IDLE) {
                canvas.drawCircle(cx, cy, 9 * dp, paint);          // record
            } else if (state == RECORDING) {
                float barW = 6 * dp, barH = 22 * dp, gap = 5 * dp;
                canvas.drawRoundRect(cx - gap / 2 - barW, cy - barH / 2,
                        cx - gap / 2, cy + barH / 2, 2 * dp, 2 * dp, paint);
                canvas.drawRoundRect(cx + gap / 2, cy - barH / 2,
                        cx + gap / 2 + barW, cy + barH / 2, 2 * dp, 2 * dp, paint);
            } else {
                android.graphics.Path tri = new android.graphics.Path();   // resume
                tri.moveTo(cx - 7 * dp, cy - 11 * dp);
                tri.lineTo(cx + 11 * dp, cy);
                tri.lineTo(cx - 7 * dp, cy + 11 * dp);
                tri.close();
                canvas.drawPath(tri, paint);
            }
        }
    }

    /** Make the controls say what the session is actually doing. */
    private void syncGpxButtons() {
        if (gpxBtn == null) return;
        boolean recording = rec.isRecording();
        boolean paused = rec.isPaused();
        if (recording != gpxMenuRecording) {
            gpxMenuRecording = recording;
            invalidateOptionsMenu();
        }

        gpxBtn.setState(!recording ? RecButton.IDLE
                : paused ? RecButton.PAUSED : RecButton.RECORDING);
        gpxStopBtn.setVisibility(recording ? View.VISIBLE : View.GONE);
        updateGpxStats();
        // Keep ticking whether or not we believe a recording is running. The state lives in
        // another process, written a moment after the button is pressed, so a single sync at
        // press time reads "not recording" and the pause and stop buttons never appear.
        if (!gpxStatsTicking) {
            gpxStatsTicking = true;
            gpxBtn.postDelayed(() -> {
                gpxStatsTicking = false;
                syncGpxButtons();
            }, 1000L);
        }
    }

    private android.widget.Button gpxButton(String label) {
        android.widget.Button b = new android.widget.Button(this);
        b.setText(label);
        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f);
        b.setTextColor(0xFFEDEFF2);
        b.setAllCaps(false);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        return b;
    }

    private void paintGpx(android.widget.Button b, int colour) {
        if (b == null) return;
        float dp = getResources().getDisplayMetrics().density;
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(colour);
        g.setStroke((int) (2 * dp), 0x66FFFFFF);
        b.setBackground(g);
    }

    /** Single place where a position (in dataset grid coordinates) updates the UI. */
    private void applyPosition(float x, float y) {
        // A simulated run has no GPS fixes for the service to hear, so the screen feeds
        // the recording itself in that case. With real fixes the service does it, and
        // feeding both would double every point.
        if (simRunning && rec.isRecording()) {
            // The recorder lives in the service now, so a simulated fix has to be sent there.
            try {
                startService(new android.content.Intent(this, RecordingService.class)
                        .putExtra("action", RecordingService.ACTION_SIM_FIX)
                        .putExtra("x", x).putExtra("y", y)
                        .putExtra("speed", effectiveSpeedMps()));
            } catch (Exception ignored) {
            }
        }
        RouteHolder.hasPos = true;
        RouteHolder.simX = x;
        RouteHolder.simY = y;
        // the full network match is expensive, so run it at ~5 Hz and let the marker
        // follow the exact interpolated point in between (this is what made it stutter)
        long now = android.os.SystemClock.elapsedRealtime();
        boolean relocalise = pos == null || now - lastLocateMs > 200
                || Math.hypot(x - lastLocateX, y - lastLocateY) > 40f;
        if (relocalise && data != null) {
            pos = Locator.locateXY(data, x, y);
        if (simRunning && simStraight && pos != null) {
            // the simulation already places us exactly on the line; re-snapping to the
            // nearest track is what made the marker hop sideways near junctions
            pos.x = x;
            pos.y = y;
        }
            lastLocateMs = now;
            lastLocateX = x;
            lastLocateY = y;
        } else if (pos != null) {
            pos.x = x;
            pos.y = y;
        }
        pushPos(now);
        reconcileMark();
        // a jump (sim start/stop, GPS reacquire) must refresh the header immediately,
        // otherwise it can sit showing the old position until the next fix arrives
        boolean bigJump = Float.isNaN(lastHeaderX)
                || Math.hypot(x - lastHeaderX, y - lastHeaderY) > 200f;
        if (bigJump || now - lastHeaderMs > 250) {
            lastHeaderMs = now;
            lastHeaderX = x;
            lastHeaderY = y;
            updateHeader();
            updateTitle();
        }
        // Direction of travel, measured over a long baseline rather than the last fix or
        // two. Fifteen metres of GPS scatter either side of the track is several degrees of
        // apparent turn - enough to swing the whole map on a straight stretch of railway -
        // and a hundred metres of it is not.
        if (!Float.isNaN(lastPosX)) {
            if (Float.isNaN(travelAnchorX)) {
                travelAnchorX = lastPosX;
                travelAnchorY = lastPosY;
            }
            float ax = x - travelAnchorX, ay = y - travelAnchorY;
            if (Math.hypot(ax, ay) > 120f) {
                travelBearing = (float) Math.toDegrees(Math.atan2(ax, ay));
                travelAnchorX = x;
                travelAnchorY = y;
            }
        }
        lastPosX = x;
        lastPosY = y;
        if (!Float.isNaN(travelBearing)) {
            lastTravelBearing = travelBearing;
            lastTravelX = x;
            lastTravelY = y;
        }

        // direction of travel comes straight from the chainage: it cannot be
        // confused by a stale or noisy heading the way a bearing comparison can
        boolean stopped = effectiveSpeedMps() <= STOPPED_MPS;
        boolean increasing = lastIncreasing;
        if (pos != null && pos.valid && !Float.isNaN(lastDist)) {
            float moved = pos.dist - lastDist;
            // a metre of movement is enough to know which way we are going. Waiting for
            // speed left the map rotated 180 degrees for the first couple of hundred
            // metres of a run, so the train appeared to set off backwards.
            // Not while stopped: standing still, the fix wanders tens of metres up and down
            // the line, and each backward step read as a reversal and turned the map round.
            if (!stopped && Math.abs(moved) > 0.0006f && Math.abs(moved) < 1f) {
                if ((moved > 0f) != increasing) {
                    directionChanged = true;
                    // a finish line placed for the old direction is on the wrong side of
                    // the anchor: take it down, and the next fix redraws it ahead
                    if (markRunning) hideMarkLine();
                }
                increasing = moved > 0f;
                lastIncreasing = increasing;
            }
        }
        if (pos != null && pos.valid) lastDist = pos.dist;
        // Standing still, chainage jitter of a few metres flips the direction, and
        // with it the whole map by 180 degrees. Freeze the heading while stopped:
        // nothing useful can be learned from a GPS fix that is not moving. The one
        // exception is the very first fix, which has to orient the map somehow.
        // The map follows the direction the train is TRAVELLING, not the direction of the
        // line it happens to be matched to. Where two lines run close together the match
        // can flip to the neighbour, and its bearing drags the whole map round even though
        // nothing has turned - which is what happens alongside junctions and sidings.
        float targetBearing = pos.bearing;
        if (!stopped && !Float.isNaN(travelBearing)
                && Math.hypot(x - lastTravelX, y - lastTravelY) > 12f) {
            targetBearing = travelBearing;
        }
        // A change of line is a change of source, not a change of direction: hold the
        // heading for this fix rather than slewing towards a different digitisation.
        boolean lineChanged = !lineJustMatched.equals(pos.line);
        if (lineChanged) {
            android.util.Log.d("HeadingDbg", "line " + lineJustMatched + " -> " + pos.line
                    + ", holding heading");
            lineJustMatched = pos.line == null ? "" : pos.line;
        }

        boolean initBearing = Float.isNaN(smoothBearing);
        if (!stopped) manualFlip = false;      // moving: the direction of travel decides again
        if (!stopped || initBearing) {
            if (initBearing) {
                smoothBearing = targetBearing;
            } else if (lineChanged) {
                // nothing to do this tick
            } else {
                if (directionChanged) {
                    // a reversal, or the first movement of a run, is not a curve: take the
                    // direction of travel as it is
                    smoothBearing = targetBearing;
                    directionChanged = false;
                }
                float delta = ((targetBearing - smoothBearing + 540f) % 360f) - 180f;
                // A big jump in the line's own bearing is usually the dataset handing
                // over from one ELR to the next, where the new line is digitised at a
                // different angle - not the train turning. Only a genuine reversal, seen
                // in the direction the train is actually moving, may snap the map.
                boolean realReversal = false;
                if (!Float.isNaN(travelBearing) && !Float.isNaN(lastTravelBearing)) {
                    float travDelta = ((travelBearing - lastTravelBearing + 540f) % 360f) - 180f;
                    realReversal = Math.abs(travDelta) > 120f;
                }
                if (realReversal) {
                    android.util.Log.d("HeadingDbg", "reversal detected, snapping bearing");
                    smoothBearing = targetBearing;
                } else {
                    long dtMs = lastBearingMs == 0L ? 1000L
                            : Math.max(1L, Math.min(2000L, now - lastBearingMs));
                    float maxDeg = yawLimitDegPerSec() * dtMs / 1000f;
                    if (Math.abs(delta) > maxDeg) {
                        delta = Math.signum(delta) * maxDeg;
                    }
                    smoothBearing = ((smoothBearing + delta) % 360f + 360f) % 360f;
                }
            }
            lastBearingMs = now;
            boolean forward = facingIncreasing();
            mapView.setBearing(forward ? smoothBearing : smoothBearing + 180f);
        }
        if (mapView != null) {
            mapView.setSpeed(speedMps);
            if (followChip != null) {
                followChip.setVisibility(mapView.isFollowing() ? View.GONE : View.VISIBLE);
            }
            // The 180 button is only for changing ends, so it only exists at a stand:
            // above 7 mph there is nothing to turn round that the direction of travel is
            // not already saying.
            if (dirBtn != null) {
                dirBtn.setVisibility(speedMps > 3.1f ? View.GONE : View.VISIBLE);
            }
        }
        lineView.setDirection(increasing);
        lineView.setSelectedTrack(selectedTrack);
        lastIncreasing = increasing;
        recomputeLineSpeed();
        updateSpeedOverlay();
    }

    /**
     * Hand the authoritative fix to {@link #smoother} and render the interpolated
     * result. Simulation and an unmatched position bypass interpolation: the
     * simulator already ticks at 20 Hz on the line, and an invalid match has
     * nothing to interpolate between.
     */
    private void pushPos(long now) {
        if (pos == null || lineView == null || mapView == null) return;
        copyPos(pos, renderPos);
        if (simRunning || RouteHolder.simulating || !pos.valid) {
            smoother.reset();
            cancelFrame();
            // No frame loop here, so the arrow has to be placed now - and before setPos,
            // which centres the map on it. Simulating, the arrow is the simulated point;
            // otherwise the match is unusable and the arrow stays on the fix itself. Without
            // this a simulation drew the arrow at the last real fix and left it there.
            if (simRunning || RouteHolder.simulating) {
                drawnX = renderPos.x;
                drawnY = renderPos.y;
                mapView.setRawPos(drawnX, drawnY);
            } else if (!Float.isNaN(rawFixX)) {
                mapView.setRawPos(rawFixX, rawFixY);
            }
            lineView.setPos(renderPos);
            mapView.setPos(renderPos);
            return;
        }
        // Always draw at least one frame per fix. The arrow is only moved by the frame loop,
        // and onFix answers false whenever it snaps rather than slides - the first fix, a gap
        // over five seconds, a jump - so a slow or patchy stream of fixes (a cold start,
        // walking pace with the 1 m update distance) left the arrow frozen while the mileage
        // carried on. The frame keeps going only while the smoother says there is motion.
        float accM = lastFix != null && lastFix.hasAccuracy() ? lastFix.getAccuracy() : Float.NaN;
        smoother.onFix(data, pos.line, pos.dist, speedMps, accM, now);
        scheduleFrame();
        smoother.step(now, renderPos);
        lineView.setPos(renderPos);
        mapView.setPos(renderPos);
    }

    private void scheduleFrame() {
        if (frameScheduled) return;
        frameScheduled = true;
        android.view.Choreographer.getInstance().postFrameCallback(frameTick);
    }

    private void cancelFrame() {
        if (!frameScheduled) return;
        frameScheduled = false;
        android.view.Choreographer.getInstance().removeFrameCallback(frameTick);
    }

    private static void copyPos(Locator.Pos from, Locator.Pos to) {
        to.line = from.line;
        to.offset = from.offset;
        to.bearing = from.bearing;
        to.unit = from.unit;
        to.valid = from.valid;
        to.inBounds = from.inBounds;
        to.x = from.x;
        to.y = from.y;
        to.dist = from.dist;
    }

    /**
     * Posted speed for the current position: the mapped per-track value first (it knows
     * which physical line we are on), then the ELR mileage table.
     */
    /** Ask which of the two lines we are on, without covering the map. */
    private void showPrompt(int slow, int fast) {
        if (linePrompt == null) return;
        promptSlow.setText("Slow " + slow);
        promptFast.setText("Fast " + fast);
        if (linePrompt.getVisibility() != View.VISIBLE) linePrompt.setVisibility(View.VISIBLE);
    }

    private void hidePrompt() {
        if (linePrompt != null && linePrompt.getVisibility() == View.VISIBLE) {
            linePrompt.setVisibility(View.GONE);
        }
    }

    private void chooseLine(int which) {
        lineChoice = which;
        if (pos != null) {
            choiceX = pos.x;
            choiceY = pos.y;
        }
        hidePrompt();
        recomputeLineSpeed();
        updateSpeedOverlay();
    }

    private void recomputeLineSpeed() {
        lineSpeed2 = -1f;
        if (!SPEEDS_ENABLED) {
            lineSpeedMph = -1f;
            selectedTrack = -1;
            lineChoice = 0;
            hidePrompt();
            return;
        }
        if (pos == null || !pos.valid) {
            lineSpeedMph = -1f;
            return;
        }
        if (maxSpeeds != null) {
            double rad = Math.toRadians(pos.bearing);
            float dx = (float) Math.sin(rad), dy = (float) Math.cos(rad);
            if (!facingIncreasing()) {
                dx = -dx;
                dy = -dy;
            }
            int[] pr = maxSpeeds.pair(pos.x, pos.y, 40f, dx, dy);
            int aS = pr[0], bS = pr[1], aD = pr[2], bD = pr[3];
            // label by limit, not by geometry: the lower figure is the slow line
            if (aS > 0 && bS > 0) {
                int slow = Math.min(aS, bS);
                int fast = Math.max(aS, bS);
                boolean aNearer = bD < 0 || (aD >= 0 && aD < bD);
                int nearMph = aNearer ? aS : bS;
                int margin = Math.abs(aD - bD);
                if (margin >= CONFIDENT_CM) {
                    lineChoice = 0;
                    hidePrompt();
                    lineSpeedMph = nearMph;
                    selectedTrack = slow == fast ? -1 : (nearMph == slow ? 0 : 1);
                    return;
                }
                // geometry is too close: let the speed we are doing settle it
                int mph = Math.round(speedMps * 2.23694f);
                if (slow != fast && mph > slow + 2) {
                    lineChoice = 0;
                    hidePrompt();
                    lineSpeedMph = fast;
                    selectedTrack = 1;
                    return;
                }
                // still ambiguous: keep a choice just made nearby, else ask
                boolean fresh = lineChoice != 0
                        && Math.hypot(pos.x - choiceX, pos.y - choiceY) < 800f;
                if (fresh) {
                    lineSpeedMph = lineChoice == 1 ? slow : fast;
                    selectedTrack = lineChoice == 1 ? 0 : 1;
                    hidePrompt();
                    return;
                }
                lineChoice = 0;
                lineSpeedMph = nearMph;
                selectedTrack = -1;
                showPrompt(slow, fast);
                return;
            }
            int slow = aS > 0 ? aS : bS;
            int fast = bS > 0 ? bS : aS;
            if (slow > 0) { lineChoice = 0; selectedTrack = -1; hidePrompt(); lineSpeedMph = slow; return; }
            if (fast > 0) { lineChoice = 0; selectedTrack = -1; hidePrompt(); lineSpeedMph = fast; return; }
        }
        selectedTrack = -1;
        lineSpeedMph = speeds != null
                ? speeds.limitAt(pos.line, pos.dist, facingIncreasing(), true) : -1f;
    }

    /** Google-nav style badge: current speed, plus the line speed when we know it. */    /** Google-nav style badge: current speed, plus the line speed when we know it. */
    private void updateSpeedOverlay() {
        if (speedOverlay == null) return;
        // keep the badge (and the limit disc) on screen even when stopped
        if (pos == null || !pos.valid) {
            speedOverlay.setVisibility(View.GONE);
            return;
        }
        float mph = speedMps * 2.23694f;
        if (mph < 0f) mph = 0f;
        speedValue.setText(String.valueOf(Math.round(mph)));
        if (lineSpeedMph > 0f) {
            speedLimit.setText(String.valueOf(Math.round(lineSpeedMph)));
            speedLimit.setVisibility(View.VISIBLE);
        } else {
            speedLimit.setVisibility(View.GONE);
        }
        if (speedLimit2 != null) speedLimit2.setVisibility(View.GONE);
        speedOverlay.setVisibility(View.VISIBLE);
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    private void updateTitle() {
        if (RouteHolder.route != null) {
            setTitle(RouteHolder.route.endName);
            return;
        }
        // no route: the chainage belongs in the info bar, not duplicated up here
        setTitle(getString(R.string.app_name));
    }

    /**
     * Nearest route node and the distance along the route to our position, projected
     * onto the segment so the countdown moves continuously instead of jumping a whole
     * node at a time. Returns {nodeIndex, metresAlong}, or null without a usable route.
     */
    private float[] routeProjection() {
        RouteGraph.Route r = RouteHolder.route;
        RouteGraph g = RouteHolder.graph;
        if (r == null || g == null || pos == null || !pos.valid) return null;
        int best = 0;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < r.nodes.length; i++) {
            float dx = g.nodeX(r.nodes[i]) - pos.x, dy = g.nodeY(r.nodes[i]) - pos.y;
            float d = dx * dx + dy * dy;
            if (d < bestD) { bestD = d; best = i; }
        }
        float d0 = r.cum[best];
        float nearOff = Float.MAX_VALUE;
        for (int k = Math.max(1, best - 1); k <= Math.min(r.nodes.length - 1, best + 1); k++) {
            float ax = g.nodeX(r.nodes[k - 1]), ay = g.nodeY(r.nodes[k - 1]);
            float bx = g.nodeX(r.nodes[k]), by = g.nodeY(r.nodes[k]);
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            if (l2 <= 0f) continue;
            float tt = ((pos.x - ax) * dx + (pos.y - ay) * dy) / l2;
            if (tt < 0f) tt = 0f; else if (tt > 1f) tt = 1f;
            float px = ax + tt * dx, py = ay + tt * dy;
            float off = (float) Math.hypot(pos.x - px, pos.y - py);
            if (off < nearOff) {
                nearOff = off;
                d0 = r.cum[k - 1] + tt * (r.cum[k] - r.cum[k - 1]);
            }
        }
        return new float[]{best, d0};
    }

    /** "In 600 yd, bear left onto NWO towards Nuneaton" style guidance. */
    private String guidanceText() {
        RouteGraph.Route r = RouteHolder.route;
        RouteGraph g = RouteHolder.graph;
        float[] proj = routeProjection();
        if (r == null || g == null || proj == null) return null;
        int best = (int) proj[0];
        float d0 = proj[1];

        RouteGraph.Junction next = null;
        for (RouteGraph.Junction j : r.junctions) {
            if (r.cum[j.index] > d0 + 1f) { next = j; break; }
        }
        String line = best < r.lines.length ? r.lines[best] : "";
        if ((line == null || line.isEmpty()) && r.lines.length > 1) line = r.lines[Math.min(1, r.lines.length - 1)];

        // half a mile out from a level crossing, say so. Crossings are projected onto the
        // route so the countdown reflects the distance to the crossing, not to a node.
        String approach = null;
        if (features != null) {
            float reach = 0.5f * 1609.344f;


            float bestAlong = Float.MAX_VALUE;
            RailFeatures.Feature bestF = null;
            java.util.ArrayList<RailFeatures.Feature> cand = new java.util.ArrayList<>();
            for (int i = Math.max(1, best); i < r.nodes.length; i++) {
                // a segment can be far longer than the window (sparse polylines), so stop
                // only when the segment STARTS beyond the window - breaking on its end
                // skipped every crossing inside a long segment
                if (r.cum[i - 1] - d0 > reach) break;
                float ax = g.nodeX(r.nodes[i - 1]), ay = g.nodeY(r.nodes[i - 1]);
                float bx = g.nodeX(r.nodes[i]), by = g.nodeY(r.nodes[i]);
                float dx = bx - ax, dy = by - ay;
                float l2 = dx * dx + dy * dy;
                if (l2 <= 0f) continue;
                cand.clear();
                features.within((ax + bx) / 2f, (ay + by) / 2f,
                        60f + (float) Math.sqrt(l2) / 2f, cand);
                for (RailFeatures.Feature f : cand) {
                    if (f.type != RailFeatures.CROSSING
                            && f.type != RailFeatures.JUNCTION
                            && f.type != RailFeatures.TUNNEL) continue;
                    float tt = ((f.x - ax) * dx + (f.y - ay) * dy) / l2;
                    if (tt < 0f) tt = 0f; else if (tt > 1f) tt = 1f;
                    float px = ax + tt * dx, py = ay + tt * dy;
                    if (Math.hypot(f.x - px, f.y - py) > 30f) continue;
                    float along = r.cum[i - 1] + tt * (r.cum[i] - r.cum[i - 1]);
                    if (along < d0 - 5f || along > d0 + reach) continue;   // behind, or beyond the window
                    if (along < bestAlong) { bestAlong = along; bestF = f; }
                }
            }
            if (bestF != null) {
                String label;
                if (bestF.type == RailFeatures.TUNNEL) {
                    label = bestF.name.isEmpty() ? "a tunnel" : bestF.name;
                    if (!label.toLowerCase().contains("tunnel")) label = label + " Tunnel";
                } else if (bestF.type == RailFeatures.JUNCTION) {
                    label = bestF.name;
                } else {
                    label = crossingLabel(bestF.name);
                }
                approach = "Approaching " + label + "  -  " + dist(bestAlong - d0);
            }
        }

        StringBuilder sb = new StringBuilder();
        if (approach != null) sb.append(approach).append("\n");
        if (next != null) {
            float toJ = Math.max(0f, r.cum[next.index] - d0);
            // "In 1.2 mi continue onto CGJ6 towards Preston" - the ELR we are on is
            // already read out at the foot of the map, so it is not repeated here
            sb.append("In ").append(dist(toJ))
                    .append(" continue onto ").append(next.toLine);
            if (!next.towards.isEmpty()) sb.append(" towards ").append(next.towards);
        }
        // the remaining distance is drawn as its own badge at the foot of the map, so it
        // is not repeated here
        return sb.toString().trim();
    }

    /** Just the remaining distance, e.g. "69.2 mi", or null when there is no route. */
    private String destinationLine() {
        RouteGraph.Route r = RouteHolder.route;
        if (r == null) return null;
        float[] proj = routeProjection();
        if (proj == null) return null;
        return dist(Math.max(0f, r.total - proj[1]));
    }

    /**
     * Call out the nearest station the route passes but the stopping pattern unticked,
     * once it is within a mile: "Approaching X   0.8 mi (not stopping)". This is the
     * counterpart of the crossing and junction approaches.
     */
    private String notStoppingApproach() {
        RouteGraph.Route r = RouteHolder.route;
        if (r == null) return null;
        float[] proj = routeProjection();
        if (proj == null) return null;
        float d0 = proj[1];
        String best = null;
        float bestAhead = Float.MAX_VALUE;
        for (RouteStop s : routeStops()) {
            if (!isSkippedStop(s.wpt)) continue;
            if (isAtStation(s.wpt)) continue;
            float ahead = s.alongM - d0;
            if (ahead <= 0f || ahead > STATION_APPROACH_M) continue;
            if (ahead < bestAhead) {
                bestAhead = ahead;
                best = s.wpt.name;
            }
        }
        return best == null ? null
                : "Approaching " + best + "   " + dist(bestAhead) + " (not stopping)";
    }

    private String dist(float metres) {
        if (pos != null && pos.unit == 1) {
            return metres >= 1000f ? String.format("%.1f km", metres / 1000f)
                    : String.format("%.0f m", metres);
        }
        float miles = metres / 1609.344f;
        if (miles < 0.19f) return String.format("%.0f yd", metres * 1.09361f);
        return String.format("%.1f mi", miles);
    }

    /** Names for the simulation type-ahead: stations, junctions and added locations. */
    /**
     * Suggestions for the simulation dialog, each with the line it is on and its mileage.
     *
     * <p>A station name is not unique: it can sit on two ELRs, one either side of a junction, and
     * the simulation needs the one on the right line. Showing only the name meant only one of
     * them could ever be picked. Every copy is listed now, labelled with its ELR and mileage, and
     * the label chosen is remembered so the exact place is used rather than the first match by
     * name.
     */
    private java.util.ArrayList<String> nameSuggestions(String q) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        String needle = q == null ? "" : q.trim().toLowerCase();
        suggestionPicks.clear();
        if (data == null || needle.isEmpty()) return out;
        java.util.ArrayList<String> exact = new java.util.ArrayList<>();
        java.util.ArrayList<String> byCode = new java.util.ArrayList<>();
        java.util.ArrayList<String> byName = new java.util.ArrayList<>();
        java.util.ArrayList<String> loose = new java.util.ArrayList<>();
        for (RailData.Wpt w : data.wpts) {
            if (w.name == null || w.name.isEmpty()) continue;
            String lower = w.name.toLowerCase();
            String crs = crsOf(w).toLowerCase();
            boolean nameHit = lower.contains(needle);
            boolean codeHit = !crs.isEmpty() && (crs.equals(needle) || crs.startsWith(needle));
            if (!nameHit && !codeHit) continue;
            String label = w.name;
            if (w.line != null && !w.line.isEmpty()) {
                label = label + "  \u00b7  " + w.line + " " + mileageShort(w.dist);
            }
            suggestionPicks.put(label, w);
            if (crs.equals(needle)) exact.add(label);
            else if (codeHit) byCode.add(label);
            else if (lower.startsWith(needle)) byName.add(label);
            else loose.add(label);
        }
        for (java.util.ArrayList<String> group : java.util.Arrays.asList(
                exact, byCode, byName, loose)) {
            for (String label : group) {
                if (!out.contains(label)) out.add(label);
                if (out.size() >= 20) return out;
            }
        }
        if (features != null && features.loaded) {
            for (RailFeatures.Feature f : features.items) {
                if (f.name.isEmpty()) continue;
                if (f.type != RailFeatures.JUNCTION && f.type != RailFeatures.SIGNAL_BOX) continue;
                if (!f.name.toLowerCase().contains(needle)) continue;
                String label = f.name + "  \u00b7  "
                        + (f.type == RailFeatures.JUNCTION ? "junction" : "signal box");
                RailData.Wpt fw = new RailData.Wpt();
                fw.name = f.name;
                fw.x = f.x;
                fw.y = f.y;
                fw.group = "G02";
                Locator.Pos lp = Locator.locateXY(data, f.x, f.y);
                fw.line = lp.valid ? lp.line : "";
                fw.dist = lp.valid ? lp.dist : 0f;
                suggestionPicks.put(label, fw);
                if (!out.contains(label)) out.add(label);
                if (out.size() >= 20) return out;
            }
        }
        return out;
    }

    /** Mileage for a suggestion label, kept short: 15.32 rather than 15.3200001. */
    private static String mileageShort(float dist) {
        return String.format(java.util.Locale.UK, "%.2f", dist);
    }

    /** The waypoint behind each suggestion label currently on offer. */
    private final java.util.HashMap<String, RailData.Wpt> suggestionPicks =
            new java.util.HashMap<>();

    /** "Tamworth [TAM]" -> "Tamworth" so the lookup matches by name. */
    private static String plainName(String s) {
        String v = s == null ? "" : s.trim();
        int b = v.indexOf('[');
        if (b > 0) v = v.substring(0, b).trim();
        return v;
    }

    /** The places chosen for a simulation, kept as places rather than as text. */
    private RailData.Wpt simFromWpt, simToWpt;

    /** Simulation setup: from, to, and whether to plan a route. */
    private void showSimulationDialog() {
        final float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * dp);

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        final android.widget.Button fromBtn = new android.widget.Button(this);
        fromBtn.setAllCaps(false);
        fromBtn.setText("From: your position");
        fromBtn.setOnClickListener(v -> showPlacePicker("Start from", w -> {
            simFromWpt = w;
            fromBtn.setText("From: " + placeLabel(w));
        }));
        box.addView(fromBtn);

        final android.widget.Button toBtn = new android.widget.Button(this);
        toBtn.setAllCaps(false);
        toBtn.setText("To: choose a place");
        toBtn.setOnClickListener(v -> showPlacePicker("Go to", w -> {
            simToWpt = w;
            toBtn.setText("To: " + placeLabel(w));
        }));
        box.addView(toBtn);

        final android.widget.CheckBox planBox = new android.widget.CheckBox(this);
        planBox.setText("Plan a route for the simulation");
        planBox.setChecked(true);
        box.addView(planBox);

        new android.app.AlertDialog.Builder(this)
                .setTitle("Simulate run")
                .setView(box)
                .setPositiveButton("Start", (d, w) -> {
                    if (simToWpt == null) {
                        showMessage("Choose where to finish");
                        return;
                    }
                    beginSimulation(simFromWpt, simToWpt, 0f, planBox.isChecked());
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** "Crewe [CRE]  ·  LEC5 36.42" — enough to tell two copies of a name apart. */
    private String placeLabel(RailData.Wpt w) {
        StringBuilder sb = new StringBuilder(w.name);
        if (w.line != null && !w.line.isEmpty()) {
            sb.append("  \u00b7  ").append(w.line).append(' ').append(mileageShort(w.dist));
        }
        return sb.toString();
    }

    /**
     * A searchable list of places, each with the line and mileage it is on.
     *
     * <p>A name alone is not enough: Crewe exists on several ELRs, and the simulation has to
     * start from the right one. Every copy is listed with its line and mileage, so the choice
     * is made by the person rather than guessed from the name.
     */
    private void showPlacePicker(String title, java.util.function.Consumer<RailData.Wpt> onPick) {
        final float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (14 * dp);

        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, 0);

        final android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("Type a station, junction or code");
        search.setSingleLine(true);
        box.addView(search);

        final android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        final android.widget.LinearLayout list = new android.widget.LinearLayout(this);
        list.setOrientation(android.widget.LinearLayout.VERTICAL);
        scroll.addView(list);
        android.widget.LinearLayout.LayoutParams slp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, (int) (360 * dp));
        box.addView(scroll, slp);

        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("Cancel", null)
                .create();

        final Runnable fill = new Runnable() {
            @Override
            public void run() {
                String q = search.getText().toString().trim().toLowerCase();
                list.removeAllViews();
                if (q.isEmpty()) {
                    android.widget.TextView hint = new android.widget.TextView(MainActivity.this);
                    hint.setText("Type to search. Each place is listed with the line it is on.");
                    hint.setTextColor(0xFF9AA1A8);
                    hint.setPadding(0, (int) (10 * dp), 0, 0);
                    list.addView(hint);
                    return;
                }
                if (data == null) return;
                int shown = 0;
                for (RailData.Wpt w : data.wpts) {
                    if (w.name == null || w.name.isEmpty()) continue;
                    String lower = w.name.toLowerCase();
                    String crs = crsOf(w).toLowerCase();
                    if (!lower.contains(q) && !crs.startsWith(q)) continue;
                    list.addView(pickRow(w, dialog, onPick));
                    if (++shown >= 60) break;
                }
                if (features != null && features.loaded) {
                    for (RailFeatures.Feature ft : features.items) {
                        if (ft.name.isEmpty() || shown >= 60) continue;
                        if (ft.type != RailFeatures.JUNCTION
                                && ft.type != RailFeatures.SIGNAL_BOX) continue;
                        if (!ft.name.toLowerCase().contains(q)) continue;
                        RailData.Wpt fw = new RailData.Wpt();
                        fw.name = ft.name;
                        fw.x = ft.x;
                        fw.y = ft.y;
                        fw.group = "G02";
                        Locator.Pos lp = Locator.locateXY(data, ft.x, ft.y);
                        fw.line = lp.valid ? lp.line : "";
                        fw.dist = lp.valid ? lp.dist : 0f;
                        list.addView(pickRow(fw, dialog, onPick));
                        shown++;
                    }
                }
                if (shown == 0) {
                    android.widget.TextView none = new android.widget.TextView(MainActivity.this);
                    none.setText("Nothing matches");
                    none.setTextColor(0xFF9AA1A8);
                    none.setPadding(0, (int) (10 * dp), 0, 0);
                    list.addView(none);
                }
            }
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { fill.run(); }
            public void afterTextChanged(android.text.Editable s) { }
        });
        dialog.setOnShowListener(d -> {
            fill.run();
            search.requestFocus();
        });
        dialog.show();
    }

    /** One tappable row of the picker: the name, then the line, mileage and kind beneath it. */
    private android.view.View pickRow(RailData.Wpt w, android.app.AlertDialog dialog,
                                      java.util.function.Consumer<RailData.Wpt> onPick) {
        final float dp = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.VERTICAL);
        row.setPadding(0, (int) (8 * dp), 0, (int) (8 * dp));

        android.widget.TextView name = new android.widget.TextView(this);
        name.setText(w.name);
        name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f);
        name.setTextColor(0xFFEDEFF2);
        row.addView(name);

        android.widget.TextView detail = new android.widget.TextView(this);
        StringBuilder sb = new StringBuilder();
        if (w.line != null && !w.line.isEmpty()) {
            sb.append(w.line).append("   ").append(mileageShort(w.dist));
        } else {
            sb.append("no line");
        }
        if (w.group != null && !w.group.isEmpty()) sb.append("   ").append(groupName(w.group));
        detail.setText(sb.toString());
        detail.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        detail.setTextColor(0xFF6B7178);
        row.addView(detail);

        row.setOnClickListener(v -> {
            onPick.accept(w);
            dialog.dismiss();
        });
        return row;
    }

    private static String groupName(String g) {
        if ("G01".equals(g)) return "station";
        if ("G02".equals(g)) return "junction";
        if ("G03".equals(g)) return "marker";
        return g;
    }

    /** Interpolate a point at a chainage on one line, or null if unavailable. */
    private float[] pointOnLine(String line, float chain) {
        if (data == null || line == null) return null;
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
            float lo = Math.min(p.start, p.end), hi = Math.max(p.start, p.end);
            if (chain < lo - 0.01f || chain > hi + 0.01f) continue;
            double want = (chain - p.start) / (p.end - p.start) * total;
            for (int i = 1; i < p.pts.size(); i++) {
                if (cum[i] >= want || i == p.pts.size() - 1) {
                    double seg = cum[i] - cum[i - 1];
                    double f = seg <= 0 ? 0 : (want - cum[i - 1]) / seg;
                    f = Math.max(0, Math.min(1, f));
                    RailData.Pt a = p.pts.get(i - 1), b = p.pts.get(i);
                    return new float[]{(float) (a.x + f * (b.x - a.x)),
                            (float) (a.y + f * (b.y - a.y))};
                }
            }
        }
        return null;
    }

    /** Flatten one line's parts into a single polyline with cumulative lengths. */
    private boolean buildSimPath(String line, float sx, float sy, float ex, float ey) {
        if (data == null || line == null) return false;
        java.util.ArrayList<RailData.Part> parts = new java.util.ArrayList<>();
        for (RailData.Part p : data.parts) {
            if (line.equals(p.line) && p.pts.size() >= 2) parts.add(p);
        }
        if (parts.isEmpty()) return false;
        parts.sort((a, b) -> Float.compare(a.start, b.start));
        java.util.ArrayList<Float> xs = new java.util.ArrayList<>();
        java.util.ArrayList<Float> ys = new java.util.ArrayList<>();
        for (RailData.Part p : parts) {
            for (RailData.Pt pt : p.pts) {
                if (!xs.isEmpty()) {
                    float lx = xs.get(xs.size() - 1), ly = ys.get(ys.size() - 1);
                    if (Math.hypot(pt.x - lx, pt.y - ly) < 1f) continue;
                }
                xs.add(pt.x);
                ys.add(pt.y);
            }
        }
        if (xs.size() < 2) return false;
        simPX = new float[xs.size()];
        simPY = new float[ys.size()];
        simPCum = new float[xs.size()];
        for (int i = 0; i < xs.size(); i++) {
            simPX[i] = xs.get(i);
            simPY[i] = ys.get(i);
            if (i > 0) simPCum[i] = simPCum[i - 1]
                    + (float) Math.hypot(simPX[i] - simPX[i - 1], simPY[i] - simPY[i - 1]);
        }
        simAlong = alongOf(sx, sy);
        simAlongEnd = alongOf(ex, ey);
        return simAlongEnd > simAlong + 1f;
    }

    /** Distance along the flattened polyline of the nearest point. */
    private float alongOf(float x, float y) {
        float best = Float.MAX_VALUE, bestAlong = 0f;
        for (int i = 1; i < simPX.length; i++) {
            float ax = simPX[i - 1], ay = simPY[i - 1];
            float bx = simPX[i], by = simPY[i];
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            float t = l2 <= 0 ? 0f : ((x - ax) * dx + (y - ay) * dy) / l2;
            t = Math.max(0f, Math.min(1f, t));
            float qx = ax + t * dx, qy = ay + t * dy;
            float d = (float) Math.hypot(x - qx, y - qy);
            if (d < best) {
                best = d;
                bestAlong = simPCum[i - 1] + t * (simPCum[i] - simPCum[i - 1]);
            }
        }
        return bestAlong;
    }

    /** Point at a distance along the flattened polyline. */
    private float[] pointAtAlong(float along) {
        if (simPX == null || along <= 0) return new float[]{simPX[0], simPY[0]};
        for (int i = 1; i < simPX.length; i++) {
            if (simPCum[i] >= along || i == simPX.length - 1) {
                float seg = simPCum[i] - simPCum[i - 1];
                float f = seg <= 0 ? 0f : (along - simPCum[i - 1]) / seg;
                f = Math.max(0f, Math.min(1f, f));
                return new float[]{simPX[i - 1] + f * (simPX[i] - simPX[i - 1]),
                        simPY[i - 1] + f * (simPY[i] - simPY[i - 1])};
            }
        }
        return new float[]{simPX[simPX.length - 1], simPY[simPY.length - 1]};
    }

    private void beginSimulation(RailData.Wpt fromWpt, RailData.Wpt toWpt, float mph,
                                 boolean planRoute) {
        if (data == null || RouteHolder.graph == null) {
            android.widget.Toast.makeText(this, "Network still loading",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (!RouteHolder.hasPos) {
            android.widget.Toast.makeText(this, "Waiting for a position",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        RailData.Wpt from = fromWpt;
        RailData.Wpt to = toWpt;
        if (to == null) {
            showMessage("No destination chosen");
            return;
        }

        float ax = from == null ? RouteHolder.simX : from.x;
        float ay = from == null ? RouteHolder.simY : from.y;

        stopSimulation();
        simMph = mph;
        simMps = mph * 0.44704f;
        simLever = 0f;
        simStraight = !planRoute;
        if (powerBrake != null) {
            powerBrake.setLever(0f);
            powerBrake.setVisibility(View.VISIBLE);
        }
        // a new run carries nothing over from where the train really is
        holdStation = null;
        noRouteHold = null;
        holdStopped = false;
        pisWelcomeRoute = null;
        pisApproachedStop = null;
        pisArrivedStop = null;
        // the whine goes with the run, starting from silence at 0 mph
        if (engineSound == null) engineSound = new EngineSound();
        engineSound.setState(0f, 0f);
        engineSound.start();

        if (planRoute) {
            RouteHolder.simulating = true;
            RouteHolder.simX = ax;
            RouteHolder.simY = ay;
            RouteHolder.snapshot();
            RouteHolder.destination = to;
            RouteHolder.vias.clear();
            simOwnedRoute = true;
            pendingSimMph = mph;
            buildRoute();
        } else {
            simOwnedRoute = false;
            RouteHolder.clearRoute();
            RouteHolder.simulating = true;
            RouteHolder.simX = ax;
            RouteHolder.simY = ay;
            simAx = ax;
            simAy = ay;
            simBx = to.x;
            simBy = to.y;
            simStraightLen = (float) Math.hypot(simBx - simAx, simBy - simAy);
            simStraightDist = 0f;
            // follow the railway rather than a straight cut across the formation
            Locator.Pos fromPos = Locator.locateXY(data, ax, ay);
            Locator.Pos toPos = Locator.locateXY(data, simBx, simBy);
            simLineName = null;
            if (fromPos.valid && fromPos.line != null
                    && buildSimPath(fromPos.line, ax, ay, simBx, simBy)) {
                simLineName = fromPos.line;
                simChainFrom = fromPos.dist;
                simChainTo = toPos.valid ? toPos.dist : fromPos.dist;
                simChainNow = fromPos.dist;
                android.util.Log.d("SimRun", "from=" + from.name + " [" + fromPos.line + "]"
                        + " to=" + to.name + " [" + (toPos.valid ? toPos.line : "?") + "]"
                        + " along " + simAlong + ".." + simAlongEnd
                        + " dest=" + to.x + "," + to.y);
            }
            // the single line only counts if it actually reaches the destination: where
            // an ELR ends at a junction its walk stops there even though the journey
            // continues, so fall through to the network path in that case
            if (simPX != null) {
                float[] endPt = pointAtAlong(simAlongEnd);
                float missBy = endPt == null ? Float.MAX_VALUE
                        : (float) Math.hypot(endPt[0] - simBx, endPt[1] - simBy);
                if (missBy > 200f) {
                    simPX = null;
                    simLineName = null;
                }
            }
            // a single ELR may end before the destination: walk the network path
            // across the line boundary, still without showing a planned route
            if (simLineName == null || simPX == null) {
                RouteGraph g0 = RouteHolder.graph;
                if (g0 != null) {
                    int aNode = g0.nearestNode(ax, ay);
                    int bNode = g0.nearestNode(simBx, simBy);
                    RouteGraph.Route rr = g0.routeAllowReversal(aNode, bNode);
                    if (rr == null) rr = g0.route(aNode, bNode);
                    if (rr != null && rr.nodes.length > 1 && rr.total > 1f) {
                        simPX = new float[rr.nodes.length];
                        simPY = new float[rr.nodes.length];
                        simPCum = new float[rr.nodes.length];
                        for (int i = 0; i < rr.nodes.length; i++) {
                            simPX[i] = g0.nodeX(rr.nodes[i]);
                            simPY[i] = g0.nodeY(rr.nodes[i]);
                            simPCum[i] = rr.cum[i];
                        }
                        simAlong = 0f;
                        simAlongEnd = rr.total;
                        simLineName = "network path";
                    }
                }
            }
            applyPosition(simAx, simAy);
            lastSimMs = 0L;
            simRunning = true;
            invalidateOptionsMenu();
            android.widget.Toast.makeText(this,
                    "Simulating - lever for power and brake",
                    android.widget.Toast.LENGTH_SHORT).show();
            simHandler.post(simTick);
        }
    }

    /** Called once the simulated route has been built. */
    private void startRouteSimulation() {
        final RouteGraph.Route r = RouteHolder.route;
        if (r == null) return;
        simStraight = false;
        simDist = 0f;
        lastSimMs = 0L;
        RouteHolder.simulating = true;
        simRunning = true;
        invalidateOptionsMenu();
        android.widget.Toast.makeText(this,
                "Simulating - lever for power and brake",
                android.widget.Toast.LENGTH_SHORT).show();
        simHandler.post(simTick);
    }

    /**
     * A route built to a location that has just been deleted must not survive it: the
     * destination name would keep appearing in the title and the guidance would keep
     * pointing at a place that is no longer on the map. A deleted via is simply dropped
     * and the route rebuilt through the rest.
     */
    private void dropDeletedFromRoute(RailData.Wpt gone) {
        if (gone == null) return;
        boolean wasDest = sameSpot(RouteHolder.destination, gone);
        boolean viaGone = false;
        for (int i = RouteHolder.vias.size() - 1; i >= 0; i--) {
            if (sameSpot(RouteHolder.vias.get(i), gone)) {
                RouteHolder.vias.remove(i);
                viaGone = true;
            }
        }
        if (wasDest) {
            clearRouteNow();
        } else if (viaGone && RouteHolder.destination != null) {
            RouteHolder.snapshot();
            buildRoute();
        }
    }

    /** Same place on the railway: identical chainage on the same line. */
    private boolean sameSpot(RailData.Wpt a, RailData.Wpt b) {
        if (a == null || b == null) return false;
        if (a == b) return true;
        if (Math.hypot(a.x - b.x, a.y - b.y) > 15f) return false;
        String an = a.name == null ? "" : a.name;
        String bn = b.name == null ? "" : b.name;
        return an.equalsIgnoreCase(bn);
    }

    /** Drop the live route and reset anything that showed it. */
    private void clearRouteNow() {
        RouteHolder.clearRoute();
        RouteHolder.vias.clear();
        RouteHolder.destination = null;
        skippedStops.clear();
        routeStopsCache = null;
        simOwnedRoute = false;
        mapView.setRoute(null, null);
        invalidateOptionsMenu();
        updateTitle();
        updateHeader();
    }

    private void stopSimulation() {
        stickyPick = null;
        stickyAlong = 0f;
        lastPickName = null;
        // the lever and the whine go with the run, whether or not the tick had started
        simLever = 0f;
        simMps = 0f;
        if (powerBrake != null) {
            powerBrake.setLever(0f);
            powerBrake.setVisibility(View.GONE);
        }
        if (engineSound != null) engineSound.stop();
        if (!simRunning) {
            RouteHolder.simulating = false;
            return;
        }
        simRunning = false;
        pendingSimMph = -1f;
        RouteHolder.simulating = false;
        simHandler.removeCallbacks(simTick);
        // the badge must not keep showing the fake speed once the run has ended,
        // and until a real fix reports one we no longer know whether we are stopped
        speedMps = 0f;
        haveSpeedFix = false;
        lastSimMs = 0L;
        updateSpeedOverlay();
        invalidateOptionsMenu();
        // a route plotted for the run goes with the run
        if (simOwnedRoute) {
            clearRouteNow();
        }
        // and the marker goes back to the real position rather than the simulated one
        if (lastFix != null && data != null) {
            onLocationChanged(lastFix);
        }
        lastHeaderMs = 0;
        lastHeaderX = Float.NaN;
        updateHeader();
        updateTitle();
        android.widget.Toast.makeText(this, "Simulation stopped",
                android.widget.Toast.LENGTH_SHORT).show();
    }

    private final Runnable simTick = new Runnable() {
        @Override
        public void run() {
            if (!simRunning) return;
            long now = android.os.SystemClock.elapsedRealtime();
            float dt = lastSimMs == 0L ? 0.05f : (now - lastSimMs) / 1000f;
            lastSimMs = now;
            if (dt > 0.5f) dt = 0.5f;                // do not leap after a pause
            // Power and brake, integrated the way a train gathers and loses speed: a
            // rise and fall over tens of seconds rather than an instant set speed.
            float accel;
            if (simLever > 0.03f) accel = -SIM_BRAKE_MPS2 * simLever;
            else if (simLever < -0.03f) accel = SIM_ACCEL_MPS2 * -simLever;
            else accel = -SIM_COAST_MPS2;
            simMps += accel * dt;
            if (simMps < 0f) simMps = 0f;
            if (simMps > SIM_MAX_MPS) simMps = SIM_MAX_MPS;
            simMph = simMps / 0.44704f;
            speedMps = simMps;
            if (engineSound != null) engineSound.setState(simMph, simLever);
            haveSpeedFix = true;   // the simulation's speed is authoritative for the run
            float step = speedMps * dt;

            if (simStraight) {
                if (simLineName != null && simPX != null) {
                    simAlong += step;
                    boolean done = simAlong >= simAlongEnd;
                    float[] pt = pointAtAlong(done ? simAlongEnd : simAlong);
                    applyPosition(pt[0], pt[1]);
                    if (done) {
                        android.util.Log.d("SimRun", "finished: along=" + simAlong
                                + " end=" + simAlongEnd);
                        stopSimulation();
                        return;
                    }
                    simHandler.postDelayed(this, 50);
                    return;
                }
                simStraightDist += step;
                float t = simStraightLen <= 0 ? 1f : simStraightDist / simStraightLen;
                if (t >= 1f) {
                    applyPosition(simBx, simBy);
                    stopSimulation();
                    return;
                }
                float sx2 = simAx + t * (simBx - simAx);
                float sy2 = simAy + t * (simBy - simAy);
                // a straight cut can pass between parallel tracks, so stick to the
                // line we started on rather than letting the snap jump sideways
                RouteGraph sg = RouteHolder.graph;
                if (sg != null && pos != null && pos.line != null) {
                    RouteGraph.Snap sn2 = sg.snapToNetworkOnLine(sx2, sy2, pos.line);
                    if (sn2 != null && sn2.offTrack <= 400f) {
                        sx2 = sn2.x;
                        sy2 = sn2.y;
                    }
                }
                applyPosition(sx2, sy2);
                simHandler.postDelayed(this, 50);
                return;
            }

            RouteGraph.Route r = RouteHolder.route;
            RouteGraph g = RouteHolder.graph;
            if (r == null || g == null) { stopSimulation(); return; }
            simDist += step;
            if (simDist >= r.total) {
                applyPosition(g.nodeX(r.nodes[r.nodes.length - 1]),
                        g.nodeY(r.nodes[r.nodes.length - 1]));
                stopSimulation();
                return;
            }
            int i = 1;
            while (i < r.nodes.length && r.cum[i] < simDist) i++;
            float x, y;
            if (i >= r.nodes.length) {
                x = g.nodeX(r.nodes[r.nodes.length - 1]);
                y = g.nodeY(r.nodes[r.nodes.length - 1]);
            } else {
                float c0 = r.cum[i - 1], c1 = r.cum[i];
                float t = c1 <= c0 ? 0f : (simDist - c0) / (c1 - c0);
                x = g.nodeX(r.nodes[i - 1]) + t * (g.nodeX(r.nodes[i]) - g.nodeX(r.nodes[i - 1]));
                y = g.nodeY(r.nodes[i - 1]) + t * (g.nodeY(r.nodes[i]) - g.nodeY(r.nodes[i - 1]));
            }
            applyPosition(x, y);
            simHandler.postDelayed(this, 50);
        }
    };

    /** Station by name fragment or CRS code. */
    private RailData.Wpt findStop(String q) {
        if (data == null || q == null || q.trim().isEmpty()) return null;
        String s = q.trim().toLowerCase();
        RailData.Wpt best = null;
        int bestRank = Integer.MAX_VALUE;
        for (RailData.Wpt w : data.wpts) {
            if (w.name == null || w.name.isEmpty()) continue;
            String lower = w.name.toLowerCase();
            String crs = crsOf(w).toLowerCase();
            int rank;
            if (!crs.isEmpty() && crs.equals(s)) rank = 0;
            else if (lower.equals(s)) rank = 1;
            else if (!crs.isEmpty() && crs.startsWith(s)) rank = 2;
            else if (lower.startsWith(s)) rank = 3;
            else if (lower.contains(s)) rank = 4;
            else continue;                       // must actually match something
            if (rank < bestRank) { bestRank = rank; best = w; }
        }
        return best;
    }

    /** "Weer Lane LC (UWC)" -> "Weer Lane Level Crossing". */
    private static String crossingLabel(String n) {
        if (n == null || n.trim().isEmpty()) return "a level crossing";
        String s = n.trim().replaceAll("\\s*\\([^)]*\\)\\s*$", "");
        s = s.replaceAll("\\s+LC$", " Level Crossing");
        if (!s.toLowerCase().contains("crossing")) s = s + " Level Crossing";
        return s;
    }

    private static String turnText(int deg) {
        int a = Math.abs(deg);
        String side = deg > 0 ? "right" : "left";
        if (a < 25) return "carry straight on";
        if (a < 135) return "bear " + side;
        return "turn " + side;
    }

    /** "in 1.4 miles" normally, counting down in yards inside a quarter mile. */
    /** Chainage as miles and yards, or as a decimal mileage. */
    private String mileageText(float miles) {
        // A mileage is never negative: every line starts at zero. Also catches -0.00.
        if (!(miles > 0f)) miles = 0f;
        if (prefs.getBoolean("decimalMiles", false)) {
            return String.format(java.util.Locale.UK, "%.2f miles", miles);
        }
        return Fmt.dist(miles, pos.unit, false);
    }

    private static String distancePhrase(float miles) {
        if (miles >= 0.25f) {
            return String.format(java.util.Locale.UK, "in %.1f miles", miles);
        }
        int yards = Math.round(miles * 1760f / 10f) * 10;
        if (yards < 10) yards = 10;
        return "in " + yards + " yds";
    }

    /**
     * Dataset junctions are often called "Connection to X"; where a named OSM junction
     * sits very close by, prefer its name everywhere the app shows the location.
     */
    private void applyOsmJunctionNames() {
        if (data == null || features == null || !features.loaded) return;
        int renamed = 0;
        for (RailData.Wpt w : data.wpts) {
            String nm = w.name == null ? "" : w.name.toLowerCase();
            if (!nm.startsWith("connection to")) continue;
            RailFeatures.Feature best = null;
            float bestD = 120f;
            for (RailFeatures.Feature f : features.items) {
                if (f.type != RailFeatures.JUNCTION || f.name.isEmpty()) continue;
                float d = (float) Math.hypot(f.x - w.x, f.y - w.y);
                if (d < bestD) { bestD = d; best = f; }
            }
            if (best != null) {
                w.name = best.name;
                renamed++;
            }
        }
        if (renamed > 0) {
            if (mapView != null) mapView.invalidate();
            if (lineView != null) lineView.invalidate();
        }
    }

    /**
     * Nearest named OSM feature ahead on the current line, within maxMiles.
     * Returns its display label and writes the distance in miles to out[0].
     */
    private String featureAhead(float maxMiles, float[] out) {
        if (features == null || !features.loaded || data == null) return null;
        if (pos == null || !pos.valid || pos.line == null || pos.line.isEmpty()) return null;
        RailFeatures.Feature best = null;
        float bestAhead = Float.MAX_VALUE;
        float window = Math.max(1200f, maxMiles * 1609.344f);
        for (RailFeatures.Feature f : features.items) {
            if (f.type != RailFeatures.JUNCTION && f.type != RailFeatures.SIGNAL_BOX) continue;
            if (f.name.isEmpty()) continue;
            if (Math.hypot(f.x - pos.x, f.y - pos.y) > window) continue;
            RouteGraph.Snap sn = RouteHolder.graph == null ? null
                    : RouteHolder.graph.snapToNetworkOnLine(f.x, f.y, pos.line);
            if (sn == null || sn.offTrack > 30f) continue;
            // the feature must actually belong to our line: if the nearest track overall
            // is a different one, it is somebody else's junction however close it sits
            // A junction is where lines meet, so which of them is digitised nearest
            // the junction point is down to a few metres. Ours is good enough when the
            // point lies right on our line too: Yarnfield and Searchlight Lane sit a few
            // metres nearer another ELR than ours, and were never announced.
            Locator.Pos own = Locator.locateXY(data, f.x, f.y);
            boolean ours = own.valid && pos.line.equals(own.line) && own.offset <= 30f;
            if (!ours) {
                Locator.Pos mine = Locator.locateXY(data, f.x, f.y, pos.line);
                ours = mine.valid && mine.offset <= SHARED_FEATURE_M;
            }
            if (!ours) continue;
            // and its mileage on OUR line: the nearest line's would be another ELR's
            Locator.Pos sp = Locator.locateXY(data, sn.x, sn.y, pos.line);
            if (!sp.valid) continue;
            float ahead = sp.dist - pos.dist;
            if (!facingIncreasing()) ahead = -ahead;
            if (ahead < 0.01f || ahead > maxMiles) continue;
            if (ahead < bestAhead) {
                bestAhead = ahead;
                best = f;
            }
        }
        if (best == null) return null;
        if (out != null && out.length > 0) out[0] = bestAhead;
        return best.name;
    }

    /**
     * Nearest junction or level crossing ahead on the current line, using only our
     * position and heading - so it works with no route planned, in the real world
     * or in a simulation.
     */
    /**
     * Tunnel we are inside, or null. Only while GPS is lost: a tunnel is exactly
     * where fixes stop, and the estimate is what tells us we have reached one.
     */
    private static String tunnelLabel(RailFeatures.Feature f) {
        String label = f.name.isEmpty() ? "a tunnel" : f.name;
        if (!label.toLowerCase().contains("tunnel")) label = label + " Tunnel";
        return label;
    }

    /** Fallback: a tunnel marker right next to the estimated position. */
    private String tunnelProximityName() {
        if (features == null || !features.loaded || pos == null || !pos.valid) return null;
        RailFeatures.Feature best = null;
        float bestD = IN_TUNNEL_RADIUS_M;
        for (RailFeatures.Feature f : features.items) {
            if (f.type != RailFeatures.TUNNEL) continue;
            float d = (float) Math.hypot(f.x - pos.x, f.y - pos.y);
            if (d < bestD) {
                bestD = d;
                best = f;
            }
        }
        return best == null ? null : tunnelLabel(best);
    }

    /**
     * Tunnel marker on the ELR we are on, within the arming window ahead or just
     * behind. Once one of these is in range, a loss of GPS means we are in it.
     *
     * <p>Called once per real fix: snapping every tunnel to the network is far too
     * expensive to repeat per frame, and the window does not change that quickly.
     */
    private RailFeatures.Feature tunnelAheadOnLine() {
        if (features == null || !features.loaded || data == null) return null;
        if (pos == null || !pos.valid || pos.line == null || pos.line.isEmpty()) return null;
        float reach = TUNNEL_ARM_AHEAD_M + 200f;
        RailFeatures.Feature best = null;
        float bestAhead = Float.MAX_VALUE;
        for (RailFeatures.Feature f : features.items) {
            if (f.type != RailFeatures.TUNNEL) continue;
            if ((float) Math.hypot(f.x - pos.x, f.y - pos.y) > reach) continue;
            Locator.Pos own = Locator.locateXY(data, f.x, f.y);
            if (!own.valid || !pos.line.equals(own.line) || own.offset > 30f) continue;
            float ahead = own.dist - pos.dist;
            if (!facingIncreasing()) ahead = -ahead;
            if (ahead > TUNNEL_ARM_AHEAD_M || ahead < -TUNNEL_ARM_BEHIND_M) continue;
            if (ahead < bestAhead) {
                bestAhead = ahead;
                best = f;
            }
        }
        return best;
    }

    /** Tunnel we are inside, or null. */
    private String tunnelNow() {
        return gpsLost ? inTunnelName : null;
    }

    /**
     * Track the station whose approach call should stay on screen. The hold starts inside
     * the mile approach, and ends 200 m beyond the station, or as soon as the train has
     * stopped there and begun moving again.
     */
    private void updateApproachHold(RailData.Wpt next, float metresAhead) {
        if (holdStation != null && holdLine != null && pos != null
                && pos.line != null && !holdLine.equals(pos.line)) {
            android.util.Log.d("NextDbg", "hold dropped " + holdStation.name
                    + " (line changed " + holdLine + " -> " + pos.line + ")");
            holdStation = null;
            holdDistMi = Float.MAX_VALUE;
        }
        if (holdStation != null) {
            if (holdStopped && effectiveSpeedMps() > STOPPED_MPS) {
                holdStation = null;               // stopped there, now on the move again
                return;
            }
            // Straight-line distance, not chainage. A simulated run - or any jump - leaves
            // the along-route bookkeeping describing the old route, and the hold then stuck
            // on a station hundreds of miles away, announcing it over the simulation.
            if (pos != null && pos.valid) {
                float away = (float) Math.hypot(holdStation.x - pos.x, holdStation.y - pos.y);
                if (away > 5000f || (holdApproachStraightM != Float.MAX_VALUE
                        && away > holdApproachStraightM + 150f)) {
                    android.util.Log.d("NextDbg", "hold dropped " + holdStation.name
                            + " (receding: " + Math.round(away) + " m from "
                            + Math.round(holdApproachStraightM) + " m)");
                    holdStation = null;
                    holdApproachStraightM = Float.MAX_VALUE;
                    return;
                }
            }
            float along = metresAlongRoute();
            if (!Float.isNaN(along)) {
                if (along - holdAlongM > 200f) {
                    android.util.Log.d("NextDbg", "hold released (route past)");
                    holdStation = null;
                    return;
                }
            } else if (holdDistMi != Float.MAX_VALUE && pos != null && pos.valid) {
                // No route: metres along it are unknown, so release on chainage progress
                // instead. Without this the hold never expired and the badge sat on the
                // station we had left while the train passed others.
                float passed = (pos.dist - holdDistMi) * (facingIncreasing() ? 1f : -1f);
                if (passed * 1609.344f > 200f) {
                    android.util.Log.d("NextDbg", "hold released (chainage passed by "
                            + Math.round(passed * 1609.344f) + " m)");
                    holdStation = null;
                    return;
                }
            }
        }
        if (holdStation == null && next != null && metresAhead > 0f
                && metresAhead <= STATION_APPROACH_M
                && !isAtStation(next)
                && (RouteHolder.route == null || !isSkippedStop(next))) {
            holdStation = next;
            float along = metresAlongRoute();
            float ahead = RouteHolder.route == null ? metresAhead : nextStationAlongM;
            holdAlongM = Float.isNaN(along) ? ahead : along + ahead;
            if (Float.isNaN(along)) {
                holdDistMi = pos != null ? pos.dist + (ahead / 1609.344f) * (facingIncreasing() ? 1f : -1f)
                        : Float.MAX_VALUE;
            } else if (pos != null) {
                holdDistMi = pos.dist + (ahead / 1609.344f) * (facingIncreasing() ? 1f : -1f);
            }
            holdStopped = false;
            holdLine = pos != null ? pos.line : null;
            holdApproachStraightM = (pos != null && pos.valid)
                    ? (float) Math.hypot(next.x - pos.x, next.y - pos.y) : Float.MAX_VALUE;
            android.util.Log.d("NextDbg", "hold " + next.name + " ahead="
                    + Math.round(ahead) + (RouteHolder.route == null ? " (chainage)" : " (route)"));
        }
    }

    /**
     * "Next: ..." for the nearest station further along the line we are on, skipping
     * anything within {@code minAheadM} so the platform we are standing at is not named.
     */
    /**
     * "Next: ..." measured along the route, so the figure comes from the same projection
     * as the approach call. Reading it off the chainage instead gave a different number
     * for the same pair of stations, and the display jumped when the two swapped over.
     */
    private String nextStopOnward(float minAheadM) {
        if (RouteHolder.route != null) {
            float now = metresAlongRoute();
            RouteStop best = null;
            for (RouteStop s : routeStops()) {
                if (s.wpt == null || isSkippedStop(s.wpt)) continue;
                if (!Float.isNaN(now) && s.alongM <= now + minAheadM) continue;
                if (best == null || s.alongM < best.alongM) best = s;
            }
            if (best != null && !Float.isNaN(now)) {
                float m = best.alongM - now;
                android.util.Log.d("NextDbg", "onward " + best.wpt.name
                        + " along=" + Math.round(best.alongM) + " now=" + Math.round(now)
                        + " ahead=" + Math.round(m) + " (route)");
                return "Next: " + best.wpt.name + "   " + dist(m);
            }
        }
        String line = nextStationBeyond(minAheadM);
        android.util.Log.d("NextDbg", "onward (line) " + line);
        return line;
    }

    private String nextStationBeyond(float minAheadM) {
        RailData.Wpt w = nextStationWptBeyond(minAheadM);
        if (w == null) return null;
        float m = (w.dist - pos.dist) * 1609.344f * (facingIncreasing() ? 1f : -1f);
        return "Next: " + w.name + "   " + dist(Math.abs(m));
    }

    /** The nearest station on this line further along the track than {@code minAheadM}. */
    private RailData.Wpt nextStationWptBeyond(float minAheadM) {
        if (data == null || pos == null || !pos.valid || pos.line == null) return null;
        java.util.ArrayList<RailData.Wpt> list = data.byLine.get(pos.line);
        if (list == null) return null;
        RailData.Wpt best = null;
        float bestM = Float.MAX_VALUE;
        for (RailData.Wpt w : list) {
            if (!"G01".equals(w.group)) continue;
            float m = (w.dist - pos.dist) * 1609.344f * (facingIncreasing() ? 1f : -1f);
            if (m < minAheadM) continue;
            if (m < bestM) {
                bestM = m;
                best = w;
            }
        }
        if (best == null || bestM > 40f * 1609.344f) return null;
        return best;
    }

    /**
     * Passenger announcements, driven from the same values the badges use so the two can
     * never disagree. Each call is made once per event: the welcome once per route, the
     * approach once per station, the arrival once per station.
     */
    /**
     * Name the individual road the train is on, for the badge above the ELR readout.
     *
     * <p>Up and down are separate tracks in the model, so on a plain double line this says
     * which of them the fix is nearest. Where the fix cannot separate two roads - a station
     * throat, or two lines converging - the badge is hidden rather than guessing.
     */
    /**
     * "Calibrate line": the driver says which road we are on, and from then on the picker
     * asks about the point that puts us on it.
     *
     * <p>The choices are the running lines actually alongside, leftmost first as seen
     * facing the way we are going - the same order the driver sees out of the window - so a
     * choice is a track, not a name to be looked for. The offset is measured from the raw
     * pick point, so calibrating again replaces the old offset rather than adding to it.
     */
    private void showCalibrateLine() {
        float hdg = currentHeading();
        if (pos == null || !pos.valid || Float.isNaN(pickX) || Float.isNaN(hdg)) {
            android.widget.Toast.makeText(this,
                    "Needs a GPS fix and a direction of travel first",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        final java.util.List<TrackDetail.FormationRoad> roads =
                mapView.formationAt(pickX, pickY, hdg);
        if (roads.isEmpty()) {
            android.widget.Toast.makeText(this, "No track detail here to calibrate against",
                    android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        int n = roads.size();
        String[] labels = new String[n];
        for (int i = 0; i < n; i++) {
            String where = n == 1 ? "only line"
                    : i == 0 ? "leftmost"
                    : i == n - 1 ? "rightmost"
                    : ordinal(i + 1) + " from left";
            String now = roads.get(i).name.equals(roadNow) ? "   ← shown now" : "";
            labels[i] = roads.get(i).name + "   (" + where + ")" + now;
        }
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this)
                .setTitle("Which line are you on?")
                .setItems(labels, (d, which) -> applyCalibration(roads.get(which)))
                .setNegativeButton("Cancel", null);
        if (!Float.isNaN(calibAcross)) {
            b.setNeutralButton("Clear calibration", (d, w) -> {
                calibAcross = Float.NaN;
                android.util.Log.d("RoadDbg", "calibration cleared");
                android.widget.Toast.makeText(this, "Calibration cleared",
                        android.widget.Toast.LENGTH_SHORT).show();
            });
        }
        b.show();
    }

    private static String ordinal(int k) {
        switch (k) {
            case 2: return "2nd";
            case 3: return "3rd";
            default: return k + "th";
        }
    }

    private void applyCalibration(TrackDetail.FormationRoad road) {
        calibAcross = road.across;
        roadNow = road.name;
        roadVotes.clear();
        for (int i = 0; i < ROAD_VOTES; i++) roadVotes.addLast(road.name);
        roadMisses = 0;
        mapView.setTrackLine(road.name);
        android.util.Log.d("RoadDbg", "calibrated onto " + road.name + ": offset "
                + Math.round(road.across * 10f) / 10f + " m left of travel");
        String msg = "Calibrated: " + road.name;
        if (Math.abs(road.across) > 8f) {
            msg += " (the GPS is " + Math.round(Math.abs(road.across))
                    + " m out here - recalibrate if it drifts)";
        }
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show();
        updateTrackLine();
    }

    private void updateTrackLine() {
        if (mapView == null) return;
        if (pos == null || !pos.valid) {
            mapView.setTrackLine(null);
            roadNow = null;
            roadOffX = roadOffY = 0f;
            return;
        }

        // The search radius follows the fix's own accuracy, but never so tight that the far
        // road of a four-track formation - or a fix that has drifted to one side - falls
        // outside it. At 15 m with a 14 m offset the lookup dropped out intermittently and
        // the badge blinked off with it.
        // The fix is a few metres from the rails, so this can be tight. It was widened to
        // 30-45 m on the mistaken belief that the train sat fifteen metres off the track,
        // when the fifteen metres was the gap to the ELR centre line.
        // Wide enough that BOTH roads of a double line are always in the candidate set: they
        // are three metres apart, and when only one of them lands inside the radius the
        // left-hand rule never runs and the single candidate wins by default - which is how
        // the Up line kept being named from a train standing on the Down.
        // The two roads of a double line are three metres apart, but the model's own
        // polylines are coarse - a handful of vertices across hundreds of metres - so at any
        // given point one of them can sit twenty metres from the rails. The radius has to be
        // wide enough that BOTH are candidates, or the left-hand rule never runs and a single
        // neighbour wins by default.
        // Tight, because the query point is the fix itself now, a few metres from the rails.
        // Wide enough for both roads of a double line plus the width of a four-track
        // formation; narrow enough to leave out the other vintages of the data lying twenty
        // metres away, which were being read as roads of their own and changing the answer
        // from one fix to the next.
        float radius = 14f;
        if (lastFix != null && lastFix.hasAccuracy()) {
            radius = Math.max(11f, Math.min(20f, lastFix.getAccuracy() * 1.5f));
        }
        float[] onRoad = new float[2];
        // The fix itself, not the matched point. Matching snaps to the ELR centre line,
        // which on a two-track railway is halfway between the roads - the one place that
        // cannot tell them apart. The eased point is used, not the raw one: a single fix a
        // few metres off would otherwise switch the badge to a neighbouring road and back.
        // The FIX, not the matched point. Matching puts the train on the ELR line, which at a
        // station can be ten metres or more from the rails themselves - the line runs between
        // the platforms - so asking about the matched point measures the gap to a digitised
        // centre line and calls it the distance to the track.
        float roadX = Float.isNaN(pickX) ? pos.x : pickX;
        float roadY = Float.isNaN(pickY) ? pos.y : pickY;
        // A calibration says how far, sideways, the fix sits from the road we are really on:
        // the phone at the driver's seat rather than mid-cab, plus whatever the GPS and the
        // track geometry are out by here. Ask about that point instead of the fix.
        float calHdg = currentHeading();
        if (!Float.isNaN(calibAcross) && !Float.isNaN(calHdg)) {
            double th = Math.toRadians(calHdg);
            roadX += calibAcross * (float) -Math.cos(th);     // left of travel
            roadY += calibAcross * (float) Math.sin(th);
        }
        // The direction of travel separates two tracks a fix cannot: Britain runs on the
        // left, so of two roads running together the left-hand one is ours.
        String name = mapView.trackNameUnder(roadX, roadY, radius, onRoad,
                currentHeading(), roadNow,
                effectiveSpeedMps() > 3.0f);

        if (name != null) {
            roadVotes.addLast(name);
            while (roadVotes.size() > ROAD_VOTES) roadVotes.removeFirst();
        } else if (!roadVotes.isEmpty() && roadVotes.size() > 3) {
            roadVotes.removeFirst();        // let a stale answer age out while we are unsure
        }

        // The road to show is the one the recent fixes agree on.
        String winner = null;
        int best = 0;
        java.util.HashMap<String, Integer> counts = new java.util.HashMap<>();
        for (String v : roadVotes) {
            Integer n = counts.get(v);
            n = n == null ? 1 : n + 1;
            counts.put(v, n);
            if (n > best) {
                best = n;
                winner = v;
            }
        }
        // Two fixes out of four is agreement enough; requiring three made the badge blink
        // off whenever one fix in the window had nothing to add.
        if (winner != null && best < 2) winner = null;   // not yet a majority
        // And a road that has just gone quiet keeps its place for a few fixes: tracks do
        // not end at a bridge, but the lookup stops answering under one.
        if (winner == null) {
            roadMisses++;
            if (roadNow != null && roadMisses <= ROAD_MISSES_BEFORE_CLEAR) winner = roadNow;
        } else {
            roadMisses = 0;
        }
        if (winner == null ? roadNow != null : !winner.equals(roadNow)) {
            android.util.Log.d("RoadDbg", "road " + winner
                    + " (" + best + "/" + roadVotes.size() + " votes, fix asked "
                    + Math.round(radius) + " m)");
        }
        mapView.setTrackLine(winner);
        roadNow = winner;

        if (name != null && name.equals(winner)) {
            // Put the arrow ON the road, not near it: from the point the arrow is drawn at to
            // the nearest point on the chosen rails. On a single or double line that choice
            // is made by the left-hand rule and is certain, so the arrow is pinned to it -
            // which is what stops it wandering about the map.
            float baseX = Float.isNaN(drawnX) ? pos.x : drawnX;
            float baseY = Float.isNaN(drawnY) ? pos.y : drawnY;

            float ox = onRoad[0] - baseX;
            float oy = onRoad[1] - baseY;
            // Sideways only. The nearest point on the road slides along it whenever the
            // match updates, and carrying that along-track part moved the arrow backwards
            // and forwards every fix - which is what was seen. Lateral snapping puts it on
            // the right rails and cannot move it up or down the track.
            float hh = currentHeading();
            if (Float.isNaN(hh)) hh = pos.bearing;
            if (!Float.isNaN(hh)) {
                double th = Math.toRadians(hh);
                float fwdX = (float) Math.sin(th), fwdY = (float) Math.cos(th);
                float along = ox * fwdX + oy * fwdY;
                ox -= along * fwdX;
                oy -= along * fwdY;
            }
            // The fix itself jitters by a metre or two, and following that every second
            // made the arrow shuffle sideways. The target is smoothed over a couple of
            // seconds; stepMarkerOffset then eases onto the smoothed value.
            long nowOff = android.os.SystemClock.elapsedRealtime();
            if (Float.isNaN(roadOffSX) || Float.isNaN(roadOffSY)) {
                roadOffSX = ox;
                roadOffSY = oy;
            } else {
                float dtOff = Math.max(0.05f, Math.min(5f, (nowOff - roadOffMs) / 1000f));
                float a = 1f - (float) Math.exp(-dtOff / 2.0f);
                if (Math.hypot(ox - roadOffSX, oy - roadOffSY) > 12f) {
                    roadOffSX = ox;         // the road really did change, or the match moved
                    roadOffSY = oy;
                } else {
                    roadOffSX += (ox - roadOffSX) * a;
                    roadOffSY += (oy - roadOffSY) * a;
                }
            }
            roadOffMs = nowOff;
            roadOffX = roadOffSX;
            roadOffY = roadOffSY;
            float d = (float) Math.hypot(roadOffX, roadOffY);
            // When the road was chosen by hand the offset is the whole point: it is how the
            // arrow gets onto the track the driver pointed at. The model's records are coarse,
            // so that can be twenty metres or more, and capping it at 15 threw the correction
            // away and left the arrow exactly where it was.
            float cap = 15f;
            if (d > cap) {
                roadOffX = roadOffY = 0f;
                d = 0f;
            }
            if (d >= 1.5f) {
                android.util.Log.d("RoadDbg", "snapped " + Math.round(roadOffX) + ","
                        + Math.round(roadOffY) + " m onto " + name
                        + " (" + Math.round(d) + " m from the line)");
            }
        } else if (winner == null) {
            // no road is agreed on: put the marker back on the line rather than leave it
            // offset towards a track we can no longer name
            roadOffX = roadOffY = 0f;
            roadOffSX = roadOffSY = 0f;
        }
    }

    /**
     * Smooth the sideways offset between the fix and the matched point.
     *
     * <p>The arrow rides the dead-reckoned position, which moves every frame; this is the
     * few metres that put it on the road it is really on rather than on the centre line. Only
     * the sideways part is used: carrying the along-track part as a fixed vector dragged the
     * arrow off the rails as the railway curved, and then the next fix snapped it back.
     */
    /**
     * The point the line picker asks about: the fix, averaged over a few seconds.
     *
     * <p>Not the matched point, which sits on the ELR centre line and can be ten metres from
     * the rails, and not the raw fix either, which at a station can jump ten metres between
     * fixes and made a two-road decision flip back and forth.
     */
    private void updatePickPoint(float fx, float fy) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (Float.isNaN(pickX) || Float.isNaN(pickY)) {
            pickX = fx;
            pickY = fy;
            pickMs = now;
            return;
        }
        float dt = Math.max(0.05f, Math.min(5f, (now - pickMs) / 1000f));
        float a = 1f - (float) Math.exp(-dt / 3.0f);
        if (Math.hypot(fx - pickX, fy - pickY) > 80f) {
            pickX = fx;                        // a jump, not scatter
            pickY = fy;
        } else {
            pickX += (fx - pickX) * a;
            pickY += (fy - pickY) * a;
        }
        pickMs = now;
    }

    private void updateArrowOffset(float fx, float fy) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (pos == null || !pos.valid) return;
        float h0 = currentHeading();
        if (Float.isNaN(h0)) h0 = pos.bearing;
        if (Float.isNaN(h0)) return;
        double th = Math.toRadians(h0);
        float fwdX = (float) Math.sin(th), fwdY = (float) Math.cos(th);
        float ox = fx - pos.x, oy = fy - pos.y;
        float across = -ox * fwdY + oy * fwdX;         // positive is to the left of travel
        across = Math.max(-30f, Math.min(30f, across));
        if (Float.isNaN(arrowAcross)) {
            arrowAcross = across;
            arrowOffMs = now;
            return;
        }
        float dt = Math.max(0.05f, Math.min(3f, (now - arrowOffMs) / 1000f));
        float alpha = 1f - (float) Math.exp(-dt / 1.5f);
        if (Math.abs(across - arrowAcross) > 40f) {
            arrowAcross = across;              // a new match, not a wobble
        } else {
            arrowAcross += (across - arrowAcross) * alpha;
        }
        arrowOffMs = now;
    }

    /**
     * Turn the heading round by 180 degrees.
     *
     * <p>For a train that has changed ends: at a stand the heading is frozen, and this says
     * which way it is now facing. Moving off puts the heading back under the direction of
     * travel, so it only means anything while stopped.
     */
    /**
     * The heading the map is actually drawn with, including the 180 button.
     *
     * <p>The badges have to use this rather than the raw travel bearing, or a flipped
     * heading leaves them naming a station as "behind" when the map now shows it ahead.
     */
    /**
     * Which way along the chainage we are facing: true when mileage increases ahead.
     *
     * <p>The 180 button turns this round with the heading. Everything that decides what is
     * "ahead" - the next station, the approaching crossing, the tunnel warning, the finish
     * mark - has to use this rather than the raw mileage direction, or a flipped heading
     * leaves them all pointing the way we arrived.
     */
    private boolean facingIncreasing() {
        return manualFlip != lastIncreasing;
    }

    private float mapHeading() {
        if (Float.isNaN(smoothBearing)) return Float.NaN;
        boolean forward = manualFlip != lastIncreasing;
        float b = forward ? smoothBearing : smoothBearing + 180f;
        return ((b % 360f) + 360f) % 360f;
    }

    private void flipHeading() {
        if (mapView == null) return;
        if (effectiveSpeedMps() > 2.0f) {
            android.widget.Toast.makeText(this, "Only when stopped",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        manualFlip = !manualFlip;
        if (!Float.isNaN(smoothBearing)) {
            boolean forward = manualFlip != lastIncreasing;
            mapView.setBearing(forward ? smoothBearing : smoothBearing + 180f);
        }
        android.util.Log.d("HeadingDbg", "heading turned by hand: manualFlip=" + manualFlip);
        updateHeader();          // the badges follow the new direction at once
        if (markRunning) showMarkLine();   // and so does the finish line
    }

    /** Ease the drawn marker towards the track, so it does not jump when the road changes. */
    private void stepMarkerOffset() {
        if (mapView == null) return;
        float k = 0.18f;
        markerOffX += (roadOffX - markerOffX) * k;
        markerOffY += (roadOffY - markerOffY) * k;
        if (Math.abs(markerOffX - roadOffX) < 0.2f) markerOffX = roadOffX;
        if (Math.abs(markerOffY - roadOffY) < 0.2f) markerOffY = roadOffY;
        mapView.setMarkerOffset(markerOffX, markerOffY);
    }

    private void updatePis(RailData.Wpt next, float metresAhead, String atStation) {
        if (!pisEnabled || pis == null) return;
        // Nothing is marked as announced until the engine is actually up. It is built
        // asynchronously, so turning PIS on while standing at a platform used to spend the
        // welcome announcement on an engine that could not speak yet.
        if (!announcerReady()) return;
        // An announcement already playing must finish: a new utterance flushes the old one,
        // and the welcome is long enough that an approach call a second into it would cut it
        // off mid-sentence.
        if (announcing()) return;
        RouteGraph.Route r = RouteHolder.route;
        if (r == null || RouteHolder.destination == null) {
            pisWelcomeRoute = null;
            pisApproachedStop = null;
            pisArrivedStop = null;
            return;
        }
        String dest = speechName(RouteHolder.destination.name);

        // The welcome owed to a PIS switched on away from a platform: spoken once the train
        // has stopped at the first station, as the next thing said.
        if (pisWelcomeAgainPending) {
            if (announce(welcomeText(dest))) {
                pisWelcomeAgainPending = false;
                android.util.Log.d("PisDbg", "welcome repeated at the first station");
            }
            return;
        }
        // 1. aboard, once per route, at the start of it - or straight away when PIS has just
        // been switched on, with wherever the train is now standing treated as the origin
        String routeKey = dest + "|" + Math.round(r.total);
        if (pisPendingWelcome) {
            if (announce(welcomeText(dest))) {
                pisPendingWelcome = false;
                pisWelcomeRoute = routeKey;
            }
            return;                 // nothing else until the departure call is out
        }
        if (!routeKey.equals(pisWelcomeRoute)) {
            // a different route: forget what was called on the last one
            pisApproachedStop = null;
            pisArrivedStop = null;
            // A new route gets a welcome, wherever the train happens to be when it is set:
            // the route is the thing that changed, and the announcement belongs to it. It
            // used to require standing at a platform or being within three miles of the
            // start, which is why setting a route from the far end of one produced no
            // welcome at all.
            if (announce(welcomeText(dest))) {
                // marked only once the engine has accepted it; a refusal is retried on the
                // next update rather than being lost
                pisWelcomeRoute = routeKey;
                android.util.Log.d("PisDbg", "welcome for the new route to " + dest);
            }
        }

        // 1b. the pattern or the destination has been changed under us
        if (announcePatternChange(dest, routeKey, metresAlongRoute())) {
            return;                     // let the change call finish before anything else
        }

        // The platform we are standing at, remembered so the next call can wait until the
        // train is clear of it. Two stations a few chains apart would otherwise announce the
        // second while still standing at the first.
        if (atStationWpt != null) {
            pisLastStation = atStationWpt;
        } else {
            // Left the platform without the call landing (moved off before the wait was
            // up): clear the pending station, or a later stop at the same place would
            // reuse its old timer and call out at once.
            pisArrivalPending = null;
        }
        boolean clearOfLastStation = true;
        if (pisLastStation != null && pos != null && pos.valid) {
            clearOfLastStation = Math.hypot(pisLastStation.x - pos.x,
                    pisLastStation.y - pos.y) > 200f;
        }

        // 2. approach call as the badge appears, for stops on the pattern only
        if (clearOfLastStation && holdStation != null && !isSkippedStop(holdStation)
                && !sameName(holdStation.name, pisApproachedStop)) {
            String nm = speechName(holdStation.name);
            boolean spoken = isDestinationStation(holdStation)
                    ? announce("We are now approaching, " + nm
                            + ", which is our final stop. Thank you for travelling with us.")
                    : announce("We are now approaching, " + nm + ".");
            if (spoken) pisApproachedStop = holdStation.name;   // otherwise retried
        }

        // 3. arrival call, once per station - but never at the start of the route, where
        // the origin is the station the train is standing in rather than one it calls at.
        // It also flushed the welcome mid-sentence, since a new utterance cuts off the one
        // being spoken.
        // a station the pattern does not call at gets no arrival call: the train may
        // stand there (a signal, a pathing stop) but it is not a stop for the passenger
        if (atStationWpt != null
                && !sameName(atStationWpt.name, pisArrivedStop)) {
            if (!isPatternStop(atStationWpt)) {
                android.util.Log.d("PisDbg", "no arrival call at " + atStationWpt.name
                        + " (not a booked stop)");
                pisArrivedStop = atStationWpt.name;
                pisArrivalPending = null;
            }
        }
        // The pending arrival is held against the STATION rather than requiring the
        // "at station" flag to stay true. That flag drops out the moment the speedo
        // reads above walking pace, so a train standing with 1-2 mph showing kept
        // resetting the timer and the call never came.
        long nowAtStation = android.os.SystemClock.elapsedRealtime();
        if (atStationWpt != null && isPatternStop(atStationWpt)) {
            if (pisArrivalPending == null
                    || !sameName(pisArrivalPending.name, atStationWpt.name)) {
                pisArrivalPending = atStationWpt;
                pisArrivalPendingMs = nowAtStation;
                pisMovingOffSinceMs = 0L;
                android.util.Log.d("PisDbg", "arrival pending at " + atStationWpt.name
                        + " (badge shown)");
            }
        } else if (pisArrivalPending != null && pos != null && pos.valid) {
            // Hold the countdown while the train is still standing at the station. The
            // badge drops out the moment the speedo reads above walking pace, and a fix
            // that flickers to 3 m/s while the train is stationary used to wipe the timer
            // every few seconds, so the call never came. Movement now has to persist, or
            // the train has to actually leave.
            float away = (float) Math.hypot(pisArrivalPending.x - pos.x,
                    pisArrivalPending.y - pos.y);
            boolean moving = effectiveSpeedMps() > 3f && away > 60f;
            if (moving) {
                if (pisMovingOffSinceMs == 0L) pisMovingOffSinceMs = nowAtStation;
            } else {
                pisMovingOffSinceMs = 0L;
            }
            if (away > 150f
                    || (pisMovingOffSinceMs > 0L && nowAtStation - pisMovingOffSinceMs > 2000L)) {
                android.util.Log.d("PisDbg", "arrival pending dropped at "
                        + pisArrivalPending.name + " (" + Math.round(away) + " m away)");
                pisArrivalPending = null;             // properly on the move again
                pisMovingOffSinceMs = 0L;
            }
        }
        if (pisArrivalPending != null && isPatternStop(pisArrivalPending)
                && !sameName(pisArrivalPending.name, pisArrivedStop)) {
            RailData.Wpt atStationWpt = pisArrivalPending;
            float alongNow = metresAlongRoute();
            boolean atRouteStart = !Float.isNaN(alongNow) && alongNow < 150f;
            if (atRouteStart) {
                pisArrivedStop = atStationWpt.name;       // the welcome covers this one
                pisArrivalPending = null;
            } else {
                // five seconds at a stand, so the call lands once the train has actually
                // stopped rather than as it rolls in
                long now = nowAtStation;
                if (now - pisArrivalPendingMs >= PIS_ARRIVAL_DWELL_MS) {
                    String nm = speechName(atStationWpt.name);
                    String text;
                    if (isDestinationStation(atStationWpt)) {
                        text = "This is, " + nm
                                + ", our final stop. Thank you for travelling with us.";
                    } else {
                        RailData.Wpt onward = (next != null && metresAhead > 60f)
                                ? next : nextStationWptBeyond(60f);
                        StringBuilder sb = new StringBuilder("This is, ").append(nm)
                                .append(". This is the service to, ").append(dest).append(".");
                        if (onward != null && !sameSpot(onward, atStationWpt)) {
                            sb.append(" The next station is, ")
                                    .append(speechName(onward.name)).append(".");
                        }
                        text = sb.toString();
                    }
                    if (announce(text)) {
                        android.util.Log.d("PisDbg", "arrival call at " + atStationWpt.name
                                + " after " + ((now - pisArrivalPendingMs) / 1000) + " s");
                        pisArrivedStop = atStationWpt.name;
                        pisArrivalPending = null;
                        if (pisWelcomeAgainAtStop) {
                            // switched on away from a platform: the welcome is owed again
                            // here, and follows this call once the engine is free
                            pisWelcomeAgainAtStop = false;
                            pisWelcomeAgainPending = true;
                        }
                    } else {
                        android.util.Log.d("PisDbg", "arrival call refused at "
                                + atStationWpt.name + ", will retry");
                    }
                }
            }
        }
    }

    /**
     * Announce a change to the stopping pattern, the destination, or the route itself.
     *
     * <p>Compares the pattern ahead of the train against the last one seen. A stop that has
     * disappeared but is still ahead of us was taken off the pattern; one that vanished
     * because the train passed it is simply gone. When the route itself changed at the same
     * time, the wording is that of a diversion.
     *
     * @return true when something was said, so the caller can hold back other calls
     */
    private boolean announcePatternChange(String dest, String routeKey, float alongNow) {
        java.util.LinkedHashMap<String, Float> ahead = new java.util.LinkedHashMap<>();
        for (RouteStop s : routeStops()) {
            if (s.wpt == null || isSkippedStop(s.wpt)) continue;
            if (!Float.isNaN(alongNow) && s.alongM <= alongNow + 30f) continue;
            String n = speechName(s.wpt.name);
            if (n.isEmpty() || ahead.containsKey(n)) continue;
            ahead.put(n, s.alongM);
        }
        boolean first = pisSnapDest == null;
        java.util.ArrayList<String> added = new java.util.ArrayList<>();
        java.util.ArrayList<String> removed = new java.util.ArrayList<>();
        if (!first) {
            for (String n : ahead.keySet()) {
                if (!pisSnapAhead.containsKey(n)) added.add(n);
            }
            for (java.util.Map.Entry<String, Float> e : pisSnapAhead.entrySet()) {
                if (ahead.containsKey(e.getKey())) continue;
                if (!Float.isNaN(alongNow) && e.getValue() <= alongNow + 30f) continue;
                removed.add(e.getKey());
            }
        }
        boolean destChanged = !first && !dest.equals(pisSnapDest);
        boolean routeChanged = !first && !routeKey.equals(pisSnapRoute);

        String text = null;
        if (destChanged) {
            text = "The destination of this train has changed. "
                    + "This train is now a service, to, " + dest + ".";
        } else if (!added.isEmpty() || !removed.isEmpty()) {
            if (routeChanged) {
                StringBuilder sb = new StringBuilder("This train has been diverted");
                if (!removed.isEmpty()) {
                    sb.append(" and will no longer call at, ").append(spokenList(removed));
                }
                sb.append(". This train will now call at, ")
                        .append(spokenList(new java.util.ArrayList<>(ahead.keySet())))
                        .append(".");
                text = sb.toString();
            } else {
                StringBuilder sb = new StringBuilder(
                        "The stopping pattern of this train has changed.");
                if (!added.isEmpty()) {
                    sb.append(" This train will now call additionally, at, ")
                            .append(spokenList(added)).append(".");
                }
                if (!removed.isEmpty()) {
                    sb.append(" This train will no longer call at, ")
                            .append(spokenList(removed)).append(".");
                }
                // then the pattern as it now stands, rather than leaving the listener to
                // assemble it from what changed
                if (!ahead.isEmpty()) {
                    sb.append(" This train will now call at, ")
                            .append(spokenList(new java.util.ArrayList<>(ahead.keySet())))
                            .append(".");
                }
                text = sb.toString();
            }
        }
        if (text != null && announce(text)) {
            pisSnapDest = dest;
            pisSnapRoute = routeKey;
            pisSnapAhead.clear();
            pisSnapAhead.putAll(ahead);
            return true;
        }
        if (text == null && !first) {
            pisSnapRoute = routeKey;      // nothing to say: keep the snapshot current
            pisSnapAhead.clear();
            pisSnapAhead.putAll(ahead);
        }
        if (first) {
            pisSnapDest = dest;
            pisSnapRoute = routeKey;
            pisSnapAhead.clear();
            pisSnapAhead.putAll(ahead);
        }
        return false;
    }

    /**
     * The departure announcement: where the train is going, every station it will call at
     * in order as the stopping pattern has it, and the first of them.
     */
    private String welcomeText(String dest) {
        java.util.ArrayList<String> calls = new java.util.ArrayList<>();
        float along = metresAlongRoute();
        for (RouteStop s : routeStops()) {
            if (s.wpt == null || isSkippedStop(s.wpt)) continue;
            // The station the train is standing in is not a call, and matching it by name
            // missed the case where we had already set off or the position was not
            // resolved to it: anything at or behind the start of the route is the origin.
            if (atStationWpt != null && sameSpot(s.wpt, atStationWpt)) continue;
            if (!Float.isNaN(along) && s.alongM <= along + 150f) continue;
            String n = speechName(s.wpt.name);
            if (n.isEmpty() || calls.contains(n)) continue;
            calls.add(n);
        }
        StringBuilder sb = new StringBuilder("Welcome aboard this service, to, ")
                .append(dest).append(".");
        if (!calls.isEmpty()) {
            sb.append(" We will be calling, at, ").append(spokenList(calls)).append(".");
            sb.append(" The next station is, ").append(calls.get(0)).append(".");
        }
        return sb.toString();
    }

    /**
     * A list read aloud: "A, B, C, and, D".
     *
     * Commas either side of the "and", so the two most important names in the call - the
     * last stop before the terminus and the terminus itself - are separated clearly.
     */
    private static String spokenList(java.util.List<String> items) {
        int n = items.size();
        if (n == 1) return items.get(0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (i == n - 1) sb.append(", and, ");
            else if (i > 0) sb.append(", ");
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    /** True when this station is the route's destination. */
    private boolean isDestinationStation(RailData.Wpt w) {
        RailData.Wpt d = RouteHolder.destination;
        if (w == null || d == null) return false;
        return sameName(w.name, d.name) || sameSpot(w, d);
    }

    private static boolean sameName(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    /**
     * Speak a line: the cloud voice when it is configured and can take it, otherwise the
     * device voice. Returns true when it has been taken, so callers only mark an
     * announcement delivered when something is actually going to say it.
     */
    /**
     * Key and voice for the cloud announcer. Stored in the app's own preferences, never in
     * the source, so a key pasted in here does not end up in the repository.
     */
    private void showFishSettings() {
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * d);
        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, 0);

        android.widget.TextView l1 = new TextView(this);
        l1.setText("Fish Audio API key");
        l1.setTextSize(13f);
        l1.setTextColor(0xFFB9BEC3);
        col.addView(l1);

        final android.widget.EditText keyBox = new android.widget.EditText(this);
        keyBox.setText(prefs.getString("fishKey", ""));
        keyBox.setSingleLine(true);
        col.addView(keyBox);

        android.widget.TextView l2 = new TextView(this);
        l2.setText("Voice ID (empty uses the account default)");
        l2.setTextSize(13f);
        l2.setTextColor(0xFFB9BEC3);
        l2.setPadding(0, pad / 2, 0, 0);
        col.addView(l2);

        final android.widget.EditText voiceBox = new android.widget.EditText(this);
        voiceBox.setText(prefs.getString("fishVoice", ""));
        voiceBox.setSingleLine(true);
        col.addView(voiceBox);

        android.widget.TextView note = new TextView(this);
        note.setText("Without a key the device voice is used.");
        note.setTextSize(12f);
        note.setTextColor(0xFF8A8F94);
        note.setPadding(0, pad / 2, 0, pad / 2);
        col.addView(note);

        new android.app.AlertDialog.Builder(this)
                .setTitle("Fish Audio voice")
                .setView(col)
                .setPositiveButton("Save", (dlg, w) -> {
                    String k = keyBox.getText().toString().trim();
                    String v = voiceBox.getText().toString().trim();
                    prefs.edit().putString("fishKey", k).putString("fishVoice", v).apply();
                    if (fish != null) fish.init(this, k, v);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean announce(String text) {
        android.util.Log.d("PisDbg", "say: " + text);
        if (text == null || text.isEmpty()) return false;
        if (fish != null && fish.isConfigured() && fish.say(text)) return true;
        return pis != null && pis.say(text);
    }

    /** True while either voice is speaking. */
    private boolean announcing() {
        android.util.Log.d("PisDbg", "busy");
        return (fish != null && fish.isSpeaking()) || (pis != null && pis.isSpeaking());
    }

    /** True when at least one voice is ready to speak. */
    private boolean announcerReady() {
        return (fish != null && fish.isConfigured()) || (pis != null && pis.isReady());
    }

    /** A station name as it should be spoken: no CRS code, and no bracketed gloss. */
    private static String speechName(String name) {
        if (name == null) return "";
        String s = name.replaceAll("\\s*\\[[^\\]]*\\]", "");
        // "Preston (Lancs)" is announced as "Preston", not "Preston bracket Lancs"
        s = s.replaceAll("\\s*\\([^)]*\\)", "");
        s = s.replaceAll("\\s+", " ").trim();
        return s;
    }

    /** Metres along the current route, or NaN when there is no route. */
    private float metresAlongRoute() {
        if (RouteHolder.route == null) return Float.NaN;
        float[] p = routeProjection();
        return p == null ? Float.NaN : p[1];
    }

    private String approachAhead() {
        if (features == null || !features.loaded || data == null) return null;
        if (pos == null || !pos.valid || pos.line == null || pos.line.isEmpty()) return null;
        RailFeatures.Feature best = null;
        float bestAhead = Float.MAX_VALUE;
        for (RailFeatures.Feature f : features.items) {
            if (f.type != RailFeatures.CROSSING && f.type != RailFeatures.JUNCTION
                    && f.type != RailFeatures.TUNNEL) continue;
            if (Math.hypot(f.x - pos.x, f.y - pos.y) > 1200f) continue;
            RouteGraph.Snap sn = RouteHolder.graph == null ? null
                    : RouteHolder.graph.snapToNetworkOnLine(f.x, f.y, pos.line);
            if (sn == null || sn.offTrack > 30f) continue;
            // the feature must actually belong to our line: if the nearest track overall
            // is a different one, it is somebody else's junction however close it sits
            // A junction is where lines meet, so which of them is digitised nearest
            // the junction point is down to a few metres. Ours is good enough when the
            // point lies right on our line too: Yarnfield and Searchlight Lane sit a few
            // metres nearer another ELR than ours, and were never announced.
            Locator.Pos own = Locator.locateXY(data, f.x, f.y);
            boolean ours = own.valid && pos.line.equals(own.line) && own.offset <= 30f;
            if (!ours) {
                Locator.Pos mine = Locator.locateXY(data, f.x, f.y, pos.line);
                ours = mine.valid && mine.offset <= SHARED_FEATURE_M;
            }
            if (!ours) continue;
            // and its mileage on OUR line: the nearest line's would be another ELR's
            Locator.Pos sp = Locator.locateXY(data, sn.x, sn.y, pos.line);
            if (!sp.valid) continue;
            float ahead = sp.dist - pos.dist;
            if (!facingIncreasing()) ahead = -ahead;
            if (ahead < 0.01f || ahead > 0.5f) continue;   // ahead, within half a mile
            if (ahead < bestAhead) {
                bestAhead = ahead;
                best = f;
            }
        }
        if (best == null) return null;
        String label;
        if (best.type == RailFeatures.TUNNEL) {
            label = best.name.isEmpty() ? "a tunnel" : best.name;
            if (!label.toLowerCase().contains("tunnel")) label = label + " Tunnel";
        } else if (best.type == RailFeatures.JUNCTION) {
            label = best.name;
        } else {
            label = crossingLabel(best.name);
        }
        return "Approaching " + label + "  -  " + dist(bestAhead * 1609.344f);
    }

    /** Stations indexed by a coarse grid, so route lookups stay cheap. */
    private java.util.HashMap<Long, java.util.ArrayList<RailData.Wpt>> stationCells;
    /** Metres along the route to the station returned by nextStationOnRoute(). */
    private float nextStationAlongM;
    /** Station we are standing at, or null. */
    private RailData.Wpt atStationWpt;
    /** Station whose approach call is being held past the station, or null. */
    private RailData.Wpt holdStation;
    /** Chainage of the held station, used when there is no route to measure along. */
    private float holdDistMi = Float.MAX_VALUE;
    /** Metres along the route of that station, and whether we stopped at it. */
    private float holdAlongM;
    private boolean holdStopped;
    private String lastPickName;
    /** The "next station is ..." name announced at the last stop. */
    private String pisNextName;
    /** True while the map is temporarily north-up because a searched location was picked. */
    private boolean temporaryNorthUp;
    /** Station currently being counted down to; held until we are past it. */
    private RailData.Wpt stickyPick;
    /** Fixed along-route position of the held station, captured when it was chosen. */
    private float stickyAlong;

    private long cellKey(int cx, int cy) {
        return ((long) cx << 32) ^ (cy & 0xFFFFFFFFL);
    }

    private void buildStationCells() {
        if (stationCells != null || data == null) return;
        stationCells = new java.util.HashMap<>();
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;
            if (w.name == null || w.name.isEmpty()) continue;
            if (w.name.toLowerCase().startsWith("connection to")) continue;
            int cx = Math.round(w.x / 200f), cy = Math.round(w.y / 200f);
            Long k = cellKey(cx, cy);
            java.util.ArrayList<RailData.Wpt> cell = stationCells.get(k);
            if (cell == null) {
                cell = new java.util.ArrayList<>(2);
                stationCells.put(k, cell);
            }
            cell.add(w);
        }
    }

    /**
     * Stations within 300 m of one route segment.
     *
     * <p>Scans the cells covering the segment's bounding box. Scanning a fixed window
     * around each route NODE loses every station between two widely spaced nodes, which
     * is how Layton disappeared from a Blackpool North to Preston route: its station sat
     * 1.8 km from the nearest node on either side, far outside any small node window.
     */
    private void stationsNearSegment(float px, float py, float nx, float ny,
                                     java.util.ArrayList<RailData.Wpt> out) {
        if (stationCells == null) return;
        float pad = 300f;
        int x0 = Math.round((Math.min(px, nx) - pad) / 200f) - 1;
        int x1 = Math.round((Math.max(px, nx) + pad) / 200f) + 1;
        int y0 = Math.round((Math.min(py, ny) - pad) / 200f) - 1;
        int y1 = Math.round((Math.max(py, ny) + pad) / 200f) + 1;
        for (int cx = x0; cx <= x1; cx++) {
            for (int cy = y0; cy <= y1; cy++) {
                java.util.ArrayList<RailData.Wpt> cell = stationCells.get(cellKey(cx, cy));
                if (cell == null) continue;
                for (RailData.Wpt w : cell) {
                    if (distToSegment(w.x, w.y, px, py, nx, ny) <= 300f) out.add(w);
                }
            }
        }
    }

    /** Distance from a point to a line segment, in metres. */
    private static float distToSegment(float x, float y, float ax, float ay, float bx, float by) {
        float dx = bx - ax, dy = by - ay;
        float l2 = dx * dx + dy * dy;
        float t = l2 <= 0 ? 0f : ((x - ax) * dx + (y - ay) * dy) / l2;
        t = Math.max(0f, Math.min(1f, t));
        return (float) Math.hypot(x - (ax + t * dx), y - (ay + t * dy));
    }

    /** Distance along the route of a point, projected near node i. */
    private float alongOnRoute(RouteGraph.Route r, RouteGraph g, int i, float x, float y) {
        float best = Float.MAX_VALUE;
        float bestAlong = r.cum[Math.max(0, Math.min(r.cum.length - 1, i))];
        for (int k = Math.max(1, i - 40); k <= Math.min(r.nodes.length - 1, i + 40); k++) {
            float ax = g.nodeX(r.nodes[k - 1]), ay = g.nodeY(r.nodes[k - 1]);
            float bx = g.nodeX(r.nodes[k]), by = g.nodeY(r.nodes[k]);
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            if (l2 <= 0f) continue;
            float tt = ((x - ax) * dx + (y - ay) * dy) / l2;
            tt = Math.max(0f, Math.min(1f, tt));
            float px = ax + tt * dx, py = ay + tt * dy;
            float off = (float) Math.hypot(x - px, y - py);
            if (off < best) {
                best = off;
                bestAlong = r.cum[k - 1] + tt * (r.cum[k] - r.cum[k - 1]);
            }
        }
        return bestAlong;
    }

    /** Next station along the planned route, which may be on another ELR. */
    /** A station the planned route passes, with its distance along that route. */
    private static final class RouteStop {
        final RailData.Wpt wpt;
        final float alongM;
        /** Perpendicular distance from the route's own track, in metres. */
        final float offsetM;

        RouteStop(RailData.Wpt w, float a, float off) {
            wpt = w;
            alongM = a;
            offsetM = off;
        }
    }

    /** Stations the user has unticked: skipped for the countdown, still on the route. */
    private final java.util.HashSet<String> skippedStops = new java.util.HashSet<>();
    /** Resolved stop list for the current route; rebuilt when the route changes. */
    private java.util.ArrayList<RouteStop> routeStopsCache;

    /** True when this station is a booked stop: on the route and not skipped. */
    private boolean isPatternStop(RailData.Wpt w) {
        if (w == null) return false;
        if (isSkippedStop(w)) return false;
        if (isDestinationStation(w)) return true;
        for (RouteStop s : routeStops()) {
            if (s.wpt == null) continue;
            if (sameSpot(s.wpt, w) || sameName(s.wpt.name, w.name)) {
                return !isSkippedStop(s.wpt);
            }
        }
        return false;
    }

    private boolean isSkippedStop(RailData.Wpt w) {
        return w != null && w.name != null && skippedStops.contains(w.name.toLowerCase());
    }

    /**
     * Every station the route passes, in order from start to end.
     *
     * <p>Uses the same cells and along-route projection as the next-station picker, so
     * the list the user sees is exactly the set that picker could have chosen.
     */
    private java.util.ArrayList<RouteStop> routeStops() {
        if (routeStopsCache != null) return routeStopsCache;
        java.util.ArrayList<RouteStop> out = new java.util.ArrayList<>();
        RouteGraph.Route r = RouteHolder.route;
        RouteGraph g = RouteHolder.graph;
        if (r == null || g == null || r.nodes.length < 2 || data == null) return out;
        buildStationCells();
        if (stationCells == null) return out;
        java.util.ArrayList<RailData.Wpt> seg = new java.util.ArrayList<>();
        for (int i = 1; i < r.nodes.length; i++) {
            float nx = g.nodeX(r.nodes[i]), ny = g.nodeY(r.nodes[i]);
            float px = g.nodeX(r.nodes[i - 1]), py = g.nodeY(r.nodes[i - 1]);
            seg.clear();
            stationsNearSegment(px, py, nx, ny, seg);
            for (RailData.Wpt w : seg) {
                float off = distToSegment(w.x, w.y, px, py, nx, ny);
                out.add(new RouteStop(w, alongOnRoute(r, g, i, w.x, w.y), off));
            }
        }
        // Resolve clusters. Where stations sit within 250 m of each other - Wigan
        // Wallgate and North Western are 194 m apart - the one nearest our own track is
        // the one this route calls at. Keeping whichever came first along the route is
        // what put Wallgate on a West Coast route: it sits ~266 m off the track while
        // North Western is on it. Waypoints are snapped onto their own line, so the
        // offset to *our* route is the only signal separating a station on this railway
        // from one on a parallel line.
        out.sort((a, b) -> Float.compare(a.offsetM, b.offsetM));
        java.util.ArrayList<RouteStop> kept = new java.util.ArrayList<>();
        for (RouteStop s : out) {
            boolean near = false;
            for (RouteStop k : kept) {
                if (Math.hypot(k.wpt.x - s.wpt.x, k.wpt.y - s.wpt.y) < 250f) {
                    near = true;
                    break;
                }
            }
            if (!near) kept.add(s);
        }
        kept.sort((a, b) -> Float.compare(a.alongM, b.alongM));
        routeStopsCache = kept;
        return kept;
    }

    /**
     * Choose which stations the route actually calls at. Unticking one only silences it:
     * the route geometry is untouched, so the train still goes that way and the map still
     * draws it.
     */
    private void showStoppingPattern() {
        java.util.ArrayList<RouteStop> stops = routeStops();
        if (stops.isEmpty()) {
            new android.app.AlertDialog.Builder(this)
                    .setMessage("No stations found along this route.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (density * 12f);
        android.widget.LinearLayout col = new android.widget.LinearLayout(this);
        col.setOrientation(android.widget.LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        // Bulk actions get their own row: the dialog's button slots hold Cancel and OK,
        // and these belong to the list they act on anyway.
        android.widget.LinearLayout actions = new android.widget.LinearLayout(this);
        actions.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.widget.Button addAll = new android.widget.Button(this);
        addAll.setText("Add all");
        android.widget.Button removeAll = new android.widget.Button(this);
        removeAll.setText("Remove all");
        android.widget.LinearLayout.LayoutParams half = new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(addAll, half);
        actions.addView(removeAll,
                new android.widget.LinearLayout.LayoutParams(0,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(actions);

        java.util.ArrayList<android.widget.CheckBox> boxes = new java.util.ArrayList<>();
        java.util.ArrayList<RailData.Wpt> boxed = new java.util.ArrayList<>();
        for (int i = 0; i < stops.size(); i++) {
            RailData.Wpt w = stops.get(i).wpt;
            boolean terminal = (i == 0 || i == stops.size() - 1);
            if (terminal) {
                android.widget.TextView tv = new android.widget.TextView(this);
                tv.setText(w.name);
                tv.setTextSize(16f);
                tv.setPadding(0, pad / 2, 0, pad / 2);
                col.addView(tv);
            } else {
                android.widget.CheckBox cb = new android.widget.CheckBox(this);
                cb.setText(w.name);
                cb.setTextSize(16f);
                cb.setChecked(!isSkippedStop(w));
                boxes.add(cb);
                boxed.add(w);
                col.addView(cb);
            }
        }
        addAll.setOnClickListener(v -> {
            for (android.widget.CheckBox cb : boxes) cb.setChecked(true);
        });
        removeAll.setOnClickListener(v -> {
            for (android.widget.CheckBox cb : boxes) cb.setChecked(false);
        });
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(col);

        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("Stopping Pattern")
                .setView(scroll)
                .setPositiveButton("OK", (d, which) -> {
                    skippedStops.clear();
                    for (int i = 0; i < boxes.size(); i++) {
                        if (!boxes.get(i).isChecked()) {
                            skippedStops.add(boxed.get(i).name.toLowerCase());
                        }
                    }
                    // The set of stops changed, so any held pick is stale: without this
                    // the countdown kept showing whatever it held before the edit (for
                    // instance the destination after everything had been unticked).
                    stickyPick = null;
                    updateHeader();
                    updateTitle();
                })
                .setNegativeButton("Cancel", null)
                .create();
        dlg.show();
    }

    private RailData.Wpt nextStationOnRoute() {
        RouteGraph.Route r = RouteHolder.route;
        RouteGraph g = RouteHolder.graph;
        if (r == null || g == null || pos == null || !pos.valid) return null;
        buildStationCells();
        nextStationAlongM = 0f;
        if (stationCells == null || stationCells.isEmpty()) return null;
        int best = 0;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < r.nodes.length; i++) {
            float dx = g.nodeX(r.nodes[i]) - pos.x, dy = g.nodeY(r.nodes[i]) - pos.y;
            float d = dx * dx + dy * dy;
            if (d < bestD) { bestD = d; best = i; }
        }
        // where we are along the route, projected onto the segment we are beside:
        // using the nearest NODE made the countdown jump a whole node (~0.2 mi) at a time
        float d0 = r.cum[best];
        float nearOff = Float.MAX_VALUE;
        for (int k = Math.max(1, best - 1); k <= Math.min(r.nodes.length - 1, best + 1); k++) {
            float ax = g.nodeX(r.nodes[k - 1]), ay = g.nodeY(r.nodes[k - 1]);
            float bx = g.nodeX(r.nodes[k]), by = g.nodeY(r.nodes[k]);
            float dx = bx - ax, dy = by - ay;
            float l2 = dx * dx + dy * dy;
            if (l2 <= 0f) continue;
            float tt = ((pos.x - ax) * dx + (pos.y - ay) * dy) / l2;
            if (tt < 0f) tt = 0f; else if (tt > 1f) tt = 1f;
            float px = ax + tt * dx, py = ay + tt * dy;
            float off = (float) Math.hypot(pos.x - px, pos.y - py);
            if (off < nearOff) {
                nearOff = off;
                d0 = r.cum[k - 1] + tt * (r.cum[k] - r.cum[k - 1]);
            }
        }
        // hold the previous answer until it is genuinely behind us, so the display
        // cannot jump to a later station while the current one is still ahead
        if (stickyPick != null && simRunning) {
            android.util.Log.d("SimTrace", "STICKY try " + stickyPick.name);
        }
        if (stickyPick != null) {
            // standing at a platform must not freeze the countdown on that same station
            if (isAtStation(stickyPick) || isSkippedStop(stickyPick)) {
                stickyPick = null;
            } else {
                float remain = stickyAlong - d0;
                if (simRunning) {
                    android.util.Log.d("SimTrace", "STICKY " + stickyPick.name
                            + " stA=" + Math.round(stickyAlong) + " d0=" + Math.round(d0)
                            + " remain=" + Math.round(remain));
                }
                if (remain > 0f && remain < 40000f) {   // only hold within ~25 miles
                    nextStationAlongM = remain;
                    return stickyPick;
                }
            }
        }
        RailData.Wpt pick = null;
        float pickDist = Float.MAX_VALUE;
        float pickAlong = 0f;
        float pickScore = Float.MAX_VALUE;
        // Use exactly the stops the Stopping Pattern dialog lists, so the countdown and
        // the dialog can never disagree about which station is next.
        for (RouteStop s : routeStops()) {
            float alongW = s.alongM - d0;
            if (alongW < 40f) continue;              // behind us
            if (isAtStation(s.wpt)) continue;        // the platform we are standing at
            if (isSkippedStop(s.wpt)) continue;      // unticked in the stopping pattern
            pick = s.wpt;
            pickDist = s.offsetM;
            pickAlong = alongW;
            break;
        }
        if (simRunning) {
            android.util.Log.d("SimTrace", "SEARCH best=" + best + " cumBest="
                    + Math.round(r.cum[best]) + " d0=" + Math.round(d0)
                    + " pick=" + (pick == null ? "null" : pick.name)
                    + " pickAlong=" + Math.round(pickAlong)
                    + " pickDist=" + Math.round(pickDist));
        }
        if (pick != null) {
            stickyPick = pick;
            stickyAlong = d0 + pickAlong;
            if (lastPickName == null || !lastPickName.equals(pick.name)) {
                android.util.Log.d("PickDbg", "NOW " + pick.name
                        + " along=" + Math.round(pickAlong) + " d0=" + Math.round(d0)
                        + " pos.dist=" + pos.dist + " line=" + pos.line);
                lastPickName = pick.name;
            }
            nextStationAlongM = pickAlong;
            return pick;
        }
        return null;
    }

    /** First station ahead on the current line, whatever else sits between. */
    /**
     * Distance along the drawn track of an ELR, in metres from the start of its first
     * part, or NaN when the point is nowhere near that line.
     *
     * Waypoint chainages are the dataset's own scale and cannot be subtracted across
     * ELRs: doing that put Bank Hall 32 miles from a train a mile away from it.
     */
    private float alongLine(String line, float x, float y) {
        if (data == null || line == null) return Float.NaN;
        float run = 0f;
        float bestOff = Float.MAX_VALUE;
        float bestArc = Float.NaN;
        for (RailData.Part p : data.parts) {
            if (p == null || !line.equals(p.line) || p.pts.size() < 2) continue;
            float cum = run;
            for (int i = 1; i < p.pts.size(); i++) {
                RailData.Pt a = p.pts.get(i - 1);
                RailData.Pt b = p.pts.get(i);
                float dx = b.x - a.x, dy = b.y - a.y;
                float l2 = dx * dx + dy * dy;
                float seg = (float) Math.sqrt(l2);
                float tt = l2 <= 0f ? 0f : ((x - a.x) * dx + (y - a.y) * dy) / l2;
                tt = Math.max(0f, Math.min(1f, tt));
                float px = a.x + tt * dx, py = a.y + tt * dy;
                float off = (float) Math.hypot(x - px, y - py);
                if (off < bestOff) {
                    bestOff = off;
                    bestArc = cum + tt * seg;
                }
                cum += seg;
            }
            run += p.length;      // keep the arc continuous across a line's parts
        }
        return bestOff < 250f ? bestArc : Float.NaN;
    }

    private RailData.Wpt nextStationAhead() {
        if (data == null || pos == null || !pos.valid || pos.line == null) return null;
        java.util.ArrayList<RailData.Wpt> list = data.byLine.get(pos.line);
        if (list == null) return null;

        // Which way we are actually pointing, from geometry rather than the sign of the
        // chainage: a stale direction of travel used to leave the badge naming a station
        // behind us, and it stayed there for miles because every candidate ahead of the
        // train was being measured in the wrong direction.
        float heading = Float.isNaN(smoothBearing) ? pos.bearing : smoothBearing;
        boolean haveHeading = !Float.isNaN(heading);

        // Hold the station we already named until it is genuinely behind us. Without
        // this, GPS jitter at a platform swaps the badge back and forth.
        if (noRouteHold != null && badgeLine != null && !badgeLine.equals(pos.line)) {
            android.util.Log.d("NextDbg", "badge dropped " + noRouteHold.name
                    + " (line changed " + badgeLine + " -> " + pos.line + ")");
            noRouteHold = null;
            holdStraightM = Float.MAX_VALUE;
            badgeLine = null;
        }
        if (noRouteHold != null) {
            float d = haveHeading ? bearingTo(noRouteHold) : 0f;
            float line = (float) Math.hypot(noRouteHold.x - pos.x, noRouteHold.y - pos.y);
            boolean receding = holdStraightM != Float.MAX_VALUE
                    && line > holdStraightM + 150f;
            if (!receding && Math.abs(d) <= 100f && line < 4000f && !isAtStation(noRouteHold)) {
                float posArc2 = alongLine(pos.line, pos.x, pos.y);
                float staArc2 = alongLine(pos.line, noRouteHold.x, noRouteHold.y);
                noRouteAheadM = (!Float.isNaN(posArc2) && !Float.isNaN(staArc2))
                        ? Math.abs(staArc2 - posArc2) : line;
                return noRouteHold;
            }
            if (receding) {
                android.util.Log.d("NextDbg", "badge released " + noRouteHold.name
                        + " (receding: " + Math.round(line) + " m from "
                        + Math.round(holdStraightM) + " m)");
            }
            noRouteHold = null;
            holdStraightM = Float.MAX_VALUE;
        }

        float posArc = alongLine(pos.line, pos.x, pos.y);
        RailData.Wpt best = null;
        float bestDist = Float.MAX_VALUE;
        float bestAheadM = -1f;
        for (RailData.Wpt w : list) {
            if (!"G01".equals(w.group)) continue;
            if (w.name == null || w.name.isEmpty()) continue;
            if (w.name.toLowerCase().startsWith("connection to")) continue;
            if (isAtStation(w)) continue;            // standing at it, not heading for it
            if (haveHeading) {
                float d = bearingTo(w);
                if (Math.abs(d) > 80f) continue;     // behind us, whichever way the chainage runs
            } else {
                float ahead = w.dist - pos.dist;
                if (!facingIncreasing()) ahead = -ahead;
                if (ahead <= 0.001f) continue;
            }
            float straight = (float) Math.hypot(w.x - pos.x, w.y - pos.y);
            if (straight > 8000f) continue;
            // Distance along the track to this station. Which way along the line is
            // "ahead" is decided by the direction of travel, not by the sign of the arc:
            // on SJO1 Kirkdale sits at a LOWER arc than Sandhills, so requiring a larger
            // arc hid the next station completely.
            float staArc = alongLine(pos.line, w.x, w.y);
            float arcGap = (!Float.isNaN(posArc) && !Float.isNaN(staArc))
                    ? Math.abs(staArc - posArc) : Float.NaN;
            float score = Float.isNaN(arcGap) ? straight + 1e6f : arcGap;
            if (score < bestDist) {
                bestDist = score;
                best = w;
                bestAheadM = Float.isNaN(arcGap) ? straight : arcGap;
            }
        }
        noRouteHold = best;
        noRouteAheadM = bestAheadM;
        badgeLine = (best == null) ? null : pos.line;
        holdStraightM = (best == null) ? Float.MAX_VALUE
                : (float) Math.hypot(best.x - pos.x, best.y - pos.y);
        return best;
    }

    /**
     * Bearing to a feature relative to our direction of travel, -180 to +180 degrees.
     *
     * Uses the direction the train is moving over the ground rather than the map's
     * rotation: the two agree in the real world, but a simulation sets the rotation from
     * its own idea of the route, and a wrong rotation left the badge naming a station it
     * was steaming away from.
     */
    /**
     * Which way we are facing: the direction of travel while moving, and while standing the
     * heading the map is showing - which the 180 button can turn round.
     */
    private float currentHeading() {
        // Which way the TRAIN is facing, physically. Deliberately not mapHeading(): the 180
        // button turns the map round to say which way we will depart, and using that here
        // inverted the left-hand test, so a train standing on the Down line was reported as
        // being on the Up - the one the next train will come down.
        if (!Float.isNaN(travelBearing)) return travelBearing;
        if (!Float.isNaN(lastTravelBearing)) return lastTravelBearing;   // frozen at a stand
        return pos == null ? Float.NaN : pos.bearing;
    }

    private float bearingTo(RailData.Wpt w) {
        if (w == null || pos == null) return 0f;
        // Standing still there is no travel to compare against, so the heading the map is
        // showing decides which side something is on - and that is now the one the 180
        // button can turn round.
        float heading = currentHeading();
        if (Float.isNaN(heading)) heading = pos.bearing;
        // A flipped heading is the direction we will leave in, so the badges have to follow
        // it: "next" is whichever way the map is pointing, not whichever way we arrived.
        if (manualFlip && !Float.isNaN(mapHeading())) heading = mapHeading();
        float brg = (float) Math.toDegrees(Math.atan2(w.x - pos.x, w.y - pos.y));
        return ((brg - heading + 540f) % 360f) - 180f;
    }

    /**
     * Fastest the heading may change, in degrees per second, from the physics of a
     * train on rails: yaw rate = speed / radius. Above 5 mph the limit is derived from
     * the tightest curve in the country, so a GPS fix that lands a few metres off, or
     * a re-snap onto a neighbouring segment, cannot swing the map faster than the
     * track could actually turn.
     */
    private float yawLimitDegPerSec() {
        float v = effectiveSpeedMps();
        if (v < YAW_LIMIT_ABOVE_MPS) return 360f;   // below 5 mph: unlimited
        float degPerSec = (v / MIN_CURVE_RADIUS_M) * 57.29578f;
        return Math.max(YAW_MIN_DEG_PER_SEC, degPerSec);
    }

    /**
     * Best estimate of ground speed: the platform's value when a fix reported one,
     * otherwise what the movement between fixes implies.
     */
    private float effectiveSpeedMps() {
        return haveSpeedFix ? speedMps : impliedMps;
    }

    /**
     * Station we are standing at, or null. "At" only makes sense when the train is
     * actually stopped at a platform, so this needs both a near-station distance and
     * a near-zero speed; at 200 m a passing train would otherwise claim every station
     * it runs through.
     */
    private String atStationName() {
        if (data == null || pos == null || !pos.valid) {
            atStationWpt = null;
            return null;
        }
        // Stopped means not moving: trust the platform's speed when a fix reported
        // one, and otherwise the speed implied by movement between fixes.
        if (effectiveSpeedMps() > STOPPED_MPS) {
            atStationWpt = null;
            return null;
        }
        RailData.Wpt best = null;
        float bestD = AT_STATION_RADIUS_M;
        for (RailData.Wpt w : data.wpts) {
            if (!"G01".equals(w.group)) continue;   // G01 = RDM (Stations)
            float d = (float) Math.hypot(w.x - pos.x, w.y - pos.y);
            if (d < bestD) {
                bestD = d;
                best = w;
            }
        }
        atStationWpt = best;
        return best == null ? null : best.name;
    }

    /**
     * True when a waypoint is the station we are standing at. The station marker can
     * sit up to the "At" radius ahead of us, so without this the countdown would offer
     * the platform we are already at as the next stop.
     */
    private boolean isAtStation(RailData.Wpt w) {
        RailData.Wpt a = atStationWpt;
        if (a == null || w == null) return false;
        if (w == a) return true;
        return a.name != null && a.name.equalsIgnoreCase(w.name == null ? "" : w.name)
                && Math.hypot(a.x - w.x, a.y - w.y) < 250f;
    }

    /** Build or reuse the badge views, one rounded box per line of information. */
    /**
     * Show the red satellite when no fix has arrived for a while. Before the first fix
     * ever arrives it waits a few seconds, so the icon means "lost" rather than "starting
     * up", and it stays out of the way entirely during a simulated run.
     */
    private void updateGpsIcon() {
        if (gpsLostIcon == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        boolean lost = lastFixClockMs > 0L
                ? now - lastFixClockMs > GPS_LOST_MS
                : now - startedMs > 8000L;
        gpsLostIcon.setVisibility(lost && !simRunning ? View.VISIBLE : View.GONE);
    }

    private void setInfoLines(java.util.List<String> lines) {
        if (infoBar == null) return;
        boolean show = lines != null && !lines.isEmpty() && mapMode;
        infoBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        float density = getResources().getDisplayMetrics().density;
        while (infoViews.size() < lines.size()) {
            android.widget.TextView tv = new android.widget.TextView(this);
            tv.setTextSize(20f);
            tv.setTextColor(0xFFFFFFFF);
            tv.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                    android.graphics.Typeface.NORMAL));
            tv.setGravity(Gravity.CENTER);
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xCC202327);
            bg.setCornerRadius(9 * density);
            tv.setBackground(bg);
            tv.setPadding(badgePad[0], badgePad[1], badgePad[0], badgePad[1]);
            // wrap rather than run off the screen: guidance lines are long
            tv.setMaxWidth(badgeMaxWidth);
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = infoViews.isEmpty() ? 0 : badgeGap;
            infoBar.addView(tv, lp);
            infoViews.add(tv);
        }
        for (int i = 0; i < infoViews.size(); i++) {
            android.widget.TextView tv = infoViews.get(i);
            if (i < lines.size()) {
                tv.setText(lines.get(i));
                tv.setVisibility(View.VISIBLE);
            } else {
                tv.setVisibility(View.GONE);
            }
        }
    }

    /** One-off message in place of the usual badges. */
    private void showMessage(String msg) {
        java.util.ArrayList<String> one = new java.util.ArrayList<>();
        if (msg != null && !msg.isEmpty()) one.add(msg);
        setInfoLines(one);
    }

    private void updateHeader() {
        if (mapView != null) mapView.setReadout(null);
        // Before any early return: a train that has left the network it was routed on is
        // precisely the case where the position no longer matches a line, and the route
        // still has to be replanned.
        checkOffRoute();
        java.util.ArrayList<String> info = new java.util.ArrayList<>();
        if (data == null) {
            info.add("No dataset loaded");
            setInfoLines(info);
            return;
        }
        if (!Projection.supported(data.projection)) {
            info.add("Projection not supported yet: " + data.projection);
            setInfoLines(info);
            return;
        }
        if (pos == null) {
            info.add("Waiting for location...");
            setInfoLines(info);
            return;
        }
        if (!pos.inBounds) {
            info.add("Invalid location - outside " + dataset);
            setInfoLines(info);
            return;
        }
        if (!pos.valid) {
            info.add("No matching line code");
            info.add(dataset);
            setInfoLines(info);
            return;
        }
        // ELR and mileage moved to the readout drawn at the foot of the map
        if (mapView != null) {
            mapView.setReadout(mapMode ? pos.line + "   " + mileageText(pos.dist) : null);
        }
        // remaining distance, in its own small box above the speedo
        if (destBox != null) {
            String dl = mapMode ? destinationLine() : null;
            destText.setText(dl == null ? "" : dl);
            destBox.setVisibility(dl == null ? View.GONE : View.VISIBLE);
        }
        // The navigation instruction is the one line that must never be pushed down, so
        // it is taken out of the guidance block and put above everything else.
        java.util.ArrayList<String> guidanceLines = new java.util.ArrayList<>();
        String guidance = guidanceText();
        if (guidance != null && !guidance.isEmpty()) {
            for (String line : guidance.split("\n")) {
                if (!line.trim().isEmpty()) guidanceLines.add(line.trim());
            }
        }
        for (String line : guidanceLines) {
            if (line.contains("continue onto")) {
                info.add(0, line);
                break;
            }
        }
        // inside a tunnel that cue comes next: it is the one that matters after that
        String inTunnel = tunnelNow();
        if (inTunnel != null) info.add("In " + inTunnel);
        String atStation = atStationName();
        RailData.Wpt next;
        float metresAhead = -1f;
        if (RouteHolder.route != null) {
            next = nextStationOnRoute();
            metresAhead = nextStationAlongM;      // along the route, or unknown
        } else {
            next = nextStationAhead();
            metresAhead = noRouteAheadM;
        }
        if (simRunning) {
            android.util.Log.d("SimTrace", "HDR route=" + (RouteHolder.route != null)
                    + " line=" + pos.line + " dist=" + Math.round(pos.dist * 100f) / 100f
                    + " next=" + (next == null ? "null" : next.name)
                    + " ahead_m=" + Math.round(metresAhead)
                    + " nextAlongM=" + Math.round(nextStationAlongM)
                    + " sticky=" + (stickyPick == null ? "null" : stickyPick.name));
        }
        if (next != null && metresAhead <= 0f && RouteHolder.route == null) {
            // last resort only: the geometry figure above is preferred, since chainages
            // from different ELRs cannot be subtracted
            metresAhead = Math.abs(next.dist - pos.dist) * 1609.344f;
        }
        // An approach call is worth keeping past the station itself: a badge that vanishes
        // the instant the mileage reaches nought is easy to miss, and the train's rear is
        // still passing the platform. It is held until 200 m beyond it, unless the train
        // actually stopped there and has set off again, in which case it has served its
        // purpose.
        if (next != null) {
            String badge = next.name + "|" + Math.round(metresAhead / 40f);
            if (!badge.equals(lastNextBadge)) {
                android.util.Log.d("NextDbg", "badge " + next.name
                        + " ahead=" + Math.round(metresAhead) + " m ("
                        + (RouteHolder.route != null ? "route arc" : "chainage") + ")"
                        + " pos.dist=" + Math.round(pos.dist * 1000f) / 1000f
                        + " line=" + pos.line);
                lastNextBadge = badge;
            }
        } else if (lastNextBadge != null) {
            android.util.Log.d("NextDbg", "badge cleared");
            lastNextBadge = null;
        }
        updateApproachHold(next, metresAhead);
        // one badge, either where we are stopped or what we are running up to
        if (atStation != null) {
            info.add("At " + atStation);
            if (holdStation != null && sameSpot(atStationWpt, holdStation)) holdStopped = true;
            // Standing here is exactly when the following station is worth showing.
            String onward;
            if (next != null && metresAhead > 60f) {
                onward = "Next: " + next.name + "   " + dist(metresAhead);
            } else {
                // measured on the route when there is one, so it cannot disagree with
                // the countdown that follows it
                onward = nextStopOnward(60f);
            }
            if (onward != null) info.add(onward);
        } else if (holdStation != null) {
            boolean stillApproaching = next != null && sameSpot(next, holdStation)
                    && metresAhead > 0f;
            if (stillApproaching) {
                info.add("Approaching " + holdStation.name + "   " + dist(metresAhead));
            } else {
                info.add("Approaching " + holdStation.name);
            }
        } else if (next != null && metresAhead > 0f) {
            // inside a mile the countdown becomes an approach call
            boolean onPattern = RouteHolder.route == null || !isSkippedStop(next);
            if (onPattern && metresAhead <= STATION_APPROACH_M) {
                info.add("Approaching " + next.name + "   " + dist(metresAhead));
            } else {
                info.add("Next: " + next.name + "   " + dist(metresAhead));
            }
        }
        updatePis(next, metresAhead, atStation);
        updateTrackLine();
        // a station we are about to pass without stopping still gets called out
        String notStopping = notStoppingApproach();
        if (notStopping != null) info.add(notStopping);
        // the offset readout has its own place along the bottom edge
        updateOffsetFoot();
        // any other guidance lines - the crossing and junction approaches - follow
        for (String line : guidanceLines) {
            if (!line.contains("continue onto")) info.add(line);
        }
        if (guidanceLines.isEmpty() && inTunnel == null) {
            // no route: still call out what we are coming up on
            String ap = approachAhead();
            if (ap != null) info.add(ap);
        }
        setInfoLines(info);
        updateGpsIcon();
    }

    /** The tools that moved to Settings: open the same dialog the menu used to. */
    private void openTool(String what) {
        if ("fish".equals(what)) {
            showFishSettings();
        } else if ("simulate".equals(what)) {
            if (simRunning) stopSimulation(); else showSimulationDialog();
        } else if ("trainlength".equals(what)) {
            showTrainLengthDialog();
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        // Line view, re-centre and the map/dataset choices are gone: the app is a GB map
        // and the follow chip already re-centres. The tools menu shrank because Fish voice,
        // simulate, train length and mileage style now live in Settings.
        menu.add(0, 6, 0, "Search")
                .setIcon(android.R.drawable.ic_menu_search)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
        if (mapMode) menu.add(0, 10, 2, mapView != null && mapView.isHeadingUp()
                ? "North up" : "Heading up");
        menu.add(0, 22, 6, prefs.getBoolean("trackDetail", true)
                ? "Track detail: on" : "Track detail: off");
        if (mapMode) menu.add(0, 12, 3, mapView != null && mapView.isSatellite()
                ? "Satellite off" : "Satellite imagery");
        menu.add(0, 20, 4, pisEnabled ? "PIS: on" : "PIS: off")
                .setCheckable(true).setChecked(pisEnabled);
        if (RouteHolder.route != null) menu.add(0, 7, 2, "Add via...");
        if (RouteHolder.route != null) menu.add(0, 4, 3, "Stopping Pattern");
        if (RouteHolder.route != null) menu.add(0, 8, 3, "Edit route...");
        if (RouteHolder.route != null) menu.add(0, 5, 4, "Stop route");
        if (DEPARTURES_ENABLED) menu.add(0, 17, 6, "Refresh timetable");
        if (DEPARTURES_ENABLED) menu.add(0, 16, 6, "Departures\u2026");
        if (mapMode) menu.add(0, 40, 4, "Calibrate line…");
        menu.add(0, 30, 4, "Statistics");
        if (rec.isRecording()) menu.add(0, 42, 4, "Recording details\u2026");
        menu.add(0, 2, 4, "Settings");
        menu.add(0, 41, 7, "Save app log (last 12 h)");
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == 1) {
            mapMode = !mapMode;
            prefs.edit().putBoolean("mapMode", mapMode).apply();
            invalidateOptionsMenu();
            applyOptions();
            return true;
        }
        if (item.getItemId() == 40) {
            showCalibrateLine();
            return true;
        }
        if (item.getItemId() == 42) {
            showRecordingDetails();
            return true;
        }
        if (item.getItemId() == 41) {
            // twelve hours of log can be tens of megabytes: not on the UI thread
            new Thread(() -> {
                String msg;
                try {
                    msg = "Saved to Downloads/Railway Toolkit:\n" + LogKeeper.saveCopy(this);
                } catch (Exception e) {
                    msg = "Could not save the log: " + e.getMessage();
                }
                final String m = msg;
                runOnUiThread(() -> showMessage(m));
            }, "save-log").start();
            return true;
        }
        if (item.getItemId() == 22) {
            boolean on = !prefs.getBoolean("trackDetail", true);
            prefs.edit().putBoolean("trackDetail", on).apply();
            if (mapView != null) mapView.setTrackDetail(on);
            invalidateOptionsMenu();
            return true;
        }
        if (item.getItemId() == 21) {
            showFishSettings();
            return true;
        }
        if (item.getItemId() == 20) {
            pisEnabled = !pisEnabled;
            prefs.edit().putBoolean("pis", pisEnabled).apply();
            if (pisEnabled) {
                if (pis == null) pis = new PisTts();
                pis.init(this);
                // Switching on starts afresh, with wherever the train is now treated as the
                // origin: the calling list begins with the next station ahead, and stations
                // already passed are not named.
                pisPendingWelcome = true;
                pisWelcomeRoute = null;
                pisApproachedStop = null;
                pisArrivedStop = atStationName();   // not the platform we are standing in
                // Switched on away from a platform: say the welcome now, and say it again
                // once the train has actually stopped at the first station on the pattern,
                // since that is the point a passenger would expect to hear it.
                pisWelcomeAgainAtStop = pisArrivedStop == null;
                pisWelcomeAgainPending = false;
            } else {
                pisPendingWelcome = false;
                if (pis != null) pis.stop();
            }
            invalidateOptionsMenu();
            updateHeader();
            return true;
        }
        if (item.getItemId() == 11) {
            boolean dec = !prefs.getBoolean("decimalMiles", false);
            prefs.edit().putBoolean("decimalMiles", dec).apply();
            invalidateOptionsMenu();
            if (pos != null && pos.valid) updateHeader();
            return true;
        }
        if (item.getItemId() == 10) {
            boolean up = mapView != null && !mapView.isHeadingUp();
            if (mapView != null) mapView.setHeadingUp(up);
            prefs.edit().putBoolean("headingUp", up).apply();
            temporaryNorthUp = false;   // an explicit choice wins over the temporary one
            invalidateOptionsMenu();
            return true;
        }
        if (item.getItemId() == 8) {
            editRoute();
            return true;
        }
        if (item.getItemId() == 7) {
            searchMode = 1;
            showSearch();
            return true;
        }
        if (item.getItemId() == 4) {
            showStoppingPattern();
            return true;
        }
        if (item.getItemId() == 13) {
            showTrainLengthDialog();
            return true;
        }
        if (item.getItemId() == 12) {
            if (mapView != null) {
                boolean on = !mapView.isSatellite();
                mapView.setSatellite(on);
                prefs.edit().putBoolean("satellite", on).apply();
            }
            invalidateOptionsMenu();
            return true;
        }
        if (item.getItemId() == 9) {
            if (simRunning) stopSimulation(); else showSimulationDialog();
            return true;
        }
        if (item.getItemId() == 5) {
            stopSimulation();
            clearRouteNow();
            return true;
        }
        if (item.getItemId() == 30) {
            startActivity(new android.content.Intent(this, StatsActivity.class));
            return true;
        }
        if (item.getItemId() == 6) {
            showSearch();
            return true;
        }
        if (DEPARTURES_ENABLED && item.getItemId() == 17) {
            refreshTimetable();
            return true;
        }
        if (DEPARTURES_ENABLED && item.getItemId() == 16) {
            showDepartures();
            return true;
        }
        if (item.getItemId() == 3) {
            // Panning turns tracking off so the view stays where you put it; this puts it back.
            lineView.setAutoTrack(true);
            mapView.setAutoTrack(true);
            return true;
        }
        if (item.getItemId() == 2) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    /** Suggestions are already filtered, so stop ArrayAdapter filtering them again. */
    private static final class NoFilterAdapter extends android.widget.ArrayAdapter<String> {
        NoFilterAdapter(android.content.Context c, java.util.ArrayList<String> items) {
            super(c, android.R.layout.simple_dropdown_item_1line, items);
        }

        @Override
        public android.widget.Filter getFilter() {
            return new android.widget.Filter() {
                @Override
                protected FilterResults performFiltering(CharSequence c) {
                    java.util.ArrayList<String> keep = new java.util.ArrayList<>();
                    for (int i = 0; i < getCount(); i++) keep.add(getItem(i));
                    FilterResults r = new FilterResults();
                    r.values = keep;
                    r.count = keep.size();
                    return r;
                }

                @Override
                protected void publishResults(CharSequence c, FilterResults r) {
                    // leave the adapter as we set it
                }
            };
        }
    }
}
