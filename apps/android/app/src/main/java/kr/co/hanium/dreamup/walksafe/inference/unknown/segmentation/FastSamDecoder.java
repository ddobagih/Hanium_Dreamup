package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.List;
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamModelContract;

/** Fixed FastSAM-s 768 FP32 decoder. Stateless, thread-safe and free of Android dependencies. */
public final class FastSamDecoder {
    public static final int INPUT_SIZE = 768, ANCHORS = 12096, CHANNELS = 37;
    public static final int PROTO_SIZE = 192, MASK_CHANNELS = 32, MAX_DETECTIONS = 100;
    /** Empty masks may refill the result, with bounded extra CPU work on mobile hardware. */
    private static final int MAX_MASK_ATTEMPTS = MAX_DETECTIONS * 2;
    public static final float CONFIDENCE = .45f, NMS_IOU = .7f;
    private static final float FROZEN_RESEARCH_CONFIDENCE = .25f;

    private static final class Candidate {
        final int anchor;
        final float score, left, top, right, bottom;
        Candidate(int anchor, float score, float left, float top, float right, float bottom) {
            this.anchor = anchor; this.score = score; this.left = left; this.top = top;
            this.right = right; this.bottom = bottom;
        }
    }

    /**
     * detections: [1,37,12096] channel-major, normalized xywh, one score, 32 coefficients.
     * prototypes: [1,192,192,32] NHWC. Both arrays are borrowed only during this call.
     */
    public DecodeResult decode(float[] detections, float[] prototypes, int originalWidth, int originalHeight) {
        return decode(detections, prototypes, originalWidth, originalHeight, null);
    }

    record ResearchPool(List<InstanceMask> masks, int rawCount, int rgbCount) {}

    record BudgetPool(List<InstanceMask> masks, int[] inspectedIndices, int attempted) {
        BudgetPool {
            masks = List.copyOf(masks);
            inspectedIndices = inspectedIndices.clone();
        }

        @Override public int[] inspectedIndices() { return inspectedIndices.clone(); }
    }

    /** Per-frame context. The caller must keep the borrowed tensors unchanged until inspection completes. */
    BudgetContext budgetContext(float[] detections, float[] prototypes, int width, int height) {
        validate(detections, prototypes, width, height);
        return new BudgetContext(detections, prototypes, width, height);
    }

    static final class BudgetContext {
        private static final int HIGH_LIMIT = 200, LOW_LIMIT = 300, DECODE_BUDGET = 12, REFINE_BUDGET = 8;
        private final float[] detections, prototypes;
        private final int width, height, margin;
        private final List<Candidate> candidates;
        private final MaskWorkspace workspace;
        // Zero = not in the high selection; -1 = selected but empty; positive = high index + 1.
        private final short[] highIndices = new short[ANCHORS];
        private final ResearchPool base;

        private BudgetContext(float[] detections, float[] prototypes, int width, int height) {
            this.detections = detections;
            this.prototypes = prototypes;
            this.width = width;
            this.height = height;
            margin = Math.max(1, roundEven(Math.max(width, height) / (double) PROTO_SIZE));
            workspace = new MaskWorkspace(width, height);
            candidates = candidates(detections, .05f);
            List<Candidate> selected = select(FROZEN_RESEARCH_CONFIDENCE, HIGH_LIMIT);
            List<InstanceMask> masks = new ArrayList<>(selected.size());
            int rawCount = 0;
            for (int visited = 0; visited < selected.size(); visited++) {
                Candidate candidate = selected.get(visited);
                InstanceMask mask = decodeMask(candidate);
                if (mask == null) {
                    highIndices[candidate.anchor] = -1;
                    continue;
                }
                masks.add(mask);
                highIndices[candidate.anchor] = (short) masks.size();
                if (visited < MAX_DETECTIONS) rawCount++;
            }
            base = new ResearchPool(List.copyOf(masks), rawCount, masks.size());
        }

        ResearchPool base() { return base; }

