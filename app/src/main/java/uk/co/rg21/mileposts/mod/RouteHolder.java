package uk.co.rg21.mileposts.mod;

/** Shared state between the map screen and the route planner. */
public final class RouteHolder {

    public static RailData data;
    public static RouteGraph graph;
    public static RouteGraph.Route route;

    /** Destination and any "must go via" stops, in order. */
    public static RailData.Wpt destination;
    public static final java.util.ArrayList<RailData.Wpt> vias = new java.util.ArrayList<>();

    public static boolean hasPos;
    /** Simulation (testing) feeds grid coordinates instead of GPS. */
    public static boolean simulating;
    public static float simX, simY;
    public static double lastLat, lastLon;

    private static RailData.Wpt prevDestination;
    private static final java.util.ArrayList<RailData.Wpt> prevVias = new java.util.ArrayList<>();
    private static RouteGraph.Route prevRoute;

    private RouteHolder() {}

    /** Remember the live route so it can be restored if the user declines a change of ends. */
    public static void snapshot() {
        prevDestination = destination;
        prevVias.clear();
        prevVias.addAll(vias);
        prevRoute = route;
    }

    public static void restore() {
        destination = prevDestination;
        vias.clear();
        vias.addAll(prevVias);
        route = prevRoute;
    }

    public static void clearRoute() {
        route = null;
        destination = null;
        vias.clear();
    }
}