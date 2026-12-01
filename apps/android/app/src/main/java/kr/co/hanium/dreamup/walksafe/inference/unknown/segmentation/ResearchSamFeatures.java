package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import java.util.Arrays;
import java.util.List;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

/** Frozen fast_features_v68, scene_features_v17, shared_features_cached_v159 and v142 rows. */
final class ResearchSamFeatures {
    private static final int SCENE = 47, SHARED = SCENE + 96, SEMANTIC = SHARED + 20;
    private static final int CHANNELS = FastSamDecoder.MASK_CHANNELS;
    private static final int PROTO_SIZE = FastSamDecoder.PROTO_SIZE;
    private static final int TEXTURE_SIZE = 192;
    private static final float[][] NO_ROWS = new float[0][];

    /** RGB prefix: 47 columns. Semantic rows: 47 + 96 + 20 columns. */
    record Rows(float[][] whole, float[][] semantic, long baseNanos, long prototypeNanos,
                long distributionNanos) {}

    private ResearchSamFeatures() {}

    static Rows compute(List<InstanceMask> pool, int rgbCount, Mat bgr, float[] detections,
                        float[] prototypes, float[] protoMean, float[] protoStd,
                        float[] rgbPlane, float[] contextPlane, ResearchSamPrototypeGpu gpu,
                        ResearchSamDistributionGpu distribution) {
        return computeRows(pool, rgbCount, null, bgr, detections, prototypes, protoMean, protoStd,
            rgbPlane, contextPlane, gpu, distribution);
    }

    /** Score the complete high pool against itself, without preparing semantic inputs. */
    static float[][] budgetWhole(List<InstanceMask> highPool, Mat bgr) {
        int count = highPool.size();
        if (count == 0) return NO_ROWS;
        float[][] whole = new float[count][SCENE];
        try (Frame frame = new Frame(highPool, bgr.cols(), bgr.rows(), false, false)) {
            frame.prepareAppearance(bgr);
            for (int i = 0; i < count; i++) {
                frame.scene(i, count, whole[i]);
                frame.clear(frame.masks[i]);
            }
        }
        return whole;
    }

    /** Refine only these indices, in input order, with hierarchy over the entire bounded pool. */
    static Rows computeBudget(List<InstanceMask> boundedPool, int[] indices, Mat bgr,
                              float[] detections, float[] prototypes, float[] protoMean, float[] protoStd,
                              float[] rgbPlane, float[] contextPlane, ResearchSamPrototypeGpu gpu,
                              ResearchSamDistributionGpu distribution) {
        return computeRows(boundedPool, 0, indices, bgr, detections, prototypes, protoMean, protoStd,
            rgbPlane, contextPlane, gpu, distribution);
    }

