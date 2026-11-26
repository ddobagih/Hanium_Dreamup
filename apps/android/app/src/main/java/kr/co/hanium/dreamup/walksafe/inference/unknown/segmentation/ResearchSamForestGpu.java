package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import static android.opengl.EGL14.EGL_NO_CONTEXT;
import static android.opengl.EGL14.eglGetCurrentContext;
import static android.opengl.GLES31.*;
import static kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.ResearchSamPrototypeGpu.checked;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.ResearchSamPrototypeGpu.Unavailable;

/** Batched research-only traversal on the worker's current GLES 3.1 context. */
final class ResearchSamForestGpu implements AutoCloseable {
    private static final int LANES = 32, MAX_BATCH_ROWS = 512, NODE_BYTES = 4 * Integer.BYTES;
    private static final int MODEL = 0, FEATURES = 1, LEAVES = 2;
    private static final String TRAVERSE = """
        #version 310 es
        precision highp int;
        layout(local_size_x=32) in;
        layout(std430, binding=0) readonly buffer Model { uvec4 data[]; };
        layout(std430, binding=1) readonly buffer Features { uint featureBits[]; };
        layout(std430, binding=2) writeonly buffer Leaves { uint leafIndex[]; };
        uniform uint columns;
        uniform uint trees;

        uint featureKey(uint bits) {
            uint magnitude = bits & 0x7fffffffu;
            if (magnitude > 0x7f800000u) return 0xffffffffu;
            if (magnitude == 0u) return 0x80000000u;
            return (bits & 0x80000000u) != 0u ? ~bits : bits ^ 0x80000000u;
        }

        void main() {
            uint tree = gl_GlobalInvocationID.x;
            if (tree >= trees) return;
            uint row = gl_WorkGroupID.y;
            uint node = data[tree >> 2u][tree & 3u];
            for (;;) {
                uvec4 entry = data[node];
                if (entry.x == 0xffffffffu) {
                    leafIndex[row * trees + tree] = entry.y;
                    return;
                }
                uint key = featureKey(featureBits[row * columns + entry.z]);
                node = key <= entry.w ? entry.x : entry.y;
            }
        }
        """;

    private final ResearchSamAssets.Forest forest;
    private final int columns, trees, groups, featureStride, leafStride;
    private final int[] buffers = new int[3];
    private int program, batchRows;

    static ResearchSamForestGpu open(ResearchSamAssets.Forest forest) {
        if (EGL_NO_CONTEXT.equals(eglGetCurrentContext())) throw new Unavailable("GLES forest needs a current context");
        var gpu = new ResearchSamForestGpu(forest);
        try {
            gpu.init();
            return gpu;
        } catch (RuntimeException | LinkageError ex) {
            gpu.close();
            throw ex;
        }
    }

    private ResearchSamForestGpu(ResearchSamAssets.Forest forest) {
        this.forest = forest;
        columns = forest.columns();
        trees = forest.treeCount();
        groups = (trees + LANES - 1) / LANES;
        featureStride = columns * Float.BYTES;
        leafStride = trees * Integer.BYTES;
    }

