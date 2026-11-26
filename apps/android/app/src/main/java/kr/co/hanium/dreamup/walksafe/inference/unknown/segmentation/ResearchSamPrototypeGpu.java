package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import static android.opengl.EGL14.*;
import static android.opengl.GLES31.*;

import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Opt-in, thread-confined GLES compute. Only the weighted 32 prototype moments run on GPU. */
final class ResearchSamPrototypeGpu implements AutoCloseable {
    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x40, BATCH = 16, CHANNELS = 32, MOMENTS = 64;
    private static final int TILE_CELLS = 512, BYTES_PER_WEIGHT = Integer.BYTES + Float.BYTES;
    private static final int PROTO = 0, OCCUPANCY = 1, SPANS = 2, PARTIAL = 3, OUTPUT = 4;
    private static final int[] NONE = {EGL_NONE};
    private static final String REDUCE = """
        #version 310 es
        precision highp float;
        precision highp int;
        layout(local_size_x=32, local_size_y=4) in;
        layout(std430, binding=0) readonly buffer Prototype { float p[]; };
        struct Weight { uint index; float value; };
        layout(std430, binding=1) readonly buffer Occupancy { Weight weights[]; };
        layout(std430, binding=2) readonly buffer Spans { uvec2 spans[]; };
        layout(std430, binding=3) writeonly buffer Partial { vec2 partial[]; };
        shared vec2 localSums[128];
        void main() {
            uint mask = gl_WorkGroupID.x;
            uint tile = gl_WorkGroupID.y;
            uint c = gl_LocalInvocationID.x;
            uint lane = gl_LocalInvocationID.y;
            uvec2 span = spans[mask];
            uint first = span.x + tile * 512u;
            uint stop = min(span.y, first + 512u);
            vec2 sum = vec2(0.0);
            for (uint i=first+lane; i<stop; i+=4u) {
                Weight w = weights[i];
                float x = p[w.index*32u+c];
                float x2 = x*x;
                sum += vec2(w.value*x, w.value*x2);
            }
            uint at = lane*32u+c;
            localSums[at] = sum;
            barrier();
            if (lane==0u) {
                uint dst = (mask*gl_NumWorkGroups.y+tile)*32u+c;
                partial[dst] = (localSums[c]+localSums[32u+c])+(localSums[64u+c]+localSums[96u+c]);
            }
        }
        """;
    private static final String MERGE = """
        #version 310 es
        precision highp float;
        precision highp int;
        layout(local_size_x=32) in;
        layout(std430, binding=3) readonly buffer Partial { vec2 partial[]; };
        layout(std430, binding=1) writeonly buffer Output { vec2 result[]; };
        uniform uint tiles;
        void main() {
            uint mask = gl_WorkGroupID.x;
            uint c = gl_LocalInvocationID.x;
            vec2 sum = vec2(0.0);
            for (uint i=0u; i<tiles; ++i) sum += partial[(mask*tiles+i)*32u+c];
            result[mask*32u+c] = sum;
        }
        """;

    static final class Unavailable extends RuntimeException {
        Unavailable(String reason) { super(reason); }
    }

    private final int[] buffers = new int[5];
    private final int[] sizes = new int[buffers.length];
    private final ByteBuffer spans = bytes(BATCH * 2 * Integer.BYTES);
    private final float[][] rows = new float[BATCH][];
    private final float[] denominators = new float[BATCH];
    private ByteBuffer packed, prototypes;
    private boolean bound;
    private EGLDisplay display = EGL_NO_DISPLAY;
    private EGLContext context = EGL_NO_CONTEXT;
    private EGLSurface surface = EGL_NO_SURFACE;
    private int reduce, merge, tilesUniform, count, maxWeights, outputOffset;
    private String renderer;

    static ResearchSamPrototypeGpu open(boolean prototypeRequested) {
        var gpu = new ResearchSamPrototypeGpu();
        try {
            gpu.init(prototypeRequested);
            return gpu;
        } catch (RuntimeException | LinkageError ex) {
            gpu.close();
            throw ex;
        }
    }