    private static Rows computeRows(List<InstanceMask> pool, int rgbCount, int[] indices, Mat bgr,
                                    float[] detections, float[] prototypes, float[] protoMean, float[] protoStd,
                                    float[] rgbPlane, float[] contextPlane, ResearchSamPrototypeGpu gpu,
                                    ResearchSamDistributionGpu distribution) {
        long start = System.nanoTime();
        int count = pool.size();
        int rowCount = indices == null ? count : indices.length;
        float[][] whole = rgbCount == 0 ? NO_ROWS : new float[rgbCount][SCENE];
        if (rowCount == 0) return new Rows(whole, NO_ROWS, 0, 0, 0);
        float[][] semantic = new float[rowCount][SEMANTIC];
        long baseNanos, prototypeNanos, distributionNanos = 0;
        try (Frame frame = new Frame(pool, bgr.cols(), bgr.rows(), true, gpu == null)) {
            frame.prepareAppearance(bgr);
            long stage = System.nanoTime();
            baseNanos = stage - start;
            frame.preparePrototype(prototypes, protoMean, protoStd);
            if (gpu != null) gpu.begin(frame.z, frame.protoPixels, SCENE);
            start = System.nanoTime();
            prototypeNanos = start - stage;
            for (int k = 0; k < rowCount; k++) {
                int i = indices == null ? k : indices[k];
                Mask mask = frame.masks[i];
                float[] row = semantic[k];
                frame.scene(i, count, row);
                if (i < rgbCount) {
                    System.arraycopy(row, 0, whole[i], 0, SCENE);
                    if (rgbCount != count) frame.hierarchy(i, rgbCount, whole[i]);
                }
                stage = System.nanoTime();
                baseNanos += stage - start;
                frame.prototype(mask, detections, row, gpu);
                start = System.nanoTime();
                prototypeNanos += start - stage;
                if (distribution == null) {
                    frame.plane(mask, rgbPlane, row, SHARED);
                    frame.plane(mask, contextPlane, row, SHARED + 10);
                    stage = System.nanoTime();
                    distributionNanos += stage - start;
                } else {
                    stage = start;
                }
                frame.clear(mask);
                start = System.nanoTime();
                baseNanos += start - stage;
            }
            if (gpu != null) {
                gpu.flush();
                prototypeNanos += System.nanoTime() - start;
            }
            if (distribution != null) {
                start = System.nanoTime();
                distribution.begin(rgbPlane, contextPlane, frame.w, frame.h, SHARED);
                for (int k = 0; k < rowCount; k++) {
                    Mask mask = frame.masks[indices == null ? k : indices[k]];
                    float[] row = semantic[k];
                    distribution.append(mask.words, mask.t, mask.firstWord, mask.stride, mask.area, row);
                    frame.outerPlane(mask, rgbPlane, row, SHARED);
                    frame.outerPlane(mask, contextPlane, row, SHARED + 10);
                }
                distribution.flush();
                distributionNanos = System.nanoTime() - start;
            }
        }
        return new Rows(whole, semantic, baseNanos, prototypeNanos, distributionNanos);
    }

    private static final class Frame implements AutoCloseable {
        final int w, h, margin, smallPixels, protoPixels;
        final Size smallSize, protoSize;
        final int protoLeft, protoTop;
        final Mask[] masks;
        final int[] overlaps, scoreOrder, diverse;
        final int[] rows, cols, rowSpans, colSpans, colTop, colBottom;
        final Components components;
        final float[] dense, resized, dilated, gradient, samples, z, z2;
        final byte[] smallBgr, smallHsv;
        final double[] protoSums, protoSquares;
        final Mat fullMask, smallMask = new Mat(), morph = new Mat();
        final Mat kernel = Mat.ones(3, 3, CvType.CV_8U);

        Frame(List<InstanceMask> pool, int w, int h, boolean semantic, boolean cpuPrototype) {
            this.w = w;
            this.h = h;
            margin = Math.max(1, roundEven(Math.max(w, h) / 192.0));
            double scale = Math.min(1., (double) TEXTURE_SIZE / Math.max(w, h));
            int sw = Math.max(1, roundEven(w * scale)), sh = Math.max(1, roundEven(h * scale));
            smallSize = new Size(sw, sh);
            smallPixels = sw * sh;
            if (semantic) {
                double gain = Math.min((double) PROTO_SIZE / w, (double) PROTO_SIZE / h);
                int pw = roundEven(w * gain), ph = roundEven(h * gain);
                protoLeft = roundEven((PROTO_SIZE - pw) / 2.0 - .1);
                protoTop = roundEven((PROTO_SIZE - ph) / 2.0 - .1);
                protoSize = new Size(pw, ph);
                protoPixels = pw * ph;
            } else {
                protoLeft = protoTop = protoPixels = 0;
                protoSize = null;
            }

            int count = pool.size();
            masks = new Mask[count];
            scoreOrder = new int[count];
            for (int i = 0; i < count; i++) {
                masks[i] = new Mask(pool.get(i));
                int j = i;
                while (j > 0 && masks[scoreOrder[j - 1]].score < masks[i].score) {
                    scoreOrder[j] = scoreOrder[j - 1];
                    j--;
                }
                scoreOrder[j] = i;
            }
            overlaps = new int[count * (count - 1) / 2];
            diverse = new int[count];
            rows = new int[h];
            cols = new int[w];
            rowSpans = new int[h];
            colSpans = new int[w];
            colTop = new int[w];
            colBottom = new int[w];
            components = new Components(w, h);
            dense = new float[w * h];
            samples = new float[semantic ? w * h : smallPixels];
            resized = new float[Math.max(smallPixels, protoPixels)];
            dilated = new float[smallPixels];
            gradient = new float[smallPixels];
            smallBgr = new byte[smallPixels * 3];
            smallHsv = new byte[smallPixels * 3];
            z = semantic ? new float[protoPixels * CHANNELS] : null;
            z2 = cpuPrototype ? new float[z.length] : null;
            protoSums = cpuPrototype ? new double[CHANNELS] : null;
            protoSquares = cpuPrototype ? new double[CHANNELS] : null;
            fullMask = new Mat(h, w, CvType.CV_32F);
        }

