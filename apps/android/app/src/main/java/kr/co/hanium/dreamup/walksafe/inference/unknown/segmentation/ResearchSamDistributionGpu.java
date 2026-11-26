package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import static android.opengl.GLES31.*;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

/** Opt-in GLES interior distributions. The caller owns the current EGL context. */
final class ResearchSamDistributionGpu implements AutoCloseable {
    private static final int BATCH = 16, PLANES = 2, INTERIOR = 8, COLUMNS = 10;
    private static final int VALUES = 0, MASKS = 1, SPANS = 2, OUTPUT = 3;
    private static final int SPAN_WORDS = 5, RESULT_BYTES = 16 * Integer.BYTES;
    private static final long MAX_SCRATCH_BYTES = 16L << 20, WAIT_NS = 1_000_000_000L;
    private static final double[] QUANTILES = {.1, .5, .9};

    // One workgroup per compact mask and plane. Refine exactly to the float32 bit pattern
    // for each of the six adjacent ranks; equal prefixes share one histogram. No whole-frame
    // sort or dense per-mask plane copies. The first radix pass also reduces centered squares.
    private static final String COMPUTE = """
        #version 310 es
        precision highp float;
        precision highp int;
        layout(local_size_x = 64) in;
        struct Span { uint offset; uint words; uint pixel; uint stride; uint area; };
        // Two unused key slots are std430 struct padding (64-byte stride).
        struct Result { vec2 moments; uvec2 bounds; uvec4 counts; uint keys[8]; };
        layout(std430, binding=0) readonly buffer Planes { uint planeBits[]; };
        layout(std430, binding=1) readonly buffer Masks { uint maskBits[]; };
        layout(std430, binding=2) readonly buffer Spans { Span spans[]; };
        layout(std430, binding=3) writeonly buffer Results { Result results[]; };
        uniform uint width;
        uniform uint pixels;
        shared float sums[64];
        shared uvec4 counts[64];
        shared uvec2 bounds[64];
        shared uint histogram[6 * 256];
        shared uint prefixes[6];
        shared uint ranks[6];
        shared uint owners[6];
        shared float center;

        // Binary32 in unsigned ascending order (negative values included).
        uint keyOf(uint bits) {
            return (bits & 0x80000000u) != 0u ? ~bits : bits ^ 0x80000000u;
        }
        uint pixelOf(Span span, uint word) {
            uint y = word / span.stride;
            return span.pixel + y * width + (word - y * span.stride) * 32u;
        }
        void addWord(inout float sum, inout float error, float part) {
            float adjusted = part - error;
            float nextSum = sum + adjusted;
            error = (nextSum - sum) - adjusted;
            sum = nextSum;
        }

        void main() {
            uint lane = gl_LocalInvocationID.x;
            uint mask = gl_WorkGroupID.x, plane = gl_WorkGroupID.y;
            uint outputIndex = mask * 2u + plane, planeOffset = plane * pixels;
            Span span = spans[mask];
            uvec4 tally = uvec4(0u);
            uint least = 0xffffffffu, greatest = 0u;
            float sum = 0.0, error = 0.0;
            for (uint w = lane; w < span.words; w += 64u) {
                uint bits = maskBits[span.offset + w];
                if (bits == 0u) continue;
                uint p = planeOffset + pixelOf(span, w);
                float part = 0.0;
                do {
                    uint raw = planeBits[p + uint(findLSB(bits))];
                    bits &= bits - 1u;
                    // A nonfinite sample lowers the device count, so the host rejects the row.
                    if ((raw & 0x7f800000u) == 0x7f800000u) continue;
                    uint key = keyOf(raw);
                    part += uintBitsToFloat(raw);
                    least = min(least, key);
                    greatest = max(greatest, key);
                    // Ordered keys for the exact binary32 cutoffs .15f, .5f and .8f.
                    tally += uvec4(1u, uint(key < 0xbe19999au), uint(key >= 0xbf000000u),
                                        uint(key >= 0xbf4ccccdu));
                } while (bits != 0u);
                addWord(sum, error, part);
            }
            sums[lane] = sum;
            counts[lane] = tally;
            bounds[lane] = uvec2(least, greatest);
            barrier();
            for (uint step = 32u; step != 0u; step >>= 1u) {
                if (lane < step) {
                    sums[lane] += sums[lane + step];
                    counts[lane] += counts[lane + step];
                    bounds[lane] = uvec2(min(bounds[lane].x, bounds[lane + step].x),
                                         max(bounds[lane].y, bounds[lane + step].y));
                }
                barrier();
            }
            uint n = counts[0].x;
            uvec2 limits = bounds[0];
            if (lane == 0u) {
                results[outputIndex].counts = counts[0];
                results[outputIndex].bounds = limits;
            }
            if (n != span.area || n == 0u) return;
            if (limits.x == limits.y) {
                // Readback uses the exact key for the mean of identical samples.
                if (lane == 0u) results[outputIndex].moments = vec2(0.0);
                if (lane < 6u) results[outputIndex].keys[lane] = limits.x;
                return;
            }

            int firstShift = (findMSB(limits.x ^ limits.y) / 8) * 8;
            if (lane == 0u) center = sums[0] / float(n);
            if (lane < 6u) {
                // Floor/ceil((n - 1) * q) via exact tenths; two ranks per quantile.
                uint tenths = (n - 1u) * (1u + (lane / 2u) * 4u);
                ranks[lane] = (tenths + (lane % 2u) * 9u) / 10u;
                prefixes[lane] = limits.x & (0xffffff00u << uint(firstShift));
            }
            barrier();

            for (int shift = firstShift; shift >= 0; shift -= 8) {
                uint prefixMask = 0xffffff00u << uint(shift);
                bool first = shift == firstShift;
                uint usedBuckets = first ? 256u : 6u * 256u;
                for (uint i = lane; i < usedBuckets; i += 64u) histogram[i] = 0u;
                if (lane < 6u) {
                    uint owner = lane;
                    for (uint i = 0u; i < lane; ++i) {
                        if (prefixes[i] == prefixes[lane]) { owner = i; break; }
                    }
                    owners[lane] = owner;
                }
                barrier();
                float squares = 0.0, squareError = 0.0;
                for (uint w = lane; w < span.words; w += 64u) {
                    uint bits = maskBits[span.offset + w];
                    if (bits == 0u) continue;
                    uint p = planeOffset + pixelOf(span, w);
                    float part = 0.0;
                    do {
                        uint raw = planeBits[p + uint(findLSB(bits))];
                        bits &= bits - 1u;
                        uint key = keyOf(raw);
                        uint digit = (key >> uint(shift)) & 255u;
                        if (first) {
                            float delta = uintBitsToFloat(raw) - center;
                            part += delta * delta;
                            atomicAdd(histogram[digit], 1u);
                        } else {
                            uint prefix = key & prefixMask;
                            for (uint rank = 0u; rank < 6u; ++rank) {
                                if (owners[rank] == rank && prefixes[rank] == prefix) {
                                    atomicAdd(histogram[rank * 256u + digit], 1u);
                                    break;
                                }
                            }
                        }
                    } while (bits != 0u);
                    if (first) addWord(squares, squareError, part);
                }
                if (first) sums[lane] = squares;
                barrier();
                if (lane < 6u) {
                    uint rank = ranks[lane];
                    uint start = owners[lane] * 256u;
                    uint digit = 0u;
                    for (; digit < 256u; ++digit) {
                        uint size = histogram[start + digit];
                        if (rank < size) break;
                        rank -= size;
                    }
                    if (digit == 256u) {
                        // Neither this key nor this rank can resolve to a finite sample.
                        prefixes[lane] = 0u;
                        ranks[lane] = 0xffffffffu;
                    } else {
                        prefixes[lane] |= digit << uint(shift);
                        ranks[lane] = rank;
                    }
                }
                barrier();
            }
            if (lane < 6u) results[outputIndex].keys[lane] = prefixes[lane];
            for (uint step = 32u; step != 0u; step >>= 1u) {
                if (lane < step) sums[lane] += sums[lane + step];
                barrier();
            }
            if (lane == 0u) results[outputIndex].moments = vec2(center, sums[0] / float(n));
        }
        """;

