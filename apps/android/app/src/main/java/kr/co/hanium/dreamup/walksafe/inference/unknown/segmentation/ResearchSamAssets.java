package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import android.content.res.AssetManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamModelContract;
import org.json.JSONException;
import org.json.JSONObject;
import org.opencv.android.OpenCVLoader;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.dnn.Dnn;
import org.opencv.dnn.Net;
import org.opencv.imgproc.Imgproc;

/** One loaded pair of read-only DNN weights per app process. OpenCV 4.13's Java Net has no close API. */
final class ResearchSamAssets {
    private static final String ROOT = "models/fastsam_temporal/";
    private static final int RGB_SIZE = 384, PROTO_SIZE = 192, CHANNELS = 32;
    private static final int[] RGB_SHAPE = {1, 3, RGB_SIZE, RGB_SIZE}, PROTO_SHAPE = {1, CHANNELS, PROTO_SIZE, PROTO_SIZE};
    private static final int[] TENSOR_ORIGIN = {0, 0, 0, 0};
    private static final Scalar PAD = new Scalar(114, 114, 114);
    private static final float[] RGB_MEAN = {.485f, .456f, .406f};
    private static final float[] RGB_STD = {.229f, .224f, .225f};
    private static ResearchSamAssets loaded;
    private static Forest budgetPriority;

    private final Net plane, context;
    final Forest whole, surface, semantic;
    final float[] protoMean = new float[CHANNELS], protoStd = new float[CHANNELS];
    private final byte[] rgbBytes = new byte[RGB_SIZE * RGB_SIZE * 3];
    private final float[] rgbTensor = new float[rgbBytes.length];
    private final float[] protoTensor = new float[PROTO_SIZE * PROTO_SIZE * CHANNELS];

    static synchronized ResearchSamAssets get(AssetManager assets) throws IOException {
        if (loaded == null) loaded = new ResearchSamAssets(assets);
        return loaded;
    }

    static synchronized Forest budgetPriority(AssetManager assets) throws IOException {
        if (budgetPriority == null) {
            // SAM1 conversion of the frozen raw44_priority.json, without rounding thresholds or leaf values.
            budgetPriority = new Forest(verified(assets, "raw44_priority.forest",
                "154726d8a7ef465a4f2f5b9690d99112db1dc9f56b397386b5af912ea65ed873"), 44);
        }
        return budgetPriority;
    }

    private ResearchSamAssets(AssetManager assets) throws IOException {
        if (!OpenCVLoader.initLocal()) throw new IOException("OpenCV is unavailable");
        try {
            JSONObject manifest = new JSONObject(new String(read(assets, "manifest.json"), StandardCharsets.UTF_8));
            if (!FastSamModelContract.SHA256.equals(manifest.getString("base_fast_sam_sha256")))
                throw new IOException("Unexpected FastSAM version for temporal research");
            JSONObject digests = manifest.getJSONObject("assets_sha256");
            whole = new Forest(verified(assets, digests, "whole.forest"), 47);
            surface = new Forest(verified(assets, digests, "surface.forest"), 47);
            semantic = new Forest(verified(assets, digests, "semantic.forest"), 163);
            try (var data = readData(verified(assets, digests, "prototype_normalization.bin"))) {
                for (int i = 0; i < CHANNELS; i++) protoMean[i] = data.readFloat();
                for (int i = 0; i < CHANNELS; i++) protoStd[i] = data.readFloat();
                if (data.read() != -1) throw new IOException("Unexpected prototype stats length");
            }
            plane = loadNet(verified(assets, digests, "rgb_plane.onnx"));
            context = loadNet(verified(assets, digests, "proto_context.onnx"));
        } catch (JSONException ex) {
            throw new IOException("Invalid FastSAM temporal manifest", ex);
        }
    }

    private static byte[] read(AssetManager assets, String name) throws IOException {
        try (var input = assets.open(ROOT + name); var output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            for (int n; (n = input.read(buffer)) >= 0; ) output.write(buffer, 0, n);
            return output.toByteArray();
        }
    }