        /** Ownership is given in the unchanged high-mask index space. */
        BudgetPool inspect(BitSet owned, ResearchSamAssets.Forest priority) {
            Candidate[] ranked = new Candidate[DECODE_BUDGET];
            double[] ranks = new double[DECODE_BUDGET];
            float[] row = new float[44];
            int rankCount = 0;
            for (Candidate candidate : select(.05f, LOW_LIMIT)) {
                int index = highIndices[candidate.anchor];
                if (index > 0 && owned.get(index - 1)) continue;
                rawFeatures(candidate, row);
                double score = priority.predict(row);
                // Keep only the top budget, with ties left in their original NMS order.
                int slot = rankCount;
                while (slot > 0 && score > ranks[slot - 1]) slot--;
                if (slot == DECODE_BUDGET) continue;
                rankCount = Math.min(rankCount + 1, DECODE_BUDGET);
                int shift = rankCount - slot - 1;
                if (shift > 0) {
                    System.arraycopy(ranked, slot, ranked, slot + 1, shift);
                    System.arraycopy(ranks, slot, ranks, slot + 1, shift);
                }
                ranked[slot] = candidate;
                ranks[slot] = score;
            }
            List<InstanceMask> masks = new ArrayList<>(base.rgbCount + REFINE_BUDGET);
            masks.addAll(base.masks);
            int[] inspected = new int[REFINE_BUDGET];
            int successful = 0, attempted = 0;
            while (attempted < rankCount && successful < REFINE_BUDGET) {
                Candidate candidate = ranked[attempted++];
                int index = highIndices[candidate.anchor];
                if (index < 0) continue;
                if (index == 0) {
                    InstanceMask mask = decodeMask(candidate);
                    if (mask == null) continue;
                    index = masks.size() + 1;
                    masks.add(mask);
                }
                inspected[successful++] = index - 1;
            }
            return new BudgetPool(masks, Arrays.copyOf(inspected, successful), attempted);
        }

        private List<Candidate> select(float confidence, int limit) {
            List<Candidate> selected = new ArrayList<>(limit);
            candidates:
            for (Candidate candidate : candidates) {
                if (selected.size() == limit || !(candidate.score > confidence)) break;
                for (Candidate accepted : selected)
                    if (!(iou(candidate, accepted) <= NMS_IOU)) continue candidates;
                selected.add(candidate);
            }
            return selected;
        }

        private InstanceMask decodeMask(Candidate candidate) {
            workspace.box(candidate);
            workspace.crop();
            if (workspace.emptyRoi() || !workspace.loadCoefficients(detections, candidate.anchor)) return null;
            workspace.project(prototypes);
            BitSet bits = workspace.interpolate();
            return workspace.area == 0 ? null : tightMask(bits, workspace.area, candidate, width, height,
                workspace.roiLeft, workspace.roiTop, workspace.roiRight, workspace.roiBottom);
        }

        private void rawFeatures(Candidate candidate, float[] row) {
            workspace.box(candidate);
            float l = workspace.left, t = workspace.top, r = workspace.right, b = workspace.bottom;
            row[0] = candidate.score;
            row[1] = (float) (l / (double) width);
            row[2] = (float) (t / (double) height);
            row[3] = (float) (r / (double) width);
            row[4] = (float) (b / (double) height);
            row[5] = (float) ((l + r) / (2.0 * width));
            row[6] = (float) ((t + b) / (2.0 * height));
            double aspect = Math.log(Math.max(1.0, r - l) / Math.max(1.0, b - t));
            row[7] = (float) Math.max(-4.0, Math.min(aspect, 4.0));
            row[8] = l <= margin ? 1f : 0f;
            row[9] = t <= margin ? 1f : 0f;
            row[10] = r >= width - margin ? 1f : 0f;
            row[11] = b >= height - margin ? 1f : 0f;
            float normSquared = 0f;
            for (int ch = 0; ch < MASK_CHANNELS; ch++) {
                float c = detections[(ch + 5) * ANCHORS + candidate.anchor];
                row[12 + ch] = c;
                normSquared += c * c;
            }
            float norm = Math.max(1e-8f, (float) Math.sqrt(normSquared));
            for (int ch = 12; ch < row.length; ch++) row[ch] /= norm;
        }
    }

    ResearchPool decodeResearch(float[] detections, float[] prototypes, int width, int height) {
        int[] prefixes = new int[2];
        var decoded = decode(detections, prototypes, width, height, prefixes);
        return new ResearchPool(decoded.instances(), prefixes[0], prefixes[1]);
    }

