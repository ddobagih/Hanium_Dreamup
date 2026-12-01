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
    private final ResearchSamAssets.Forest budgetPriority;
    private final ResearchSamFlow flow = new ResearchSamFlow();
    private final Mat bgrSource = new Mat(), bgr = new Mat(), gray = new Mat();
    private final Mat graySource = new Mat();
    private byte[] packedBgr = new byte[0];
    enum GpuMode {
        CPU(false, false, false), PROTOTYPE(true, false, false), DISTRIBUTION(false, true, false),
        FOREST(false, false, true), EXPANDED(true, true, true);

        final boolean prototype, distribution, forest;
        GpuMode(boolean prototype, boolean distribution, boolean forest) {
            this.prototype = prototype;
            this.distribution = distribution;
            this.forest = forest;
        }

        static GpuMode parse(String mode) { return valueOf(mode.toUpperCase(java.util.Locale.ROOT)); }
    }

    private ResearchSamPrototypeGpu context;
    private ResearchSamPrototypeGpu prototype;
    private ResearchSamDistributionGpu distribution;
    private ResearchSamForestGpu semanticForest;

    static ResearchSamProcessor load(AssetManager assets, GpuMode mode) throws IOException {
        return load(assets, mode, false);
    }

    static ResearchSamProcessor load(AssetManager assets, GpuMode mode, boolean budgetSem8) throws IOException {
        // OpenCV must be loaded before constructing any Mat.
        var weights = ResearchSamAssets.get(assets);
        var processor = new ResearchSamProcessor(weights, budgetSem8 ? ResearchSamAssets.budgetPriority(assets) : null);
        if (mode != GpuMode.CPU) {
            try {
                processor.context = ResearchSamPrototypeGpu.open(mode.prototype);
                if (mode.prototype) processor.prototype = processor.context;
                if (mode.distribution) processor.distribution = ResearchSamDistributionGpu.open();
                if (mode.forest) processor.semanticForest = ResearchSamForestGpu.open(processor.assets.semantic);
            } catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) {
                processor.useCpu(ex);
            }
        }
        return processor;
    }

    String gpuRenderer() { return context == null ? "CPU" : context.renderer(); }

    private void closeGpu() {
        if (semanticForest != null) {
            semanticForest.close();
            semanticForest = null;
        }
        if (distribution != null) {
            distribution.close();
            distribution = null;
        }
        prototype = null;
        if (context != null) {
            context.close();
            context = null;
        }
    }

    private void useCpu(Throwable cause) {
        closeGpu();
        Log.w("WalkSafeSamTemporal", "SHADOW_GPU_UNAVAILABLE backend=CPU reason=" + cause.getMessage());
    }

    private ResearchSamProcessor(ResearchSamAssets assets, ResearchSamAssets.Forest budgetPriority) {
        this.assets = assets;
        this.budgetPriority = budgetPriority;
    }

    record BudgetAudit(List<InstanceMask> pool, List<ResearchSamPolicy.BudgetGroup> groups,
                       int[] inspected, int[] eligible, double[] probabilities,
                       int attempted, int baseCount, int added, long prefixNs, long refinementNs) {}

    record Frame(List<InstanceMask> observations, List<ResearchSamFlow.Box> boxes, int width, int height,
                 int rawCount, int rgbCount, int semanticCount, long inputNs, long decodeNs, long planeNs,
                 long contextNs, long baseNs, long prototypeNs, long distributionsNs, long rankNs,
                 long selectionNs, long rgbPolicyNs, long extensionNs, long partsNs, long flowNs,
                 boolean gpuPrototype, boolean gpuDistribution, boolean gpuForest, BudgetAudit budget) {}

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
        if (budgetPriority != null) return observeBudget(image, detections, prototypes, start);
        long inputEnd = System.nanoTime();
        var pool = decoder.decodeResearch(detections, prototypes, image.cols(), image.rows());
        long decodeEnd = System.nanoTime();
        var planes = assets.planes(image, prototypes);
        ResearchSamFeatures.Rows rows;
        try {
            rows = ResearchSamFeatures.compute(pool.masks(), pool.rgbCount(), image, detections, prototypes,
                assets.protoMean, assets.protoStd, planes.rgb(), planes.context(), prototype, distribution);
        } catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) {
            if (context == null) throw ex;
            useCpu(ex);
            rows = ResearchSamFeatures.compute(pool.masks(), pool.rgbCount(), image, detections, prototypes,
                assets.protoMean, assets.protoStd, planes.rgb(), planes.context(), null, null);
        }
        boolean nonempty = !pool.masks().isEmpty();
        boolean gpuPrototype = nonempty && prototype != null;
        boolean gpuDistribution = nonempty && distribution != null;
        long rankStart = System.nanoTime();
        double[] whole = assets.whole.predict(rows.whole()), surface = assets.surface.predict(rows.whole());
        boolean gpuForest = nonempty && semanticForest != null;
        double[] semantic;
        try {
            semantic = gpuForest ? semanticForest.predict(rows.semantic()) : assets.semantic.predict(rows.semantic());
        } catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) {
            if (!gpuForest) throw ex;
            useCpu(ex);
            gpuForest = false;
            semantic = assets.semantic.predict(rows.semantic());
        }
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
            gpuPrototype, gpuDistribution, gpuForest, null);
    }

    private Frame observeBudget(Mat image, float[] detections, float[] prototypes, long start) {
        long inputEnd = System.nanoTime();
        var decoderContext = decoder.budgetContext(detections, prototypes, image.cols(), image.rows());
        var high = decoderContext.base();
        long baseDecoded = System.nanoTime();
        var planes = assets.planes(image, prototypes);
        long wholeStart = System.nanoTime();
        var wholeRows = ResearchSamFeatures.budgetWhole(high.masks(), image);
        long wholeEnd = System.nanoTime();
        var whole = assets.whole.predict(wholeRows);
        var surface = assets.surface.predict(wholeRows);
        long baseRankEnd = System.nanoTime();
        var immutable = policy.budgetBase(high.masks(), high.rawCount(), high.rgbCount(), whole, surface, planes.rgb());
        long prefixEnd = System.nanoTime();
        var pool = decoderContext.inspect(immutable.owned(), budgetPriority);
        long inspected = System.nanoTime();
        int[] eligible = policy.budgetEligible(immutable, pool.masks(), pool.inspectedIndices());
        long filtered = System.nanoTime();
        ResearchSamFeatures.Rows rows;
        try {
            rows = ResearchSamFeatures.computeBudget(pool.masks(), eligible, image, detections, prototypes,
                assets.protoMean, assets.protoStd, planes.rgb(), planes.context(), prototype, distribution);
        } catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) {
            if (context == null) throw ex;
            useCpu(ex);
            rows = ResearchSamFeatures.computeBudget(pool.masks(), eligible, image, detections, prototypes,
                assets.protoMean, assets.protoStd, planes.rgb(), planes.context(), null, null);
        }
        boolean gpuPrototype = eligible.length != 0 && prototype != null;
        boolean gpuDistribution = eligible.length != 0 && distribution != null;
        boolean gpuForest = eligible.length != 0 && semanticForest != null;
        long semanticStart = System.nanoTime();
        double[] probabilities;
        try {
            probabilities = gpuForest ? semanticForest.predict(rows.semantic()) : assets.semantic.predict(rows.semantic());
        } catch (ResearchSamPrototypeGpu.Unavailable | LinkageError ex) {
            if (!gpuForest) throw ex;
            useCpu(ex);
            gpuForest = false;
            probabilities = assets.semantic.predict(rows.semantic());
        }
        long semanticEnd = System.nanoTime();
        var output = policy.budgetFinish(immutable, pool.masks(), eligible, probabilities);
        long end = System.nanoTime();
        return new Frame(output.observations(), List.of(), image.cols(), image.rows(), high.rawCount(), high.rgbCount(),
            eligible.length, inputEnd - start, baseDecoded - inputEnd + inspected - prefixEnd,
            planes.rgbNanos(), planes.contextNanos(), wholeEnd - wholeStart + rows.baseNanos(),
            rows.prototypeNanos(), rows.distributionNanos(), baseRankEnd - wholeEnd + semanticEnd - semanticStart,
            prefixEnd - baseRankEnd + filtered - inspected + end - semanticEnd, prefixEnd - baseRankEnd,
            end - prefixEnd, 0L, 0L, gpuPrototype, gpuDistribution, gpuForest,
            new BudgetAudit(pool.masks(), output.groups(), pool.inspectedIndices(), eligible, probabilities,
                pool.attempted(), output.baseCount(), output.added(), prefixEnd - start, end - prefixEnd));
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
        closeGpu();
        graySource.release(); gray.release(); bgr.release(); bgrSource.release();
    }
}
