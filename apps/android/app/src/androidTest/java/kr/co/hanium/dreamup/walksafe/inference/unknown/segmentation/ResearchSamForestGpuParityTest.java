package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assume.assumeTrue;

import android.app.ActivityManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class ResearchSamForestGpuParityTest {
    @Test public void dispatchMatchesCpuBitsAtThresholds() throws IOException {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var activityManager = context.getSystemService(ActivityManager.class);
        assumeTrue("GLES 3.1 is required", activityManager.getDeviceConfigurationInfo().reqGlEsVersion >= 0x00030001);

        float lower = Math.nextUp(1f), upper = Math.nextUp(lower);
        // The midpoint rounds up as binary32, but upper must take the CPU's right branch.
        double halfway = ((double) lower + upper) / 2;
        var forest = forest(halfway, upper);
        float[][] probes = {
            {lower, -Float.MIN_VALUE}, {upper, -Float.MIN_VALUE},
            {lower, -0f}, {lower, 0f}, {upper, -0f}, {upper, 0f},
            {upper, Float.MIN_VALUE}, {upper, Float.NaN},
            {upper, Float.intBitsToFloat(0xffc0007b)}, {Float.NaN, -Float.MIN_VALUE},
            {-Float.MAX_VALUE, Float.NEGATIVE_INFINITY}, {Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY},
            {Float.MAX_VALUE, Float.MAX_VALUE}, {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY}
        };
        float[][] rows = new float[529][]; // More than one dispatch; repeat tied feature rows.
        for (int i = 0; i < rows.length; i++) rows[i] = probes[i % probes.length];

        try (var egl = ResearchSamPrototypeGpu.open(false); var gpu = ResearchSamForestGpu.open(forest)) {
            assertBits(forest.predict(rows), gpu.predict(rows));
            assertEquals(0, gpu.predict(new float[0][]).length);
            assertBits(forest.predict(probes), gpu.predict(probes));
        }
    }

    private static ResearchSamAssets.Forest forest(double halfway, double upper) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(0x53414d31);
            out.writeShort(2);
            out.writeShort(35); // A second (partial) 32-lane workgroup.
            out.writeInt(7);
            branch(out, 1, 2, 0, halfway);
            branch(out, 3, 4, 1, -(double) Float.MIN_VALUE / 2);
            branch(out, 5, 6, 1, -0.0);
            leaf(out, .12345678901234567);
            leaf(out, .25);
            leaf(out, .5);
            leaf(out, .78901234567890123);
            // For {upper, 0}, both additions individually tie when added after 0.5.
            for (int tree = 1; tree < 32; tree++) {
                out.writeInt(1);
                leaf(out, tree <= 2 ? 0x1.0p-54 : 0);
            }
            stump(out, -Double.MAX_VALUE, .0625, 0);
            stump(out, Double.MAX_VALUE, 0, .125);
            stump(out, upper, 0, .0078125);
        }
        return new ResearchSamAssets.Forest(bytes.toByteArray(), 2);
    }

    private static void stump(DataOutputStream out, double threshold, double yes, double no) throws IOException {
        out.writeInt(3);
        branch(out, 1, 2, 0, threshold);
        leaf(out, yes);
        leaf(out, no);
    }

    private static void branch(DataOutputStream out, int left, int right, int feature, double threshold) throws IOException {
        out.writeInt(left);
        out.writeInt(right);
        out.writeShort(feature);
        out.writeDouble(threshold);
    }

    private static void leaf(DataOutputStream out, double value) throws IOException {
        out.writeInt(-1);
        out.writeDouble(value);
    }

    private static void assertBits(double[] expected, double[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++)
            assertEquals("row " + i, Double.doubleToRawLongBits(expected[i]), Double.doubleToRawLongBits(actual[i]));
    }
}