    private DecodeResult decode(float[] detections, float[] prototypes, int originalWidth,
            int originalHeight, int[] prefixes) {
        boolean research = prefixes != null;
        int limit = research ? 300 : MAX_DETECTIONS;
        float confidence = research ? .05f : CONFIDENCE;
        long begin = System.nanoTime();
        validate(detections, prototypes, originalWidth, originalHeight);
        List<Candidate> candidates = candidates(detections, confidence);
        List<Candidate> selected = new ArrayList<>(limit);
        MaskWorkspace workspace = new MaskWorkspace(originalWidth, originalHeight);
        List<InstanceMask> masks = new ArrayList<>(limit);
        long projectionNanos = 0, interpolationNanos = 0, protoPixels = 0, outputPixels = 0;
        int maskAttempts = 0, consideredMasks = 0;
        for (Candidate candidate : candidates) {
            if (selected.size() == limit) break;
            boolean suppressed = false;
            for (Candidate accepted : selected) {
                if (iou(candidate, accepted) > NMS_IOU) { suppressed = true; break; }
            }
            if (suppressed) continue;
            // The frozen pools cap box NMS before removing empty masks, unlike the production decoder.
            if (research) selected.add(candidate);
            workspace.box(candidate);
            workspace.crop();
            if (workspace.emptyRoi() || !workspace.loadCoefficients(detections, candidate.anchor)) {
                consideredMasks++;
                continue;
            }
            if (!research && maskAttempts >= MAX_MASK_ATTEMPTS) break;
            consideredMasks++;
            maskAttempts++;
            long projectionStart = System.nanoTime();
            protoPixels += workspace.project(prototypes);
            projectionNanos += System.nanoTime() - projectionStart;
            long interpolateStart = System.nanoTime();
            BitSet bits = workspace.interpolate();
            int area = workspace.area;
            int roiLeft = workspace.roiLeft, roiTop = workspace.roiTop;
            int roiRight = workspace.roiRight, roiBottom = workspace.roiBottom;
            outputPixels += (long) (roiRight - roiLeft) * (roiBottom - roiTop);
            if (area > 0) {
                if (research) {
                    masks.add(tightMask(bits, area, candidate, originalWidth, originalHeight,
                        roiLeft, roiTop, roiRight, roiBottom));
                    if (candidate.score > FROZEN_RESEARCH_CONFIDENCE) {
                        if (selected.size() <= 100) prefixes[0]++;
                        if (selected.size() <= 200) prefixes[1]++;
                    }
                    interpolationNanos += System.nanoTime() - interpolateStart;
                    continue;
                }
                // Only a nonempty supported mask may suppress another box or occupy a result.
                selected.add(candidate);
                // FastSAMPredictor adjusts returned boxes after mask assembly; masks stay unchanged.
                float left = workspace.left, top = workspace.top, right = workspace.right, bottom = workspace.bottom;
                float boxLeft = left < 20f ? 0f : left, boxTop = top < 20f ? 0f : top;
                float boxRight = right > originalWidth - 20f ? originalWidth : right;
                float boxBottom = bottom > originalHeight - 20f ? originalHeight : bottom;
                float covered = (boxRight - boxLeft) * (boxBottom - boxTop);
                if (covered / ((float) originalWidth * originalHeight) > .9f) {
                    boxLeft = 0; boxTop = 0; boxRight = originalWidth; boxBottom = originalHeight;
                }
                masks.add(new InstanceMask(originalWidth, originalHeight, roiLeft, roiTop, roiRight, roiBottom,
                    area, candidate.anchor, boxLeft, boxTop, boxRight, boxBottom, candidate.score, bits));
            }
            interpolationNanos += System.nanoTime() - interpolateStart;
        }
        long totalNanos = System.nanoTime() - begin;
        return new DecodeResult(masks, candidates.size(), consideredMasks,
            totalNanos - projectionNanos - interpolationNanos,
            projectionNanos, interpolationNanos, totalNanos, protoPixels, outputPixels);
    }

    private static void validate(float[] detections, float[] prototypes, int width, int height) {
        FastSamModelContract.validateRawOutputShape(detections, prototypes);
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("Original dimensions must be positive");
        Math.multiplyExact(width, height);
        FastSamModelContract.validateFinite(detections);
        FastSamModelContract.validateFinite(prototypes);
    }