        void prepareAppearance(Mat bgr) {
            Mat small = new Mat(), converted = new Mat(), gray = new Mat(), sobel = new Mat();
            try {
                Imgproc.resize(bgr, small, smallSize, 0, 0, Imgproc.INTER_AREA);
                small.get(0, 0, smallBgr);
                Imgproc.cvtColor(small, converted, Imgproc.COLOR_BGR2GRAY);
                converted.get(0, 0, smallHsv); // Reuse the storage until the HSV conversion below.
                for (int i = 0; i < smallPixels; i++) gradient[i] = (smallHsv[i] & 255) / 255f;
                gray.create((int) smallSize.height, (int) smallSize.width, CvType.CV_32F);
                gray.put(0, 0, gradient);
                Imgproc.cvtColor(small, converted, Imgproc.COLOR_BGR2HSV);
                converted.get(0, 0, smallHsv);
                Imgproc.Sobel(gray, sobel, CvType.CV_32F, 1, 0, 3);
                sobel.get(0, 0, gradient);
                Imgproc.Sobel(gray, sobel, CvType.CV_32F, 0, 1, 3);
                sobel.get(0, 0, resized);
                for (int i = 0; i < smallPixels; i++) {
                    float gx = gradient[i], gy = resized[i];
                    gradient[i] = (float) Math.sqrt(gx * gx + gy * gy);
                }
            } finally {
                small.release();
                converted.release();
                gray.release();
                sobel.release();
            }
        }

        void preparePrototype(float[] prototypes, float[] mean, float[] std) {
            int target = 0;
            for (int y = protoTop; y < protoTop + (int) protoSize.height; y++) {
                int source = (y * PROTO_SIZE + protoLeft) * CHANNELS;
                for (int x = 0; x < (int) protoSize.width; x++) {
                    for (int c = 0; c < CHANNELS; c++, source++, target++) {
                        float value = (prototypes[source] - mean[c]) / std[c];
                        z[target] = value;
                        if (z2 != null) z2[target] = value * value;
                    }
                }
            }
        }

        void scene(int i, int limit, float[] out) {
            shape(masks[i], out);
            hierarchy(i, limit, out);
            appearance(out);
        }