    private final int[] buffers = new int[4], sizes = new int[buffers.length];
    private final IntBuffer spans = bytes(BATCH * SPAN_WORDS * Integer.BYTES).asIntBuffer();
    private final float[][] rows = new float[BATCH][];
    private final int[] areas = new int[BATCH];
    private final float[] staging = new float[BATCH * PLANES * INTERIOR];
    private FloatBuffer planes;
    private LongBuffer masks;
    private int program, widthUniform, pixelsUniform, width, pixels, firstColumn, count;

    static ResearchSamDistributionGpu open() {
        var gpu = new ResearchSamDistributionGpu();
        try {
            gpu.program = ResearchSamPrototypeGpu.program(COMPUTE);
            gpu.widthUniform = glGetUniformLocation(gpu.program, "width");
            gpu.pixelsUniform = glGetUniformLocation(gpu.program, "pixels");
            if (gpu.widthUniform < 0 || gpu.pixelsUniform < 0) throw unavailable("missing uniforms");
            glGenBuffers(gpu.buffers.length, gpu.buffers, 0);
            ResearchSamPrototypeGpu.checked("distribution initialization");
            return gpu;
        } catch (RuntimeException | LinkageError ex) {
            gpu.close();
            throw ex;
        }
    }

    void begin(float[] rgb, float[] context, int width, int height, int firstColumn) {
        long area = (long) width * height;
        long maskBytes = (long) BATCH * height * ((width + 63L) / 64L) * Long.BYTES;
        if (width <= 0 || height <= 0 || area > MAX_SCRATCH_BYTES / (PLANES * Float.BYTES)
            || maskBytes > MAX_SCRATCH_BYTES || rgb.length < area || context.length < area)
            throw unavailable("unsupported plane dimensions");
        this.width = width;
        this.pixels = (int) area;
        this.firstColumn = firstColumn;
        int planeFloats = pixels * PLANES;
        if (planes == null || planes.capacity() < planeFloats)
            planes = bytes(planeFloats * Float.BYTES).asFloatBuffer();
        if (masks == null || masks.capacity() < maskBytes / Long.BYTES)
            masks = bytes((int) maskBytes).asLongBuffer();
        planes.clear();
        planes.put(rgb, 0, pixels).put(context, 0, pixels).flip();
        upload(VALUES, planeFloats * Float.BYTES, planes);
        ResearchSamPrototypeGpu.checked("distribution plane upload");
    }