    private void init(boolean prototypeRequested) {
        if (!EGL_NO_CONTEXT.equals(eglGetCurrentContext())) throw new Unavailable("EGL thread already owns a context");
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (EGL_NO_DISPLAY.equals(display) || !eglInitialize(display, null, 0, null, 0)) throw eglFailure("initialize");
        int[] attributes = {EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] version = new int[1];
        if (!eglChooseConfig(display, attributes, 0, configs, 0, configs.length, version, 0) || version[0] != 1)
            throw eglFailure("config");
        if (!eglBindAPI(EGL_OPENGL_ES_API)) throw eglFailure("bind API");
        context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT, new int[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE}, 0);
        if (EGL_NO_CONTEXT.equals(context)) throw eglFailure("context");
        surface = eglCreatePbufferSurface(display, configs[0], new int[]{EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE}, 0);
        if (EGL_NO_SURFACE.equals(surface) || !eglMakeCurrent(display, surface, surface, context)) throw eglFailure("current");
        bound = true;
        glGetIntegerv(GL_MAJOR_VERSION, version, 0);
        int major = version[0];
        glGetIntegerv(GL_MINOR_VERSION, version, 0);
        if (major < 3 || (major == 3 && version[0] < 1)) throw new Unavailable("OpenGL ES 3.1 compute not supported");
        renderer = glGetString(GL_RENDERER);
        if (!prototypeRequested) return;
        reduce = program(REDUCE);
        merge = program(MERGE);
        tilesUniform = glGetUniformLocation(merge, "tiles");
        if (tilesUniform < 0) throw new Unavailable("missing tile count uniform");
        glGenBuffers(buffers.length, buffers, 0);
        checked("initialization");
    }

    String renderer() { return renderer; }

    void begin(float[] z, int pixels, int firstColumn) {
        if (count != 0 || pixels <= 0 || z.length != pixels * CHANNELS) throw new IllegalStateException("Invalid prototype frame");
        outputOffset = firstColumn;
        int weightCapacity = pixels * BATCH * BYTES_PER_WEIGHT;
        if (packed == null || packed.capacity() < weightCapacity) packed = bytes(weightCapacity);
        int protoBytes = z.length * Float.BYTES;
        if (prototypes == null || prototypes.capacity() < protoBytes) prototypes = bytes(protoBytes);
        prototypes.asFloatBuffer().put(z);
        upload(PROTO, protoBytes, prototypes);
    }

    /** Occupancies were area-resized on CPU exactly as in the reference. Sparse upload saves zero cells. */
    void append(float[] occupancy, int pixels, float denominator, float[] row) {
        int first = packed.position() / BYTES_PER_WEIGHT;
        for (int p = 0; p < pixels; p++) {
            if (occupancy[p] != 0f) packed.putInt(p).putFloat(occupancy[p]);
        }
        int end = packed.position() / BYTES_PER_WEIGHT;
        spans.putInt(first).putInt(end);
        maxWeights = Math.max(maxWeights, end - first);
        rows[count] = row;
        denominators[count] = denominator;
        if (++count == BATCH) flush();
    }

    void flush() {
        if (count == 0) return;
        packed.flip();
        spans.flip();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, PROTO, buffers[PROTO]);
        int tiles = Math.max(1, (maxWeights + TILE_CELLS - 1) / TILE_CELLS);
        upload(OCCUPANCY, Math.max(BYTES_PER_WEIGHT, packed.remaining()), packed.hasRemaining() ? packed : null);
        upload(SPANS, spans.remaining(), spans);
        upload(PARTIAL, count * tiles * MOMENTS * Float.BYTES, null);
        int outputBytes = count * MOMENTS * Float.BYTES;
        upload(OUTPUT, outputBytes, null);
        glUseProgram(reduce);
        glDispatchCompute(count, tiles, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, buffers[OUTPUT]);
        glUseProgram(merge);
        glUniform1ui(tilesUniform, tiles);
        glDispatchCompute(count, 1, 1);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        checked("dispatch");
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[OUTPUT]);
        // Map synchronizes the result. The prototype timing includes uploads and readback.
        var mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0, outputBytes, GL_MAP_READ_BIT);
        if (!(mapped instanceof ByteBuffer bytes)) throw new Unavailable("GLES prototype result map failed");
        try {
            FloatBuffer values = bytes.order(ByteOrder.nativeOrder()).asFloatBuffer();
            for (int i = 0; i < count; i++) {
                float den = denominators[i];
                float[] row = rows[i];
                for (int c = 0; c < CHANNELS; c++) {
                    float mean = values.get() / den, second = values.get() / den;
                    if (!Float.isFinite(mean) || !Float.isFinite(second)) throw new Unavailable("Non-finite GLES prototype moments");
                    row[outputOffset + c] = mean;
                    row[outputOffset + CHANNELS + c] = (float) Math.sqrt(Math.max(0f, second - mean * mean));
                }
                rows[i] = null;
            }
        } finally {
            if (!glUnmapBuffer(GL_SHADER_STORAGE_BUFFER)) throw new Unavailable("GLES prototype result unmap failed");
        }
        checked("readback");
        count = maxWeights = 0;
        packed.clear();
        spans.clear();
    }

    private void upload(int binding, int size, ByteBuffer from) {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers[binding]);
        if (sizes[binding] < size) {
            glBufferData(GL_SHADER_STORAGE_BUFFER, size, from, binding >= PARTIAL ? GL_DYNAMIC_COPY : GL_STREAM_DRAW);
            sizes[binding] = size;
        } else if (from != null) glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, size, from);
        if (binding != OUTPUT) glBindBufferBase(GL_SHADER_STORAGE_BUFFER, binding, buffers[binding]);
    }
    private static ByteBuffer bytes(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()); }

    static int program(String source) {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        int result = glCreateProgram();
        int[] status = new int[1];
        boolean linked = false;
        try {
            glShaderSource(shader, source);
            glCompileShader(shader);
            glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0);
            if (status[0] != GL_TRUE) throw new Unavailable("GLES compute compile: " + glGetShaderInfoLog(shader));
            glAttachShader(result, shader);
            glLinkProgram(result);
            glGetProgramiv(result, GL_LINK_STATUS, status, 0);
            if (status[0] != GL_TRUE) throw new Unavailable("GLES compute link: " + glGetProgramInfoLog(result));
            linked = true;
            return result;
        } finally {
            glDeleteShader(shader);
            if (!linked) glDeleteProgram(result);
        }
    }

    private static Unavailable eglFailure(String where) { return new Unavailable("EGL " + where + " 0x" + Integer.toHexString(eglGetError())); }

    static void checked(String where) {
        int error = glGetError();
        if (error != GL_NO_ERROR) throw new Unavailable("GLES " + where + " 0x" + Integer.toHexString(error));
    }

    @Override public void close() {
        if (bound) {
            if (reduce != 0 && merge != 0) glDeleteBuffers(buffers.length, buffers, 0);
            if (reduce != 0) glDeleteProgram(reduce);
            if (merge != 0) glDeleteProgram(merge);
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            bound = false;
        }
        if (!EGL_NO_SURFACE.equals(surface)) eglDestroySurface(display, surface);
        if (!EGL_NO_CONTEXT.equals(context)) eglDestroyContext(display, context);
        surface = EGL_NO_SURFACE;
        context = EGL_NO_CONTEXT;
        // The rest of the app can be rendering on this EGLDisplay: never eglTerminate it here.
    }
}