        void shape(Mask a, float[] out) {
            int bw = a.r - a.l, bh = a.b - a.t;
            Arrays.fill(cols, 0, bw, 0);
            Arrays.fill(colTop, 0, bw, bh);
            components.reset();
            int perimeter = 0, spanArea = 0;
            for (int y = a.t; y < a.b; y++) {
                int row = y - a.t, offset = y * w;
                int first = a.next(y, a.l, true), last = first, area = 0;
                for (int x = first; x < a.r; ) {
                    int end = a.next(y, x, false);
                    components.run(x, end);
                    if (x > a.l) perimeter++;
                    if (end < a.r) perimeter++;
                    area += end - x;
                    last = end;
                    Arrays.fill(dense, offset + x, offset + end, 1f);
                    for (int c = x - a.l; c < end - a.l; c++) {
                        cols[c]++;
                        if (colTop[c] == bh) colTop[c] = row;
                        colBottom[c] = row;
                    }
                    x = a.next(y, end, true);
                }
                perimeter += components.endRow(area);
                rows[row] = area;
                rowSpans[row] = last - first;
                spanArea += last - first;
            }
            fullMask.put(0, 0, dense);
            for (int x = 0; x < bw; x++) colSpans[x] = cols[x] == 0 ? 0 : colBottom[x] - colTop[x] + 1;

            out[0] = a.score;
            out[1] = (float) ((double) a.area / (bw * bh));
            out[2] = (float) Math.max(-4., Math.min(4., Math.log((double) bw / bh)));
            out[3] = (float) ((double) components.largest / a.area);
            out[4] = (float) (perimeter / (2. * (bw + bh)));
            out[5] = (float) ((double) a.area / spanArea);
            out[6] = variation(rows, bh, bw);
            out[7] = variation(cols, bw, bh);
            bins(rows, bh, bw, out, 8);
            bins(cols, bw, bh, out, 13);
            spanQuantiles(rowSpans, bh, bw, out, 18);
            spanQuantiles(colSpans, bw, bh, out, 21);
            out[34] = a.l <= margin ? 1f : 0f;
            out[35] = a.t <= margin ? 1f : 0f;
            out[36] = a.r >= w - margin ? 1f : 0f;
            out[37] = a.b >= h - margin ? 1f : 0f;
            out[31] = (out[34] + out[35] + out[36] + out[37]) * .25f;
            out[32] = (float) ((a.l + a.r) / (2. * w));
            out[33] = (float) ((a.t + a.b) / (2. * h));
        }

        void hierarchy(int i, int limit, float[] out) {
            Mask a = masks[i];
            int parents = 0, children = 0, kept = 0, coverage = 0;
            int l = w, t = h, r = 0, b = 0;
            float parentScore = 0, childScore = 0;
            for (int j : scoreOrder) {
                if (j >= limit || i == j) continue;
                Mask m = masks[j];
                boolean parent = m.area > 1.2 * a.area;
                boolean child = m.area >= .015 * a.area && m.area <= .8 * a.area;
                if (!parent && !child) continue;
                double required = .8 * (parent ? a.area : m.area);
                if (a.boxOverlap(m) < required) continue;
                int overlap = overlap(i, j);
                if (overlap < required) continue;
                if (parent) {
                    if (parents++ == 0) parentScore = m.score;
                } else {
                    if (children++ == 0) childScore = m.score;
                    boolean redundant = false;
                    for (int k = 0; k < kept; k++) {
                        int other = diverse[k];
                        double threshold = .65 * Math.min(m.area, masks[other].area);
                        if (m.boxOverlap(masks[other]) > threshold && overlap(j, other) > threshold) {
                            redundant = true;
                            break;
                        }
                    }
                    if (redundant) continue;
                    diverse[kept++] = j;
                    coverage += overlap;
                    l = Math.min(l, m.l);
                    t = Math.min(t, m.t);
                    r = Math.max(r, m.r);
                    b = Math.max(b, m.b);
                }
            }
            out[24] = (float) Math.log1p(parents);
            out[25] = (float) Math.log1p(kept);
            out[26] = parentScore;
            out[27] = childScore;
            out[28] = (float) Math.min(1., (double) coverage / a.area);
            out[29] = kept == 0 ? 0f : (float) ((double) (r - l) / (a.r - a.l));
            out[30] = kept == 0 ? 0f : (float) ((double) (b - t) / (a.b - a.t));
        }

        int overlap(int a, int b) {
            int hi = Math.max(a, b), lo = Math.min(a, b);
            int key = hi * (hi - 1) / 2 + lo;
            int cached = overlaps[key];
            if (cached != 0) return cached - 1;
            int count = masks[a].intersection(masks[b]);
            overlaps[key] = count + 1;
            return count;
        }