    private static byte[] verified(AssetManager assets, JSONObject digests, String name) throws IOException, JSONException {
        return verified(assets, name, digests.getString(name));
    }

    private static byte[] verified(AssetManager assets, String name, String expected) throws IOException {
        byte[] bytes = read(assets, name);
        try {
            byte[] sha = MessageDigest.getInstance("SHA-256").digest(bytes);
            var hex = new StringBuilder(64);
            for (byte b : sha) {
                hex.append(Character.forDigit((b & 255) >>> 4, 16));
                hex.append(Character.forDigit(b & 15, 16));
            }
            if (!expected.contentEquals(hex)) throw new IOException("Digest mismatch: " + name);
            return bytes;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static Net loadNet(byte[] data) {
        MatOfByte bytes = new MatOfByte(data);
        try {
            Net net = Dnn.readNetFromONNX(bytes);
            net.setPreferableBackend(Dnn.DNN_BACKEND_OPENCV);
            net.setPreferableTarget(Dnn.DNN_TARGET_CPU);
            if (net.empty()) throw new IllegalStateException("Empty temporal head");
            return net;
        } finally { bytes.release(); }
    }

    record Planes(float[] rgb, float[] context, long rgbNanos, long contextNanos) {}

    // Scratch and native Nets are mutable and shared between opt-in camera consumers.
    synchronized Planes planes(Mat bgr, float[] rawPrototypes) {
        long start = System.nanoTime();
        var rgb = rgbPlane(bgr);
        long mid = System.nanoTime();
        var proto = contextPlane(rawPrototypes, bgr.cols(), bgr.rows());
        return new Planes(rgb, proto, mid - start, System.nanoTime() - mid);
    }

    private float[] rgbPlane(Mat bgr) {
        int width = bgr.cols(), height = bgr.rows();
        double gain = (double) RGB_SIZE / Math.max(width, height);
        int w = Math.max(1, (int) Math.rint(width * gain)), h = Math.max(1, (int) Math.rint(height * gain));
        int left = (RGB_SIZE - w) / 2, top = (RGB_SIZE - h) / 2;
        Mat sized = new Mat(), padded = new Mat(), input = new Mat(RGB_SHAPE, CvType.CV_32F);
        try {
            Imgproc.resize(bgr, sized, new Size(w, h), 0, 0, gain < 1 ? Imgproc.INTER_AREA : Imgproc.INTER_LINEAR);
            Core.copyMakeBorder(sized, padded, top, RGB_SIZE - h - top, left, RGB_SIZE - w - left, Core.BORDER_CONSTANT, PAD);
            if (padded.get(0, 0, rgbBytes) != rgbBytes.length) throw new IllegalStateException("Short RGB input");
            int pixels = RGB_SIZE * RGB_SIZE;
            for (int channel = 0; channel < 3; channel++) {
                for (int i = 0; i < pixels; i++) {
                    rgbTensor[channel * pixels + i] = ((rgbBytes[i * 3 + 2 - channel] & 255) / 255f - RGB_MEAN[channel]) / RGB_STD[channel];
                }
            }
            input.put(TENSOR_ORIGIN, rgbTensor);
            return infer(plane, input, RGB_SIZE, new Rect(left, top, w, h), width, height, false);
        } finally {
            input.release(); padded.release(); sized.release();
        }
    }

    private float[] contextPlane(float[] prototypes, int width, int height) {
        Mat input = new Mat(PROTO_SHAPE, CvType.CV_32F);
        try {
            int pixels = PROTO_SIZE * PROTO_SIZE;
            for (int c = 0; c < CHANNELS; c++) {
                for (int i = 0; i < pixels; i++) protoTensor[c * pixels + i] = prototypes[i * CHANNELS + c];
            }
            input.put(TENSOR_ORIGIN, protoTensor);
            double gain = (double) PROTO_SIZE / Math.max(width, height);
            int w = (int) Math.rint(width * gain), h = (int) Math.rint(height * gain);
            int left = (int) Math.rint((PROTO_SIZE - w) / 2.0 - .1);
            int top = (int) Math.rint((PROTO_SIZE - h) / 2.0 - .1);
            return infer(context, input, PROTO_SIZE, new Rect(left, top, w, h), width, height, true);
        } finally { input.release(); }
    }

    private static float[] infer(Net net, Mat input, int side, Rect rect, int width, int height, boolean sigmoid) {
        net.setInput(input);
        Mat output = net.forward();
        Mat restored = new Mat();
        try {
            if (output.total() != (long) side * side || output.type() != CvType.CV_32F)
                throw new IllegalStateException("Unexpected temporal head output shape " + output);
            Mat image = output.reshape(1, new int[]{side, side});
            try {
                Mat crop = image.submat(rect);
                try {
                    Imgproc.resize(crop, restored, new Size(width, height), 0, 0, Imgproc.INTER_LINEAR);
                    float[] values = new float[width * height];
                    if (restored.get(0, 0, values) != values.length * Float.BYTES)
                        throw new IllegalStateException("Short temporal head output");
                    for (int i = 0; i < values.length; i++) {
                        float value = values[i];
                        if (!Float.isFinite(value)) throw new IllegalStateException("Non-finite temporal head output");
                        if (sigmoid) values[i] = (float) (1 / (1 + Math.exp(-Math.max(-30f, Math.min(30f, value)))));
                    }
                    return values;
                } finally { crop.release(); }
            } finally { image.release(); }
        } finally { restored.release(); output.release(); }
    }

    private static DataInputStream readData(byte[] bytes) { return new DataInputStream(new ByteArrayInputStream(bytes)); }

    static final class Forest {
        private record Tree(int[] left, int[] right, short[] feature, double[] value) {}
        private final Tree[] trees;
        private final int columns;

        Forest(byte[] data, int columns) throws IOException {
            this.columns = columns;
            try (var input = readData(data)) {
                if (input.readInt() != 0x53414D31 || input.readUnsignedShort() != columns) throw new IOException("Bad forest header");
                int treeCount = input.readUnsignedShort();
                if (treeCount == 0 || treeCount > 2048) throw new IOException("Bad forest tree count");
                trees = new Tree[treeCount];
                for (int t = 0; t < treeCount; t++) {
                    int count = input.readInt();
                    if (count <= 0 || count > input.available() / 12) throw new IOException("Bad forest tree size");
                    Tree tree = new Tree(new int[count], new int[count], new short[count], new double[count]);
                    for (int n = 0; n < count; n++) {
                        int left = input.readInt();
                        tree.left[n] = left;
                        if (left >= 0) {
                            int right = input.readInt();
                            int feature = input.readUnsignedShort();
                            if (left <= n || left >= count || right <= n || right >= count || feature >= columns)
                                throw new IOException("Bad forest branch");
                            tree.right[n] = right;
                            tree.feature[n] = (short) feature;
                        }
                        tree.value[n] = input.readDouble();
                        if (!Double.isFinite(tree.value[n]) || (left < 0 && (tree.value[n] < 0 || tree.value[n] > 1)))
                            throw new IOException("Bad forest value");
                    }
                    trees[t] = tree;
                }
                if (input.read() != -1) throw new IOException("Trailing forest data");
            }
        }

        int columns() { return columns; }
        int treeCount() { return trees.length; }
        int nodeCount(int tree) { return trees[tree].left.length; }
        int left(int tree, int node) { return trees[tree].left[node]; }
        int right(int tree, int node) { return trees[tree].right[node]; }
        int feature(int tree, int node) { return trees[tree].feature[node]; }
        double value(int tree, int node) { return trees[tree].value[node]; }

        double[] predict(float[][] features) {
            double[] result = new double[features.length];
            for (int i = 0; i < features.length; i++) result[i] = predict(features[i]);
            return result;
        }

        double predict(float[] row) {
            if (row.length != columns) throw new IllegalArgumentException("Unexpected forest feature count");
            double sum = 0;
            for (Tree tree : trees) {
                int node = 0;
                while (tree.left[node] >= 0)
                    node = row[tree.feature[node]] <= tree.value[node] ? tree.left[node] : tree.right[node];
                sum += tree.value[node];
            }
            return sum / trees.length;
        }
    }
}
