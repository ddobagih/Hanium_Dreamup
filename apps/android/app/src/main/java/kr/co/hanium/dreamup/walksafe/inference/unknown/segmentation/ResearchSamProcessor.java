package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import android.content.res.AssetManager;
import java.io.IOException;
import android.util.Log;
import java.util.List;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

/** Single-worker implementation of the frozen semantic_parts_hybrid observation and LK replay. */
final class ResearchSamProcessor implements AutoCloseable {
    private static final int MAX_ANALYSIS_EDGE = 640;
    private final ResearchSamAssets assets;
    private final FastSamDecoder decoder = new FastSamDecoder();
    private final ResearchSamPolicy policy = new ResearchSamPolicy();
    private final ResearchSamFlow flow = new ResearchSamFlow();
    private final Mat bgrSource = new Mat(), bgr = new Mat(), gray = new Mat();
    private final Mat graySource = new Mat();
    private byte[] packedBgr = new byte[0];
    private ResearchSamPrototypeGpu gpu;

    static ResearchSamProcessor load(AssetManager assets, boolean gpuRequested) throws IOException {
        // OpenCV must be loaded before constructing any Mat.
        var processor = new ResearchSamProcessor(ResearchSamAssets.get(assets));
        if (gpuRequested) {
            try { processor.gpu = ResearchSamPrototypeGpu.open(); }
            catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) { processor.useCpu(ex); }
        }
        return processor;
    }

    boolean usesGpuPrototype() { return gpu != null; }
    String prototypeRenderer() { return gpu == null ? "CPU" : gpu.renderer(); }

    private void useCpu(Throwable cause) {
        if (gpu != null) {
            gpu.close();
            gpu = null;
        }
        Log.w("WalkSafeSamTemporal", "PROTOTYPE_GPU_UNAVAILABLE backend=CPU reason=" + cause.getMessage());
    }

    private ResearchSamProcessor(ResearchSamAssets assets) { this.assets = assets; }

    record Frame(List<InstanceMask> observations, List<ResearchSamFlow.Box> boxes, int width, int height,
                 int rawCount, int rgbCount, int semanticCount, long inputNs, long decodeNs, long planeNs,
                 long contextNs, long baseNs, long prototypeNs, long distributionsNs, long rankNs,
                 long selectionNs, long rgbPolicyNs, long extensionNs, long partsNs, long flowNs,
                 boolean gpuPrototype) {}

    Frame observation(long captureNs, int width, int height, int[] argb, float[] detections, float[] prototypes) {
        long start = System.nanoTime();
        int bytes = Math.multiplyExact(argb.length, 3);
        if (packedBgr.length != bytes) packedBgr = new byte[bytes];
        for (int i = 0, at = 0; i < argb.length; i++) {
            int pixel = argb[i];
            packedBgr[at++] = (byte) pixel;
            packedBgr[at++] = (byte) (pixel >>> 8);
            packedBgr[at++] = (byte) (pixel >>> 16);
        }
        bgrSource.create(height, width, CvType.CV_8UC3);
        bgrSource.put(0, 0, packedBgr);
        return observe(captureNs, analysisSize(bgrSource, bgr), detections, prototypes, start);
    }

    // Relative to the original camera geometry; all LK and mask features use the same size.
    static Size analysisSize(int width, int height) {
        double scale = Math.min(1.0, (double) MAX_ANALYSIS_EDGE / Math.max(width, height));
        return new Size(Math.max(1, Math.rint(width * scale)), Math.max(1, Math.rint(height * scale)));
    }

    private static Mat analysisSize(Mat original, Mat scaled) {
        Size size = analysisSize(original.cols(), original.rows());
        if (size.width == original.cols() && size.height == original.rows()) return original;
        Imgproc.resize(original, scaled, size, 0, 0, Imgproc.INTER_AREA);
        return scaled;
    }

    // Package-private so Android replay can feed the exact BGR frames without camera YUV conversion.
    Frame observe(long captureNs, Mat image, float[] detections, float[] prototypes, long start) {
        long inputEnd = System.nanoTime();
        var pool = decoder.decodeResearch(detections, prototypes, image.cols(), image.rows());
        long decodeEnd = System.nanoTime();
        var planes = assets.planes(image, prototypes);
        ResearchSamFeatures.Rows rows;
        try {
            rows = ResearchSamFeatures.compute(pool.masks(), pool.rgbCount(), image, detections, prototypes,
                assets.protoMean, assets.protoStd, planes.rgb(), planes.context(), gpu);
        } catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) {
            if (gpu == null) throw ex;
            useCpu(ex);
            rows = ResearchSamFeatures.compute(pool.masks(), pool.rgbCount(), image, detections, prototypes,
                assets.protoMean, assets.protoStd, planes.rgb(), planes.context(), null);
        }
        long rankStart = System.nanoTime();
        double[] whole = assets.whole.predict(rows.whole()), surface = assets.surface.predict(rows.whole());
        double[] semantic = assets.semantic.predict(rows.semantic());
        long rankEnd = System.nanoTime();
        List<InstanceMask> observations = policy.select(pool.masks(), pool.rawCount(), pool.rgbCount(),
            whole, surface, semantic, planes.rgb(), captureNs);
        long selectionEnd = System.nanoTime();
        Imgproc.cvtColor(image, gray, Imgproc.COLOR_BGR2GRAY);
        var boxes = flow.update(captureNs, gray, observations);
        return new Frame(observations, boxes, image.cols(), image.rows(), pool.rawCount(), pool.rgbCount(), pool.masks().size(),
            inputEnd - start, decodeEnd - inputEnd, planes.rgbNanos(), planes.contextNanos(), rows.baseNanos(),
            rows.prototypeNanos(), rows.distributionNanos(), rankEnd - rankStart, selectionEnd - rankEnd,
            policy.rgbPolicyNanos(), policy.semanticExtensionNanos(), policy.partsNanos(), System.nanoTime() - selectionEnd,
            gpu != null && !pool.masks().isEmpty());
    }

    List<ResearchSamFlow.Box> intermediate(long captureNs, int width, int height, byte[] luma) {
        graySource.create(height, width, CvType.CV_8UC1);
        graySource.put(0, 0, luma);
        return flow.update(captureNs, analysisSize(graySource, gray), null);
    }

    List<ResearchSamFlow.Box> intermediate(long captureNs, Mat image) {
        Imgproc.cvtColor(image, gray, Imgproc.COLOR_BGR2GRAY);
        return flow.update(captureNs, gray, null);
    }

    void reset() {
        policy.reset();
        flow.close();
    }

    @Override public void close() {
        reset();
        if (gpu != null) gpu.close();
        graySource.release(); gray.release(); bgr.release(); bgrSource.release();
    }
}