        void appearance(float[] out) {
            Imgproc.resize(fullMask, smallMask, smallSize, 0, 0, Imgproc.INTER_NEAREST);
            smallMask.get(0, 0, resized);
            Imgproc.dilate(smallMask, morph, kernel);
            morph.get(0, 0, dilated);
            int inside = 0, outside = 0;
            long hue = 0, sat = 0, val = 0, sat2 = 0, val2 = 0;
            int bi = 0, gi = 0, ri = 0, bo = 0, go = 0, ro = 0;
            for (int i = 0, p = 0; i < smallPixels; i++, p += 3) {
                if (resized[i] != 0f) {
                    int s = smallHsv[p + 1] & 255, v = smallHsv[p + 2] & 255;
                    hue += smallHsv[p] & 255;
                    sat += s;
                    val += v;
                    sat2 += s * s;
                    val2 += v * v;
                    bi += smallBgr[p] & 255;
                    gi += smallBgr[p + 1] & 255;
                    ri += smallBgr[p + 2] & 255;
                    samples[inside++] = gradient[i];
                } else if (dilated[i] != 0f) {
                    bo += smallBgr[p] & 255;
                    go += smallBgr[p + 1] & 255;
                    ro += smallBgr[p + 2] & 255;
                    outside++;
                }
            }
            if (inside == 0) return;
            double sm = (double) sat / inside, vm = (double) val / inside;
            out[38] = (float) (hue / (180. * inside));
            out[39] = (float) (sm / 255.);
            out[40] = (float) (vm / 255.);
            out[41] = (float) (Math.sqrt(Math.max(0., (double) sat2 / inside - sm * sm)) / 255.);
            out[42] = (float) (Math.sqrt(Math.max(0., (double) val2 / inside - vm * vm)) / 255.);
            out[43] = sum(samples, 0, inside, false, 0) / inside;
            quantile(samples, inside, .9, 0, out, 44);
            Imgproc.erode(smallMask, morph, kernel);
            morph.get(0, 0, resized);
            int edge = 0;
            for (int i = 0; i < smallPixels; i++) if (dilated[i] != resized[i]) samples[edge++] = gradient[i];
            if (edge != 0) out[45] = sum(samples, 0, edge, false, 0) / edge;
            if (outside != 0) {
                double db = (double) bi / inside - (double) bo / outside;
                double dg = (double) gi / inside - (double) go / outside;
                double dr = (double) ri / inside - (double) ro / outside;
                out[46] = (float) (Math.sqrt(db * db + dg * dg + dr * dr) / 441.673);
            }
        }

        void prototype(Mask a, float[] detections, float[] out, ResearchSamPrototypeGpu gpu) {
            Imgproc.resize(fullMask, smallMask, protoSize, 0, 0, Imgproc.INTER_AREA);
            smallMask.get(0, 0, resized);
            float den = Math.max(1e-8f, sum(resized, 0, protoPixels, false, 0));
            if (gpu != null) gpu.append(resized, protoPixels, den, out);
            else prototypeOnCpu(den, out);
            coefficients(a, detections, out);
        }

        private void prototypeOnCpu(float den, float[] out) {
            Arrays.fill(protoSums, 0.);
            Arrays.fill(protoSquares, 0.);
            for (int p = 0, base = 0; p < protoPixels; p++, base += CHANNELS) {
                double weight = resized[p];
                if (weight == 0.) continue;
                for (int c = 0; c < CHANNELS; c++) {
                    protoSums[c] += weight * z[base + c];
                    protoSquares[c] += weight * z2[base + c];
                }
            }
            for (int c = 0; c < CHANNELS; c++) {
                float mean = (float) protoSums[c] / den;
                float second = (float) protoSquares[c] / den;
                out[SCENE + c] = mean;
                out[SCENE + CHANNELS + c] = (float) Math.sqrt(Math.max(0f, second - mean * mean));
            }
        }

        private static void coefficients(Mask a, float[] detections, float[] out) {
            double norm2 = 0.;
            int k = 5 * FastSamDecoder.ANCHORS + a.anchor;
            for (int c = 0; c < CHANNELS; c++, k += FastSamDecoder.ANCHORS) {
                float coefficient = detections[k];
                norm2 += (double) coefficient * coefficient;
                out[SCENE + 2 * CHANNELS + c] = coefficient;
            }
            float norm = Math.max(1e-8f, (float) Math.sqrt((float) norm2));
            for (int c = SCENE + 2 * CHANNELS; c < SHARED; c++) out[c] /= norm;
        }