    /** Words are row-major, aligned to a frame 64-pixel boundary, least significant bit first. */
    void append(long[] words, int top, int firstWord, int stride, int area, float[] row) {
        if (area <= 0) throw unavailable("empty interior");
        spans.put(masks.position() * 2).put(words.length * 2).put(top * width + firstWord * 64)
            .put(stride * 2).put(area);
        masks.put(words); // Android's native little-endian longs map to low/high uint words.
        areas[count] = area;
        rows[count++] = row;
        if (count == BATCH) flush();
    }

    void flush() {
        if (count == 0) return;
        masks.flip();
        spans.flip();
        int outputBytes = count * PLANES * RESULT_BYTES;
        upload(MASKS, masks.remaining() * Long.BYTES, masks);
        upload(SPANS, spans.remaining() * Integer.BYTES, spans);
        upload(OUTPUT, outputBytes, null);
        for (int slot = 0; slot < buffers.length; slot++)
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, slot, buffers[slot]);
        glUseProgram(program);
        glUniform1ui(widthUniform, width);
        glUniform1ui(pixelsUniform, pixels);
        glDispatchCompute(count, PLANES, 1);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        ResearchSamPrototypeGpu.checked("distribution dispatch");
        waitForDispatch();

        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[OUTPUT]);
        var mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0, outputBytes, GL_MAP_READ_BIT);
        if (!(mapped instanceof ByteBuffer data)) throw unavailable("result map failed");
        try {
            data.order(ByteOrder.nativeOrder());
            int at = 0;
            for (int i = 0; i < count; i++) {
                at = read(data, areas[i], at);
                at = read(data, areas[i], at);
            }
        } finally {
            if (!glUnmapBuffer(GL_SHADER_STORAGE_BUFFER)) throw unavailable("result unmap failed");
        }
        ResearchSamPrototypeGpu.checked("distribution readback");
        for (int i = 0; i < count; i++) {
            int start = i * PLANES * INTERIOR;
            System.arraycopy(staging, start, rows[i], firstColumn, INTERIOR);
            System.arraycopy(staging, start + INTERIOR, rows[i], firstColumn + COLUMNS, INTERIOR);
            rows[i] = null;
        }
        count = 0;
        masks.clear();
        spans.clear();
    }

    private int read(ByteBuffer data, int area, int at) {
        float mean = data.getFloat(), variance = data.getFloat();
        float min = decode(data.getInt()), max = decode(data.getInt());
        int samples = data.getInt(), below15 = data.getInt(), above50 = data.getInt(), above80 = data.getInt();
        if (samples != area || below15 < 0 || above80 < 0 || above80 > above50 || above50 > area
            || below15 > area - above50 || !Float.isFinite(mean) || !Float.isFinite(variance)
            || variance < 0f || !Float.isFinite(min) || !Float.isFinite(max) || min > max)
            throw unavailable("invalid device moments or sample counts");
        staging[at++] = min == max ? min : mean;
        staging[at++] = (float) Math.sqrt(variance);
        for (double q : QUANTILES) {
            float lo = decode(data.getInt()), hi = decode(data.getInt());
            if (!Float.isFinite(lo) || !Float.isFinite(hi) || lo < min || hi > max || lo > hi)
                throw unavailable("invalid device quantile endpoints");
            double index = (area - 1) * q;
            // Match CUDA's double interpolation on adjacent original binary32 samples.
            staging[at++] = (float) (lo + ((double) hi - lo) * (index - Math.floor(index)));
        }
        data.position(data.position() + 2 * Integer.BYTES); // std430 result padding.
        staging[at++] = (float) ((double) below15 / area);
        staging[at++] = (float) ((double) above50 / area);
        staging[at++] = (float) ((double) above80 / area);
        return at;
    }

    private static float decode(int key) {
        return Float.intBitsToFloat(key < 0 ? key ^ Integer.MIN_VALUE : ~key);
    }

    private static void waitForDispatch() {
        long fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (fence == 0L) throw unavailable("could not create fence");
        try {
            int state = glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, WAIT_NS);
            if (state == GL_TIMEOUT_EXPIRED) throw unavailable("dispatch timed out");
            if (state != GL_ALREADY_SIGNALED && state != GL_CONDITION_SATISFIED)
                throw unavailable("fence wait failed");
        } finally {
            glDeleteSync(fence);
        }
    }

    private void upload(int slot, int size, Buffer from) {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[slot]);
        if (sizes[slot] < size) {
            glBufferData(GL_SHADER_STORAGE_BUFFER, size, from, slot == OUTPUT ? GL_DYNAMIC_COPY : GL_STREAM_DRAW);
            sizes[slot] = size;
        } else if (from != null) glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, size, from);
    }

    private static ByteBuffer bytes(int size) {
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
    }

    private static ResearchSamPrototypeGpu.Unavailable unavailable(String reason) {
        return new ResearchSamPrototypeGpu.Unavailable("GLES distribution: " + reason);
    }

    @Override public void close() {
        if (program == 0) return;
        glDeleteBuffers(buffers.length, buffers, 0);
        glDeleteProgram(program);
        program = 0;
        planes = null;
        masks = null;
        Arrays.fill(rows, null);
    }
}