    private static List<Candidate> candidates(float[] detections, float confidence) {
        List<Candidate> candidates = new ArrayList<>();
        for (int anchor = 0; anchor < ANCHORS; anchor++) {
            float score = detections[4 * ANCHORS + anchor];
            if (!(score > confidence)) continue;
            float cx = detections[anchor] * INPUT_SIZE;
            float cy = detections[ANCHORS + anchor] * INPUT_SIZE;
            float width = detections[2 * ANCHORS + anchor] * INPUT_SIZE;
            float height = detections[3 * ANCHORS + anchor] * INPUT_SIZE;
            if (!(width > 0 && height > 0)) continue;
            candidates.add(new Candidate(anchor, score, cx - width * .5f, cy - height * .5f,
                                         cx + width * .5f, cy + height * .5f));
        }
        candidates.sort(Comparator.<Candidate>comparingDouble(c -> -c.score).thenComparingInt(c -> c.anchor));
        return candidates;
    }

    private static final class MaskWorkspace {
        final int width, height, padX, padY;
        final float gain;
        final AxisMap xMap, yMap;
        final float[] logits, coefficients;
        float left, top, right, bottom;
        int roiLeft, roiTop, roiRight, roiBottom, area;

        MaskWorkspace(int width, int height) {
            this.width = width;
            this.height = height;
            double fitGain = Math.min((double) INPUT_SIZE / width, (double) INPUT_SIZE / height);
            gain = (float) fitGain;
            padX = roundEven((INPUT_SIZE - roundEven(width * fitGain)) / 2.0 - .1);
            padY = roundEven((INPUT_SIZE - roundEven(height * fitGain)) / 2.0 - .1);
            double protoGain = Math.min((double) PROTO_SIZE / width, (double) PROTO_SIZE / height);
            int cropWidth = roundEven(width * protoGain), cropHeight = roundEven(height * protoGain);
            int protoLeft = roundEven((PROTO_SIZE - cropWidth) / 2.0 - .1);
            int protoTop = roundEven((PROTO_SIZE - cropHeight) / 2.0 - .1);
            if (cropWidth <= 0 || cropHeight <= 0) throw new IllegalArgumentException("Empty prototype letterbox crop");
            xMap = new AxisMap(width, cropWidth, protoLeft);
            yMap = new AxisMap(height, cropHeight, protoTop);
            logits = new float[PROTO_SIZE * PROTO_SIZE];
            coefficients = new float[MASK_CHANNELS];
        }

        void box(Candidate candidate) {
            left = clip((candidate.left - padX) / gain, width);
            top = clip((candidate.top - padY) / gain, height);
            right = clip((candidate.right - padX) / gain, width);
            bottom = clip((candidate.bottom - padY) / gain, height);
        }

        void crop() {
            // Fixed GPU-style crop: integer pixel x>=left && x<right, y>=top && y<bottom.
            roiLeft = (int) Math.ceil(left);
            roiTop = (int) Math.ceil(top);
            roiRight = (int) Math.ceil(right);
            roiBottom = (int) Math.ceil(bottom);
        }

        boolean emptyRoi() { return roiRight <= roiLeft || roiBottom <= roiTop; }

        boolean loadCoefficients(float[] detections, int anchor) {
            boolean any = false;
            for (int ch = 0; ch < MASK_CHANNELS; ch++) {
                coefficients[ch] = detections[(ch + 5) * ANCHORS + anchor];
                any |= coefficients[ch] != 0f;
            }
            // Exactly zero coefficients always produce an empty mask; no projection is needed.
            return any;
        }