        void plane(Mask a, float[] plane, float[] out, int base) {
            int inside = 0, outside = a.area, below = 0, above50 = 0, above80 = 0;
            for (int y = a.t; y < a.b; y++) {
                for (int p = y * w + a.l, end = y * w + a.r; p < end; p++) {
                    float v = plane[p];
                    if (dense[p] != 0f) {
                        samples[inside++] = v;
                        if (v < .15f) below++;
                        if (v >= .5f) above50++;
                        if (v >= .8f) above80++;
                    } else {
                        samples[outside++] = v;
                    }
                }
            }
            float mean = sum(samples, 0, inside, false, 0) / inside;
            out[base] = mean;
            out[base + 1] = (float) Math.sqrt(sum(samples, 0, inside, true, mean) / inside);
            int q10 = quantile(samples, inside, .1, 0, out, base + 2);
            int q50 = quantile(samples, inside, .5, q10, out, base + 3);
            quantile(samples, inside, .9, q50, out, base + 4);
            out[base + 5] = (float) ((double) below / inside);
            out[base + 6] = (float) ((double) above50 / inside);
            out[base + 7] = (float) ((double) above80 / inside);
            int holes = outside - a.area;
            if (holes == 0) {
                out[base + 8] = mean;
            } else {
                float m = sum(samples, a.area, holes, false, 0) / holes;
                out[base + 8] = m;
                out[base + 9] = (float) Math.sqrt(sum(samples, a.area, holes, true, m) / holes);
            }
        }

        /** Same row-major float32 reduction as CPU plane(), without sampling the interior. */
        void outerPlane(Mask a, float[] plane, float[] out, int base) {
            int width = a.r - a.l;
            int holes = width * (a.b - a.t) - a.area;
            float mean, std = 0f;
            if (holes == 0 && width == w) {
                mean = sum(plane, a.t * w, a.area, false, 0) / a.area;
            } else {
                int count = 0;
                for (int y = a.t; y < a.b; y++) {
                    int row = y * w;
                    if (holes == 0) {
                        System.arraycopy(plane, row + a.l, samples, count, width);
                        count += width;
                    } else {
                        for (int x = a.next(y, a.l, false); x < a.r;) {
                            int end = a.next(y, x, true);
                            System.arraycopy(plane, row + x, samples, count, end - x);
                            count += end - x;
                            x = a.next(y, end, false);
                        }
                    }
                }
                mean = sum(samples, 0, count, false, 0) / count;
                if (holes != 0) std = (float) Math.sqrt(sum(samples, 0, count, true, mean) / count);
            }
            if (!Float.isFinite(mean) || !Float.isFinite(std))
                throw new ResearchSamPrototypeGpu.Unavailable("Non-finite CPU exterior distribution");
            out[base + 8] = mean;
            out[base + 9] = std;
        }

        void clear(Mask a) {
            for (int y = a.t; y < a.b; y++) Arrays.fill(dense, y * w + a.l, y * w + a.r, 0f);
        }

        @Override public void close() {
            fullMask.release();
            smallMask.release();
            morph.release();
            kernel.release();
        }
    }

    /** Compact ROI rows, aligned to frame word boundaries so intersections need no shift or clipping. */
    private static final class Mask {
        final int l, t, r, b, area, anchor, firstWord, stride;
        final float score;
        final long[] words;

        Mask(InstanceMask mask) {
            l = mask.maskLeft();
            t = mask.maskTop();
            r = mask.maskRightExclusive();
            b = mask.maskBottomExclusive();
            area = mask.area();
            anchor = mask.anchorIndex();
            score = mask.score();
            firstWord = l >>> 6;
            stride = ((r - 1) >>> 6) - firstWord + 1;
            words = new long[(b - t) * stride];
            mask.forEachPixel((x, y) -> words[(y - t) * stride + (x >>> 6) - firstWord] |= 1L << x);
        }

