package kr.co.hanium.dreamup.walksafe.depth.unknown;

import java.util.Arrays;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class MaskDepthForegroundRetentionTest {
    private static final int SIZE = 32;

    @Test public void intermediateDepthsCannotEraseSupportedNearForeground() {
        int[] depths = uniform(2200);
        for (int y = 1; y <= 30; y++) for (int x = 1; x <= 6; x++) depths[y * SIZE + x] = 700;
        MaskDepthEstimator.Result control = sample(depths, confidence(255));
        assertEquals(1, control.nearerLayers.size());
        for (int i = 0; i < 14; i++) depths[(i + 1) * SIZE + 7] = 800 + 100 * i;
        MaskDepthEstimator.Result bridged = sample(depths, confidence(255));
        assertEquals(1, bridged.nearerLayers.size());
        assertEquals(.7, bridged.nearerLayers.get(0).axialDepthM, .001);
        assertEquals(180, bridged.nearerLayers.get(0).inlierPixels);
        assertEquals(MaskDepthEstimator.Status.PARTIAL, bridged.status);
        assertNull(bridged.axialDepthM);
    }

    @Test public void diagonalForegroundHasTheSameSupportAsHorizontalForeground() {
        int[] horizontal = uniform(2200), diagonal = uniform(2200);
        for (int i = 1; i <= 30; i++) { horizontal[15 * SIZE + i] = 700; diagonal[i * SIZE + i] = 700; }
        MaskDepthEstimator.Result a = sample(horizontal, confidence(255));
        MaskDepthEstimator.Result b = sample(diagonal, confidence(255));
        assertEquals(1, a.nearerLayers.size());
        assertEquals(1, b.nearerLayers.size());
        assertEquals(a.nearerLayers.get(0).inlierPixels, b.nearerLayers.get(0).inlierPixels);
        assertEquals(MaskDepthEstimator.Status.PARTIAL, b.status);
    }

    @Test public void oneNearSpikeDoesNotBecomeAForegroundLayer() {
        int[] depths = uniform(2200); depths[15 * SIZE + 15] = 700;
        assertUnchangedBackground(sample(depths, confidence(255)));
    }

    @Test public void twoDiagonalSpikesDoNotBecomeAForegroundLayer() {
        int[] depths = uniform(2200); depths[15 * SIZE + 15] = 700; depths[16 * SIZE + 16] = 700;
        assertUnchangedBackground(sample(depths, confidence(255)));
    }

    @Test public void disconnectedNearPixelsDoNotBorrowEachOthersSupport() {
        int[] depths = uniform(2200);
        for (int y = 2; y < 30; y += 3) for (int x = 2; x < 30; x += 3) depths[y * SIZE + x] = 700;
        assertUnchangedBackground(sample(depths, confidence(255)));
    }

    @Test public void lowConfidenceSmallDiagonalRegionCannotUseStrongLocalException() {
        int[] depths = uniform(2200); byte[] confidence = confidence(255);
        for (int i = 1; i <= 30; i++) { depths[i * SIZE + i] = 700; confidence[i * SIZE + i] = (byte)160; }
        assertUnchangedBackground(sample(depths, confidence));
    }

    @Test public void ordinaryFivePercentDepthVariationStillProducesMeasuredDistance() {
        assertNoisySurfaceRemainsMeasured(50);
    }

    @Test public void ordinaryTenPercentDepthVariationStillProducesMeasuredDistance() {
        assertNoisySurfaceRemainsMeasured(100);
    }

    @Test public void separatedNearPatchesRemainSeparateRegions() {
        int[] depths = uniform(2200);
        for (int y = 3; y < 9; y++) for (int x = 3; x < 8; x++) depths[y * SIZE + x] = 700;
        for (int y = 20; y < 26; y++) for (int x = 20; x < 25; x++) depths[y * SIZE + x] = 700;
        MaskDepthEstimator.Result result = sample(depths, confidence(255));
        assertEquals(2, result.nearerLayers.size());
        assertTrue(result.nearerLayers.stream().allMatch(layer -> layer.inlierPixels == 30));
    }

    @Test public void aUniformBackgroundStillHasNoNearerLayer() {
        assertUnchangedBackground(sample(uniform(2200), confidence(255)));
    }


    @Test public void cornerOnlyBranchingNearSupportCannotApproveTheFarWholeDistance() {
        int[] depths=uniform(2200);
        for(int y=8;y<20;y++)for(int x=8;x<20;x++)if((x+y)%2==0)depths[y*SIZE+x]=700;
        MaskDepthEstimator.Result result=sample(depths,confidence(255));
        assertEquals(MaskDepthEstimator.Status.UNKNOWN,result.status);
        assertNull(result.axialDepthM);
        assertTrue(result.nearerLayers.isEmpty());
    }

    @Test public void aMinimalForegroundPatchSurvivesPlanarBackgroundCertification() {
        int[] depths=new int[SIZE*SIZE];
        for(int i=0;i<depths.length;i++)depths[i]=(int)Math.round(2200.0/(1+.003*(i/SIZE)));
        for(int y=3;y<9;y++)for(int x=3;x<8;x++)depths[y*SIZE+x]=700;
        MaskDepthEstimator.Result result=sample(depths,confidence(255));
        assertEquals(MaskDepthEstimator.Status.PARTIAL,result.status);
        assertEquals(1,result.nearerLayers.size());
        assertEquals(.7,result.nearerLayers.get(0).axialDepthM,.001);
        assertEquals(30,result.nearerLayers.get(0).inlierPixels);
    }


    @Test public void aTinyAxialCoreCannotLaunderCornerOnlyNoiseIntoLocalSupport() {
        int[] depths=uniform(2200);
        for(int y=8;y<20;y++)for(int x=8;x<20;x++)if((x+y)%2==0)depths[y*SIZE+x]=700;
        for(int y=8;y<12;y++)for(int x=8;x<11;x++)depths[y*SIZE+x]=700;
        MaskDepthEstimator.Result result=sample(depths,confidence(255));
        assertEquals(MaskDepthEstimator.Status.UNKNOWN,result.status);
        assertNull(result.axialDepthM);
        assertTrue(result.nearerLayers.isEmpty());
    }


    @Test public void twoCrossingThinForegroundLinesKeepTheirMeasuredNearRegion() {
        int[] depths=uniform(2200);
        for(int i=1;i<=30;i++){depths[i*SIZE+i]=700;depths[i*SIZE+(SIZE-1-i)]=700;}
        MaskDepthEstimator.Result result=sample(depths,confidence(255));
        assertEquals(MaskDepthEstimator.Status.PARTIAL,result.status);
        assertEquals(1,result.nearerLayers.size());
        assertEquals(.7,result.nearerLayers.get(0).axialDepthM,.001);
        assertEquals(60,result.nearerLayers.get(0).inlierPixels);
    }

    @Test public void threeThinDiagonalBranchesKeepTheirMeasuredNearRegion() {
        int[] depths=uniform(2200);
        for(int i=0;i<=14;i++){
            depths[(16-i)*SIZE+(16-i)]=700;
            depths[(16-i)*SIZE+(16+i)]=700;
            depths[(16+i)*SIZE+(16+i)]=700;
        }
        MaskDepthEstimator.Result result=sample(depths,confidence(255));
        assertEquals(MaskDepthEstimator.Status.PARTIAL,result.status);
        assertEquals(1,result.nearerLayers.size());
        assertEquals(.7,result.nearerLayers.get(0).axialDepthM,.001);
        assertEquals(43,result.nearerLayers.get(0).inlierPixels);
    }

    private static void assertNoisySurfaceRemainsMeasured(int amplitudeMm) {
        int[] depths = new int[SIZE * SIZE];
        for (int i = 0; i < depths.length; i++) depths[i] = 1000 + (i % 5 - 2) * amplitudeMm / 2;
        MaskDepthEstimator.Result result = sample(depths, confidence(255));
        assertEquals(MaskDepthEstimator.Status.KNOWN, result.status);
        assertTrue(result.nearerLayers.isEmpty());
        assertEquals(1.0, result.axialDepthM, .05);
    }

    private static void assertUnchangedBackground(MaskDepthEstimator.Result result) {
        assertEquals(MaskDepthEstimator.Status.KNOWN, result.status);
        assertTrue(result.nearerLayers.isEmpty());
        assertEquals(2.2, result.axialDepthM, .001);
    }

    private static MaskDepthEstimator.Result sample(int[] depths, byte[] confidence) {
        MaskDepthEstimator.FrameIdentity frame = new MaskDepthEstimator.FrameIdentity("foreground-test", "frame", 1_000_000_000L, "camera_image");
        MaskDepthEstimator.Calibration calibration = new MaskDepthEstimator.Calibration(frame, SIZE, SIZE, SIZE, SIZE,
            new double[]{1.0 / SIZE, 0, 0, 0, 1.0 / SIZE, 0, 0, 0, 1}, "synthetic_calibration",
            new MaskDepthEstimator.Intrinsics(SIZE, SIZE, SIZE, SIZE, SIZE / 2.0, SIZE / 2.0));
        MaskDepthEstimator.ImageMask mask = new MaskDepthEstimator.ImageMask() {
            public int imageWidth() { return SIZE; } public int imageHeight() { return SIZE; }
            public int minX() { return 0; } public int minY() { return 0; }
            public int maxXExclusive() { return SIZE; } public int maxYExclusive() { return SIZE; }
            public boolean contains(int x, int y) { return x >= 0 && x < SIZE && y >= 0 && y < SIZE; }
        };
        MaskDepthEstimator.DepthFrame depth = MaskDepthEstimator.DepthFrame.raw(frame, frame.cameraTimestampNs(), "camera_image", depths, confidence, calibration, frame);
        return new MaskDepthEstimator().associate(List.of(new MaskDepthEstimator.Detection("object", "unknown", frame, mask)), depth).get(0);
    }
    private static int[] uniform(int millimeters) { int[] values = new int[SIZE * SIZE]; Arrays.fill(values, millimeters); return values; }
    private static byte[] confidence(int value) { byte[] values = new byte[SIZE * SIZE]; Arrays.fill(values, (byte)value); return values; }
}