    private void init() {
        int roots = (trees + 3) / 4;
        long nodes = roots;
        for (int tree = 0; tree < trees; tree++) nodes += forest.nodeCount(tree);
        long modelBytes = nodes * NODE_BYTES;
        long[] blockLimit = new long[1];
        int[] groupLimit = new int[2];
        glGetInteger64v(GL_MAX_SHADER_STORAGE_BLOCK_SIZE, blockLimit, 0);
        glGetIntegeri_v(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 0, groupLimit, 0);
        glGetIntegeri_v(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 1, groupLimit, 1);
        checked("forest limits");
        batchRows = (int) Math.min(Math.min(MAX_BATCH_ROWS, groupLimit[1]),
            blockLimit[0] / Math.max(featureStride, leafStride));
        if (modelBytes > blockLimit[0] || modelBytes > Integer.MAX_VALUE || groups > groupLimit[0] || batchRows < 1)
            throw new Unavailable("GLES forest exceeds shader storage or dispatch limits");

        program = ResearchSamPrototypeGpu.program(TRAVERSE);
        int columnsUniform = glGetUniformLocation(program, "columns");
        int treesUniform = glGetUniformLocation(program, "trees");
        if (columnsUniform < 0 || treesUniform < 0) throw new Unavailable("Missing GLES forest uniforms");
        glUseProgram(program);
        glUniform1ui(columnsUniform, columns);
        glUniform1ui(treesUniform, trees);
        glGenBuffers(buffers.length, buffers, 0);
        checked("forest initialization");

        var model = pack(roots, (int) modelBytes);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[MODEL]);
        glBufferData(GL_SHADER_STORAGE_BUFFER, model.remaining(), model, GL_STATIC_DRAW);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[FEATURES]);
        glBufferData(GL_SHADER_STORAGE_BUFFER, Math.max(Float.BYTES, batchRows * featureStride), null, GL_STREAM_DRAW);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[LEAVES]);
        glBufferData(GL_SHADER_STORAGE_BUFFER, batchRows * leafStride, null, GL_STREAM_READ);
        checked("forest storage");
    }

    private ByteBuffer pack(int roots, int modelBytes) {
        var model = bytes(modelBytes);
        model.position(roots * NODE_BYTES);
        int root = roots;
        for (int tree = 0; tree < trees; tree++) {
            model.putInt(tree * Integer.BYTES, root);
            int count = forest.nodeCount(tree);
            for (int node = 0; node < count; node++) {
                int left = forest.left(tree, node);
                if (left < 0) {
                    model.putInt(-1).putInt(node).putInt(0).putInt(0);
                } else {
                    int feature = forest.feature(tree, node);
                    if (feature < 0) throw new Unavailable("GLES forest feature index out of range");
                    model.putInt(root + left).putInt(root + forest.right(tree, node)).putInt(feature)
                        .putInt(thresholdKey(forest.value(tree, node)));
                }
            }
            root += count;
        }
        model.flip();
        return model;
    }

    private static int thresholdKey(double threshold) {
        // CPU compares a binary32 feature promoted to double. Use the greatest binary32 <= the
        // original threshold, not the closest one. Integer ordering on the GPU preserves subnormals,
        // ties (including both zeros) and the CPU's unordered NaN branch without using shader FP.
        float floor = (float) threshold;
        if (floor > threshold) floor = Math.nextDown(floor);
        int bits = Float.floatToRawIntBits(floor == 0f ? 0f : floor);
        return bits < 0 ? ~bits : bits ^ Integer.MIN_VALUE;
    }

    double[] predict(float[][] features) {
        if (program == 0) throw new IllegalStateException("GLES forest is closed");
        for (float[] row : features) {
            if (row.length != columns) throw new IllegalArgumentException("Unexpected forest feature count");
        }
        double[] result = new double[features.length];
        if (features.length == 0) return result;
        glUseProgram(program);
        for (int binding = 0; binding < buffers.length; binding++)
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, binding, buffers[binding]);
        for (int start = 0; start < features.length;) {
            int count = Math.min(batchRows, features.length - start);
            if (columns != 0) uploadFeatures(features, start, count);
            glDispatchCompute(groups, count, 1);
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            checked("forest dispatch");
            readLeaves(result, start, count);
            start += count;
        }
        return result;
    }

    private void uploadFeatures(float[][] features, int start, int count) {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[FEATURES]);
        var mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0, count * featureStride,
            GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_RANGE_BIT);
        if (!(mapped instanceof ByteBuffer bytes)) throw new Unavailable("GLES forest feature map failed");
        try {
            var values = bytes.order(ByteOrder.nativeOrder()).asFloatBuffer();
            for (int i = start; i < start + count; i++) values.put(features[i]);
        } finally {
            if (!glUnmapBuffer(GL_SHADER_STORAGE_BUFFER)) throw new Unavailable("GLES forest feature unmap failed");
        }
    }

    private void readLeaves(double[] result, int start, int count) {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[LEAVES]);
        var mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0, count * leafStride, GL_MAP_READ_BIT);
        if (!(mapped instanceof ByteBuffer values)) throw new Unavailable("GLES forest result map failed");
        try {
            values.order(ByteOrder.nativeOrder());
            for (int row = start; row < start + count; row++) {
                double sum = 0;
                for (int tree = 0; tree < trees; tree++) {
                    int node = values.getInt();
                    if (node < 0 || node >= forest.nodeCount(tree) || forest.left(tree, node) >= 0)
                        throw new Unavailable("GLES forest returned an invalid leaf index");
                    sum += forest.value(tree, node);
                }
                result[row] = sum / trees;
            }
        } finally {
            if (!glUnmapBuffer(GL_SHADER_STORAGE_BUFFER)) throw new Unavailable("GLES forest result unmap failed");
        }
        checked("forest readback");
    }

    private static ByteBuffer bytes(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }

    @Override public void close() {
        if (program != 0) {
            glUseProgram(0);
            glDeleteProgram(program);
            program = 0;
        }
        glDeleteBuffers(buffers.length, buffers, 0);
        Arrays.fill(buffers, 0);
    }
}
