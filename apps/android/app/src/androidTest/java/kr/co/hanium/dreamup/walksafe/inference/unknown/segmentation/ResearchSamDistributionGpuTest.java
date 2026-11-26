package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.function.IntPredicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.opencv.android.OpenCVLoader;
import org.opencv.core.CvType;
import org.opencv.core.Mat;

@RunWith(AndroidJUnit4.class)
public final class ResearchSamDistributionGpuTest {
    private static final int WIDTH = 141, HEIGHT = 22, FIRST_COLUMN = 47 + 96;
    private static final float[] CUTOFFS = {0f, Math.nextDown(.15f), .15f, Math.nextUp(.15f),
        Math.nextDown(.5f), .5f, Math.nextUp(.5f), Math.nextDown(.8f), .8f, Math.nextUp(.8f), 1f};

    @Test public void distributionsMatchSortedRanksAndCpuExterior() {
        requireOptIn();
        assertTrue("OpenCV is unavailable", OpenCVLoader.initLocal());
        float[] rgb = new float[WIDTH * HEIGHT], context = new float[rgb.length];
        for (int p = 0; p < rgb.length; p++) {
            int x = p % WIDTH, y = p / WIDTH;
            rgb[p] = y == 1 ? .15f : y < 3 ? CUTOFFS[x % CUTOFFS.length] : (p * 2671 % 3863) / 3863f;
            context[p] = y == 1 ? .8f : y < 3 ? CUTOFFS[(2 * x + 3) % CUTOFFS.length]
                : Float.intBitsToFloat(0x3effff00 + p * 313 % 513);
        }
        List<InstanceMask> masks = new ArrayList<>();
        masks.add(mask(0, 0, WIDTH, HEIGHT, p -> true));
        masks.add(mask(65, 1, 139, 2, p -> true)); // All equal, with a non-contiguous full ROI.
        masks.add(mask(64, 4, 65, 5, p -> true));  // One pixel, starting in the second 64-bit word.
        masks.add(mask(30, 3, WIDTH, HEIGHT, p -> p % 101 == 7)); // Sparse across all three words.
        masks.add(mask(30, 2, 102, 3, p -> p % WIDTH == 31 || p % WIDTH == 101)); // Interpolates all ranks.
        masks.add(mask(0, 0, WIDTH, 1, p -> true)); // Exact ties and adjacent binary32 cutoffs.
        for (int i = masks.size(); i < 19; i++) {
            int seed = i;
            masks.add(mask(62 + i % 5, 2 + i % 3, WIDTH - i % 4, HEIGHT - i % 3,
                p -> (p * seed % 19) < 10));
        }

        float[] detections = new float[FastSamDecoder.CHANNELS * FastSamDecoder.ANCHORS];
        int channels = FastSamDecoder.MASK_CHANNELS, size = FastSamDecoder.PROTO_SIZE;
        float[] prototypes = new float[size * size * channels], mean = new float[channels], std = new float[channels];
        Arrays.fill(std, 1f);
        Mat bgr = Mat.zeros(HEIGHT, WIDTH, CvType.CV_8UC3);
        try (var egl = ResearchSamPrototypeGpu.open(false); var gpu = ResearchSamDistributionGpu.open()) {
            var empty = ResearchSamFeatures.compute(List.of(), 0, bgr, detections, prototypes, mean, std,
                rgb, context, null, gpu);
            assertEquals(0, empty.semantic().length);
            assertEquals(0L, empty.distributionNanos());
            var cpu = ResearchSamFeatures.compute(masks, 7, bgr, detections, prototypes, mean, std,
                rgb, context, null, null);
            var actual = ResearchSamFeatures.compute(masks, 7, bgr, detections, prototypes, mean, std,
                rgb, context, null, gpu);
            assertTrue(actual.distributionNanos() > 0);
            assertEquals(masks.size(), actual.semantic().length);
            for (int i = 0; i < masks.size(); i++) {
                assertPlane(masks.get(i), rgb, cpu.semantic()[i], actual.semantic()[i], FIRST_COLUMN, i);
                assertPlane(masks.get(i), context, cpu.semantic()[i], actual.semantic()[i], FIRST_COLUMN + 10, i);
            }
            assertEquals(0f, actual.semantic()[1][FIRST_COLUMN + 1], 0f);
            assertEquals(0f, actual.semantic()[1][FIRST_COLUMN + 11], 0f);
            assertEquals(0f, actual.semantic()[0][FIRST_COLUMN + 9], 0f);
            assertEquals(0f, actual.semantic()[0][FIRST_COLUMN + 19], 0f);
        } finally {
            bgr.release();
        }
    }

