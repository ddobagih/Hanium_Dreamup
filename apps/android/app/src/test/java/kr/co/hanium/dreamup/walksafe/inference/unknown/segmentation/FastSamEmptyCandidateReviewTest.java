package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class FastSamEmptyCandidateReviewTest {
    private float[] detections() { return new float[FastSamDecoder.CHANNELS * FastSamDecoder.ANCHORS]; }
    private float[] prototypes() {
        float[] p = new float[FastSamDecoder.PROTO_SIZE * FastSamDecoder.PROTO_SIZE * FastSamDecoder.MASK_CHANNELS];
        Arrays.fill(p, 1f); return p;
    }
    private void candidate(float[] d, int anchor, float score, float coefficient) {
        int n = FastSamDecoder.ANCHORS;
        d[anchor] = .5f; d[n + anchor] = .5f; d[2*n + anchor] = .10f; d[3*n + anchor] = .10f;
        d[4*n + anchor] = score; d[5*n + anchor] = coefficient;
    }
    @Test public void productionDropsMasksAtOrBelowPointFortyFive() {
        float[] d = detections();
        candidate(d, 0, .44f, 1f);
        d[0] = .25f;
        candidate(d, 1, .45f, 1f);
        d[1] = .75f;
        candidate(d, 2, .46f, 1f);
        DecodeResult result = new FastSamDecoder().decode(d, prototypes(), 64, 64);
        assertEquals(1, result.instances().size());
        assertEquals(2, result.instances().get(0).anchorIndex());
    }
    @Test public void emptyHigherScoredMaskCannotSuppressTheValidOverlappingMask() {
        float[] d = detections(); candidate(d, 0, .99f, -1f); candidate(d, 1, .9f, 1f);
        DecodeResult result = new FastSamDecoder().decode(d, prototypes(), 64, 64);
        assertEquals(1, result.instances().size()); assertEquals(1, result.instances().get(0).anchorIndex());
        assertEquals(1, result.emptyMasksDropped());
    }
    @Test public void oneHundredEmptyCandidatesCannotOccupyAllReturnedSlots() {
        float[] d = detections();
        for (int i=0;i<100;i++) candidate(d, i, .99f, 0f);
        candidate(d, 100, .9f, 1f);
        DecodeResult result = new FastSamDecoder().decode(d, prototypes(), 64, 64);
        assertEquals(1, result.instances().size()); assertEquals(100, result.instances().get(0).anchorIndex());
        assertEquals(100, result.emptyMasksDropped());
    }
    @Test public void validOverlapStillUsesTheExistingNmsThreshold() {
        float[] d = detections(); candidate(d, 0, .99f, 1f); candidate(d, 1, .9f, 1f);
        DecodeResult result = new FastSamDecoder().decode(d, prototypes(), 64, 64);
        assertEquals(1, result.instances().size()); assertEquals(0, result.instances().get(0).anchorIndex());
    }
    @Test public void invalidMaskRefillHasABoundedProjectionBudget() {
        float[] d = detections(); for (int i=0;i<1_000;i++) candidate(d, i, .99f, -1f);
        DecodeResult result = new FastSamDecoder().decode(d, prototypes(), 64, 64);
        assertTrue(result.instances().isEmpty());
        assertEquals(200, result.selectedBeforeEmptyMaskFilter());
        assertTrue(result.prototypePixelsComputed() < 200L * FastSamDecoder.PROTO_SIZE * FastSamDecoder.PROTO_SIZE);
    }
}