        int next(int y, int from, boolean foreground) {
            if (from >= r) return r;
            int row = (y - t) * stride;
            int i = row + (from >>> 6) - firstWord;
            long value = (foreground ? words[i] : ~words[i]) & (-1L << from);
            while (value == 0) {
                if (++i == row + stride) return r;
                value = foreground ? words[i] : ~words[i];
            }
            return Math.min(r, ((i - row + firstWord) << 6) + Long.numberOfTrailingZeros(value));
        }

        int boxOverlap(Mask m) {
            return Math.max(0, Math.min(r, m.r) - Math.max(l, m.l))
                * Math.max(0, Math.min(b, m.b) - Math.max(t, m.t));
        }

        int intersection(Mask m) {
            if (boxOverlap(m) == 0) return 0;
            int left = Math.max(firstWord, m.firstWord);
            int right = Math.min(firstWord + stride, m.firstWord + m.stride);
            int count = 0;
            for (int y = Math.max(t, m.t), end = Math.min(b, m.b); y < end; y++) {
                int i = (y - t) * stride + left - firstWord;
                int j = (y - m.t) * m.stride + left - m.firstWord;
                for (int x = left; x < right; x++) count += Long.bitCount(words[i++] & m.words[j++]);
            }
            return count;
        }
    }

    /** Eight-connected run union; the shared-column count also yields the interior vertical perimeter. */
    private static final class Components {
        final int[] roots;
        final int[][] starts, ends, labels;
        int largest, next, row, prevCount, count, cursor, shared, prevArea;

        Components(int width, int height) {
            int maxRuns = (width + 1) / 2;
            roots = new int[maxRuns * height];
            starts = new int[2][maxRuns];
            ends = new int[2][maxRuns];
            labels = new int[2][maxRuns];
        }

        void reset() {
            largest = next = row = prevCount = count = cursor = shared = 0;
            prevArea = -1;
        }

        void run(int start, int end) {
            int label = next++, prev = row ^ 1;
            roots[label] = start - end;
            starts[row][count] = start;
            ends[row][count] = end;
            labels[row][count++] = label;
            while (cursor < prevCount && ends[prev][cursor] < start) cursor++;
            for (int i = cursor; i < prevCount && starts[prev][i] <= end; i++) {
                shared += Math.max(0, Math.min(end, ends[prev][i]) - Math.max(start, starts[prev][i]));
                int other = root(labels[prev][i]);
                if (label == other) continue;
                if (roots[label] > roots[other]) {
                    int swap = label;
                    label = other;
                    other = swap;
                }
                roots[label] += roots[other];
                roots[other] = label;
            }
            largest = Math.max(largest, -roots[label]);
        }

        int endRow(int area) {
            int perimeter = prevArea < 0 ? 0 : prevArea + area - 2 * shared;
            prevCount = count;
            prevArea = area;
            row ^= 1;
            count = shared = cursor = 0;
            return perimeter;
        }

        int root(int i) {
            while (roots[i] >= 0) {
                int parent = roots[i];
                if (roots[parent] >= 0) roots[i] = roots[parent];
                i = parent;
            }
            return i;
        }
    }

    private static int roundEven(double x) { return (int) Math.rint(x); }

    private static float variation(int[] counts, int length, int width) {
        if (length < 2) return 0f;
        int total = 0;
        for (int i = 1; i < length; i++) total += Math.abs(counts[i] - counts[i - 1]);
        return (float) (total / ((length - 1) * (double) width));
    }

    private static void bins(int[] counts, int length, int width, float[] out, int offset) {
        int at = 0;
        for (int i = 0; i < 5; i++) {
            int n = length / 5 + (i < length % 5 ? 1 : 0);
            int total = 0;
            for (int end = at + n; at < end; at++) total += counts[at];
            out[offset + i] = n == 0 ? 0f : (float) (total / (n * (double) width));
        }
    }

