package android.util;

/** Minimal stand-in so TrackDetail can be compiled and run on a plain JVM. */
public final class Log {
    public static int d(String tag, String msg) { return 0; }
    public static int w(String tag, String msg) { return 0; }
    public static int e(String tag, String msg) { return 0; }
}