package kr.co.hanium.dreamup.walksafe.depth.unknown;

import java.util.List;
import java.util.function.IntPredicate;
import org.junit.Test;
import static org.junit.Assert.*;

/** Synthetic depth topology through the unmodified estimator, not device accuracy. */
public class MaskDepthSurfaceContinuityProbeTest {
    @Test public void scatteredAlternatingDepthCannotBecomeAMeasuredNearRegion() {
        int size = 32;
        int[] values = new int[size * size];
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++)
            values[y * size + x] = (x + y) % 2 == 0 ? 1000 : 8000;
        MaskDepthEstimator.Result result = sample(size, values, i -> true, size);
        report("alternating", result);
        assertEquals(MaskDepthEstimator.Status.UNKNOWN, result.status);
        assertTrue(result.nearerLayers.isEmpty());
    }

    @Test public void continuousDepthSlopeCannotManufactureANearSurface() {
        int size = 32;
        int[] values = new int[size * size];
        for (int i = 0; i < values.length; i++) values[i] = 1000 + 12 * (i / size);
        MaskDepthEstimator.Result result = sample(size, values, i -> true, size);
        report("continuous-slope", result);
        assertEquals(MaskDepthEstimator.Status.KNOWN, result.status);
        assertTrue(result.nearerLayers.isEmpty());
    }

    @Test public void realForegroundSurvivesAContinuouslySlopingBackground() {
        int size = 32;
        int[] values = new int[size * size];
        for (int i = 0; i < values.length; i++) values[i] = 1800 + 12 * (i / size);
        for (int y = 1; y <= 30; y++) for (int x = 1; x <= 6; x++) values[y * size + x] = 700;
        MaskDepthEstimator.Result result = sample(size, values, i -> true, size);
        report("foreground-and-slope", result);
        assertEquals(MaskDepthEstimator.Status.PARTIAL, result.status);
        assertEquals(1, result.nearerLayers.size());
        assertEquals(.7, result.nearerLayers.get(0).axialDepthM, .001);
    }

    @Test public void branchingMaskOnOneGroundPlaneDoesNotInventAnotherSurface() {
        int size = 192;
        int[] values = new int[size * size];
        double s = 1.0 / Math.sqrt(2.0);
        for (int i = 0; i < values.length; i++)
            values[i] = (int)Math.round(1500.0 / (s + s * ((i / size + .5 - 96) / 288)));
        MaskDepthEstimator.Result result = sample(size, values, i -> {
            int x = i % size, y = i / size;
            return (x >= 90 && x < 102 && y >= 92 && y < 144) ||
                (x >= 60 && x < 132 && y >= 92 && y < 104);
        }, 288);
        report("branching-ground-plane", result);
        assertEquals(MaskDepthEstimator.Status.KNOWN, result.status);
        assertTrue(result.nearerLayers.isEmpty());
    }

    private static MaskDepthEstimator.Result sample(int size, int[] values, IntPredicate foreground, double focal) {
        var frame = new MaskDepthEstimator.FrameIdentity("topology-probe", "capture", 1_000_000_000L, "camera_image");
        var calibration = new MaskDepthEstimator.Calibration(frame, size, size, size, size,
            new double[]{1.0 / size, 0, 0, 0, 1.0 / size, 0, 0, 0, 1}, "synthetic_calibration",
            new MaskDepthEstimator.Intrinsics(size, size, focal, focal, size / 2.0, size / 2.0));
        byte[] confidence = new byte[values.length];
        java.util.Arrays.fill(confidence, (byte)255);
        var depth = MaskDepthEstimator.DepthFrame.raw(frame, frame.cameraTimestampNs(), "camera_image", values, confidence, calibration, frame);
        var mask = new MaskDepthEstimator.ImageMask() {
            public int imageWidth() { return size; } public int imageHeight() { return size; }
            public int minX() { return 0; } public int minY() { return 0; }
            public int maxXExclusive() { return size; } public int maxYExclusive() { return size; }
            public boolean contains(int x, int y) {
                return x >= 0 && x < size && y >= 0 && y < size && foreground.test(y * size + x);
            }
        };
        return new MaskDepthEstimator().associate(List.of(new MaskDepthEstimator.Detection("surface", "unknown", frame, mask)), depth).get(0);
    }

    private static void report(String scene, MaskDepthEstimator.Result result) {
        System.out.println("DEPTH_PROBE " + scene + " status=" + result.status +
            " reason=" + result.reason + " median=" + result.axialDepthM + " nearer=" + result.nearerLayers.size() +
            " components=" + result.components.stream().map(x -> x.reason + "/" + x.interiorPixels + "/" + x.validPixels).toList() +
            " regions=" + result.nearerLayers.stream().map(x -> x.axialDepthM + "/" + x.inlierPixels).toList());
    }
}
