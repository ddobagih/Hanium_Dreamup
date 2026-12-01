package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.opencv.android.OpenCVLoader;
import org.opencv.core.CvType;
import org.opencv.core.Mat;

@RunWith(AndroidJUnit4.class)
public final class ResearchSamBudgetFeaturesTest {
    private static final int SIZE = 8;

    @Test public void subsetUsesBoundedRelationshipsAndOriginalAnchorsInRequestedOrder() {
        assertTrue("OpenCV is unavailable", OpenCVLoader.initLocal());
        InstanceMask large = square(1, 6, 678, .85f);
        InstanceMask selectedHigh = square(2, 4, 73, .45f);
        InstanceMask small = square(3, 2, 105, .35f);
        InstanceMask newMask = square(0, SIZE, 981, .18f);
        List<InstanceMask> high = List.of(large, selectedHigh, small);
        List<InstanceMask> bounded = List.of(large, selectedHigh, small, newMask);
        int[] selected = {3, 1};
        int anchors = FastSamDecoder.ANCHORS, channels = FastSamDecoder.MASK_CHANNELS;
        int protoSize = FastSamDecoder.PROTO_SIZE;
        float[] detections = new float[FastSamDecoder.CHANNELS * anchors];
        detections[5 * anchors + selectedHigh.anchorIndex()] = 3;
        detections[6 * anchors + selectedHigh.anchorIndex()] = 4;
        detections[5 * anchors + newMask.anchorIndex()] = -1;
        float[] prototypes = new float[protoSize * protoSize * channels];
        float[] mean = new float[channels], std = new float[channels];
        Arrays.fill(prototypes, .5f);
        Arrays.fill(std, 1f);
        mean[0] = .25f;
        std[0] = .5f;
        float[] rgb = new float[SIZE * SIZE], context = new float[rgb.length];
        Arrays.fill(rgb, .25f);
        Arrays.fill(context, .75f);
        Mat bgr = Mat.zeros(SIZE, SIZE, CvType.CV_8UC3);
        try {
            var full = ResearchSamFeatures.compute(bounded, high.size(), bgr, detections, prototypes,
                mean, std, rgb, context, null, null);
            float[][] whole = ResearchSamFeatures.budgetWhole(high, bgr);
            assertEquals(high.size(), whole.length);
            for (int k = 0; k < whole.length; k++) {
                assertEquals(47, whole[k].length);
                assertArrayEquals(full.whole()[k], whole[k], 0f);
            }
            assertEquals((float) Math.log1p(1), whole[1][24], 0f);

            var budget = ResearchSamFeatures.computeBudget(bounded, selected, bgr, detections,
                prototypes, mean, std, rgb, context, null, null);
            assertEquals(0, budget.whole().length);
            float[][] rows = budget.semantic();
            assertEquals(selected.length, rows.length);
            for (int k = 0; k < selected.length; k++) {
                assertEquals(163, rows[k].length);
                assertArrayEquals(full.semantic()[selected[k]], rows[k], 0f);
                assertEquals(.5f, rows[k][47], 1e-6f);
                assertEquals(.25f, rows[k][143], 0f);
                assertEquals(.75f, rows[k][153], 0f);
            }
            assertEquals((float) Math.log1p(2), rows[1][24], 0f);
            assertEquals(-1f, rows[0][111], 0f);
            assertEquals(.6f, rows[1][111], 0f);
            assertEquals(.8f, rows[1][112], 0f);
        } finally {
            bgr.release();
        }
    }

    @Test public void emptySelectionDoesNotReadImageOrTensors() {
        assertEquals(0, ResearchSamFeatures.budgetWhole(List.of(), null).length);
        var rows = ResearchSamFeatures.computeBudget(List.of(square(1, 2, 67, .4f)), new int[0],
            null, null, null, null, null, null, null, null, null);
        assertEquals(0, rows.whole().length);
        assertEquals(0, rows.semantic().length);
        assertEquals(0, rows.baseNanos());
        assertEquals(0, rows.prototypeNanos());
        assertEquals(0, rows.distributionNanos());
    }

    private static InstanceMask square(int start, int side, int anchor, float score) {
        int end = start + side, area = side * side;
        BitSet bits = new BitSet(area);
        bits.set(0, area);
        return new InstanceMask(SIZE, SIZE, start, start, end, end, area, anchor,
            start, start, end, end, score, bits);
    }
}
