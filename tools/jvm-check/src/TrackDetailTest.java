package uk.co.rg21.mileposts.mod;

import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Runs the app's real asset decoder against the real asset, on a plain JVM.
 *
 * <p>The first thing that would go wrong with a bad asset is a blank map or a crash on the
 * phone, at the zoom level where detail appears - which is slow to reach and easy to miss.
 * This checks the shipped bytes against the same decode the app performs, and against the
 * failure paths: a truncated file and a file that is not a track detail asset at all.
 *
 * <p>Usage: see run.cmd
 */
public final class TrackDetailTest {

    public static void main(String[] args) throws Exception {
        byte[] bytes = Files.readAllBytes(Paths.get(args[0]));
        TrackDetail t = new TrackDetail();
        if (!t.load(bytes)) {
            System.out.println("load=false (expected for a damaged asset)");
            boolean expectFail = java.util.Arrays.asList(args).contains("expect-fail");
            System.exit(expectFail ? 0 : 1);
        }
        System.out.println("load=true tracks=" + t.count());
        if (args.length < 5) return;

        float cx = Float.parseFloat(args[1]);
        float cy = Float.parseFloat(args[2]);
        float size = Float.parseFloat(args[3]);
        final int[] counted = {0, 0};
        final double[] sums = {0, 0};
        t.linesIn(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2,
                (xs, ys, n) -> {
                    counted[0]++;
                    counted[1] += n;
                    for (int i = 0; i < n; i++) {
                        sums[0] += xs[i];
                        sums[1] += ys[i];
                    }
                });
        System.out.printf("tracks_in_box=%d points=%d sumx=%.3f sumy=%.3f%n",
                counted[0], counted[1], sums[0], sums[1]);
    }
}