    private static void spanQuantiles(int[] spans, int n, int width, float[] out, int offset) {
        Arrays.sort(spans, 0, n);
        out[offset] = spanQuantile(spans, n, width, .1);
        out[offset + 1] = spanQuantile(spans, n, width, .5);
        out[offset + 2] = spanQuantile(spans, n, width, .9);
    }

    private static float spanQuantile(int[] values, int n, int width, double q) {
        double index = (n - 1) * q;
        int lo = (int) index;
        double a = (double) values[lo] / width, b = (double) values[Math.min(lo + 1, n - 1)] / width;
        return interpolate(a, b, b - a, index - lo);
    }

    /** Select adjacent ranks in place; prior quantiles let the next search skip known lower ranks. */
    private static int quantile(float[] values, int n, double q, int start, float[] out, int offset) {
        double index = (n - 1) * q;
        int lo = (int) index;
        float a = select(values, start, n - 1, lo);
        float b = a;
        if (index != lo) {
            // The first selection partitioned the array at lo, so the next rank is the suffix minimum.
            b = values[lo + 1];
            for (int i = lo + 2; i < n; i++) b = Math.min(b, values[i]);
        }
        out[offset] = interpolate(a, b, b - a, index - lo);
        return lo;
    }

    private static float select(float[] values, int low, int high, int rank) {
        while (low < high) {
            float a = values[low], b = values[(low + high) >>> 1], c = values[high];
            float pivot = Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
            int left = low, i = low, right = high;
            while (i <= right) {
                float value = values[i];
                if (value < pivot) {
                    values[i++] = values[left];
                    values[left++] = value;
                } else if (value > pivot) {
                    values[i] = values[right];
                    values[right--] = value;
                } else {
                    i++;
                }
            }
            if (rank < left) high = left - 1;
            else if (rank > right) low = right + 1;
            else return pivot;
        }
        return values[low];
    }

    private static float interpolate(double a, double b, double difference, double fraction) {
        return (float) (fraction < .5 ? a + difference * fraction : b - difference * (1. - fraction));
    }

    /** NumPy's contiguous float32 pairwise reduction, also used for centered square sums. */
    private static float sum(float[] values, int start, int n, boolean centeredSquares, float mean) {
        if (n < 8) {
            float total = -0f;
            for (int i = 0; i < n; i++) total += term(values[start + i], centeredSquares, mean);
            return total;
        }
        if (n > 128) {
            int split = (n / 2) & ~7;
            return sum(values, start, split, centeredSquares, mean)
                + sum(values, start + split, n - split, centeredSquares, mean);
        }
        float s0 = term(values[start], centeredSquares, mean);
        float s1 = term(values[start + 1], centeredSquares, mean);
        float s2 = term(values[start + 2], centeredSquares, mean);
        float s3 = term(values[start + 3], centeredSquares, mean);
        float s4 = term(values[start + 4], centeredSquares, mean);
        float s5 = term(values[start + 5], centeredSquares, mean);
        float s6 = term(values[start + 6], centeredSquares, mean);
        float s7 = term(values[start + 7], centeredSquares, mean);
        int i = start + 8, end = start + n;
        for (; i + 7 < end; i += 8) {
            s0 += term(values[i], centeredSquares, mean);
            s1 += term(values[i + 1], centeredSquares, mean);
            s2 += term(values[i + 2], centeredSquares, mean);
            s3 += term(values[i + 3], centeredSquares, mean);
            s4 += term(values[i + 4], centeredSquares, mean);
            s5 += term(values[i + 5], centeredSquares, mean);
            s6 += term(values[i + 6], centeredSquares, mean);
            s7 += term(values[i + 7], centeredSquares, mean);
        }
        float total = ((s0 + s1) + (s2 + s3)) + ((s4 + s5) + (s6 + s7));
        for (; i < end; i++) total += term(values[i], centeredSquares, mean);
        return total;
    }

    private static float term(float value, boolean centeredSquares, float mean) {
        if (!centeredSquares) return value;
        float delta = value - mean;
        return delta * delta;
    }
}