    @Test public void nonfiniteDeviceSampleDoesNotPublishPartialBatch() {
        requireOptIn();
        float[] first = new float[20], second = new float[20];
        Arrays.fill(first, -1f);
        Arrays.fill(second, -1f);
        try (var egl = ResearchSamPrototypeGpu.open(false); var gpu = ResearchSamDistributionGpu.open()) {
            gpu.begin(new float[]{.15f, .5f}, new float[]{.8f, Float.NaN}, 2, 1, 0);
            gpu.append(new long[]{1L}, 0, 0, 1, 1, first);
            gpu.append(new long[]{2L}, 0, 0, 1, 1, second);
            try {
                gpu.flush();
                fail("Nonfinite sample accepted by GLES distribution");
            } catch (ResearchSamPrototypeGpu.Unavailable expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("device moments or sample counts"));
            }
        }
        for (float value : first) assertEquals(-1f, value, 0f);
        for (float value : second) assertEquals(-1f, value, 0f);
    }

    private static void requireOptIn() {
        assumeTrue("Explicit -e fastSamTemporalReplay true is required", "true".equals(
            InstrumentationRegistry.getArguments().getString("fastSamTemporalReplay")));
    }

    private static InstanceMask mask(int left, int top, int right, int bottom, IntPredicate select) {
        BitSet bits = new BitSet();
        for (int y = top; y < bottom; y++) for (int x = left; x < right; x++) {
            if (select.test(y * WIDTH + x)) bits.set((y - top) * (right - left) + x - left);
        }
        return new InstanceMask(WIDTH, HEIGHT, left, top, right, bottom, bits.cardinality(), 0,
            left, top, right, bottom, .8f, bits);
    }

    private static void assertPlane(InstanceMask mask, float[] plane, float[] cpu, float[] actual, int base, int row) {
        float[] ordered = new float[mask.area()];
        int at = 0, lt15 = 0, ge50 = 0, ge80 = 0;
        double sum = 0., squares = 0.;
        for (int y = mask.maskTop(); y < mask.maskBottomExclusive(); y++) {
            for (int x = mask.maskLeft(); x < mask.maskRightExclusive(); x++) {
                if (!mask.contains(x, y)) continue;
                float v = plane[y * WIDTH + x];
                ordered[at++] = v;
                sum += v;
                if (v < .15f) lt15++;
                if (v >= .5f) ge50++;
                if (v >= .8f) ge80++;
            }
        }
        assertEquals(ordered.length, at);
        double mean = sum / at;
        for (float v : ordered) squares += (v - mean) * (v - mean);
        Arrays.sort(ordered);
        String message = "row " + row + ", plane at " + base;
        assertEquals(message, (float) mean, actual[base], 3e-7f);
        assertEquals(message, (float) Math.sqrt(squares / at), actual[base + 1], 3e-7f);
        double[] quantiles = {.1, .5, .9};
        for (int q = 0; q < quantiles.length; q++) {
            double rank = (at - 1) * quantiles[q];
            int lo = (int) rank, hi = (int) Math.ceil(rank);
            float expected = (float) (ordered[lo] + ((double) ordered[hi] - ordered[lo]) * (rank - lo));
            assertEquals(message, expected, actual[base + 2 + q], 0f);
        }
        assertEquals(message, (float) ((double) lt15 / at), actual[base + 5], 0f);
        assertEquals(message, (float) ((double) ge50 / at), actual[base + 6], 0f);
        assertEquals(message, (float) ((double) ge80 / at), actual[base + 7], 0f);
        assertEquals(message, Float.floatToRawIntBits(cpu[base + 8]), Float.floatToRawIntBits(actual[base + 8]));
        assertEquals(message, Float.floatToRawIntBits(cpu[base + 9]), Float.floatToRawIntBits(actual[base + 9]));
    }
}