        long project(float[] prototypes) {
            int gridLeft = xMap.low[roiLeft], gridRight = xMap.high[roiRight - 1];
            int gridTop = yMap.low[roiTop], gridBottom = yMap.high[roiBottom - 1];
            for (int y = gridTop; y <= gridBottom; y++) {
                for (int x = gridLeft; x <= gridRight; x++) {
                    int pixel = y * PROTO_SIZE + x, base = pixel * MASK_CHANNELS;
                    float value = 0f;
                    // Deliberately ordered IEEE float32 accumulation, no FMA or parallel reduction.
                    for (int ch = 0; ch < MASK_CHANNELS; ch++) value += coefficients[ch] * prototypes[base + ch];
                    if (!(value <= Float.MAX_VALUE && value >= -Float.MAX_VALUE))
                        throw new FastSamModelContract.NativeOutputException(
                            FastSamModelContract.NativeOutputFailureReason.INVALID_NATIVE_OUTPUT,"Non-finite native mask projection");
                    logits[pixel] = value;
                }
            }
            return (long) (gridRight - gridLeft + 1) * (gridBottom - gridTop + 1);
        }

        BitSet interpolate() {
            int stride = roiRight - roiLeft;
            BitSet bits = new BitSet(stride * (roiBottom - roiTop));
            area = 0;
            for (int y = roiTop; y < roiBottom; y++) {
                int row0 = yMap.low[y] * PROTO_SIZE, row1 = yMap.high[y] * PROTO_SIZE;
                float wy = yMap.weight[y], oneMinusY = 1f - wy;
                int bit = (y - roiTop) * stride;
                for (int x = roiLeft; x < roiRight; x++, bit++) {
                    int x0 = xMap.low[x], x1 = xMap.high[x];
                    float wx = xMap.weight[x], oneMinusX = 1f - wx;
                    float upper = oneMinusX * logits[row0 + x0] + wx * logits[row0 + x1];
                    float lower = oneMinusX * logits[row1 + x0] + wx * logits[row1 + x1];
                    float value = oneMinusY * upper + wy * lower;
                    if (value > 0f) { bits.set(bit); area++; }
                }
            }
            return bits;
        }
    }

    private static InstanceMask tightMask(BitSet bits, int area, Candidate candidate, int imageWidth,
            int imageHeight, int left, int top, int right, int bottom) {
        int stride = right - left, tightLeft = right, tightTop = bottom, tightRight = left, tightBottom = top;
        for (int bit = bits.nextSetBit(0); bit >= 0; bit = bits.nextSetBit(bit + 1)) {
            int x = left + bit % stride, y = top + bit / stride;
            tightLeft = Math.min(tightLeft, x);
            tightTop = Math.min(tightTop, y);
            tightRight = Math.max(tightRight, x + 1);
            tightBottom = Math.max(tightBottom, y + 1);
        }
        if (tightLeft != left || tightTop != top || tightRight != right || tightBottom != bottom) {
            int tightStride = tightRight - tightLeft;
            BitSet tight = new BitSet(tightStride * (tightBottom - tightTop));
            for (int bit = bits.nextSetBit(0); bit >= 0; bit = bits.nextSetBit(bit + 1)) {
                tight.set((top + bit / stride - tightTop) * tightStride + left + bit % stride - tightLeft);
            }
            bits = tight;
        }
        return new InstanceMask(imageWidth, imageHeight, tightLeft, tightTop, tightRight, tightBottom,
            area, candidate.anchor, tightLeft, tightTop, tightRight, tightBottom, candidate.score, bits);
    }

    private static int roundEven(double value) { return (int) Math.rint(value); }
    private static float clip(float value, int limit) { return Math.max(0f, Math.min(value, limit)); }
    private static float iou(Candidate a, Candidate b) {
        float width = Math.max(0f, Math.min(a.right, b.right) - Math.max(a.left, b.left));
        float height = Math.max(0f, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
        float intersection = width * height;
        float union = (a.right - a.left) * (a.bottom - a.top) + (b.right - b.left) * (b.bottom - b.top) - intersection;
        return union > 0f ? intersection / union : 0f;
    }
    private static final class AxisMap {
        final int[] low, high;
        final float[] weight;
        AxisMap(int outputLength, int croppedLength, int offset) {
            low = new int[outputLength]; high = new int[outputLength]; weight = new float[outputLength];
            float scale = (float) croppedLength / outputLength;
            for (int i = 0; i < outputLength; i++) {
                float source = Math.max(0f, (i + .5f) * scale - .5f);
                int lo = Math.min((int) Math.floor(source), croppedLength - 1);
                low[i] = offset + lo; high[i] = offset + Math.min(lo + 1, croppedLength - 1);
                weight[i] = source - lo;
            }
        }
    }
}

