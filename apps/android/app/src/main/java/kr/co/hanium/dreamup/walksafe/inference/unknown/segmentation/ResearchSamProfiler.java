package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation;

import android.content.Context;
import android.content.res.AssetManager;
import android.media.Image;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;
import java.util.List;
import java.util.function.Consumer;
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken;

import java.util.function.BooleanSupplier;

/** Read-only diagnostics. No result from this worker can reach metric or warning policy. */
public final class ResearchSamProfiler implements AutoCloseable {
    private static final String TAG = "WalkSafeSamTemporal";
    private static final long LUMA_INTERVAL_NS = 200_000_000L, TRACK_WINDOW_NS = 650_000_000L;
    private static final int LUMA_CAPACITY = 5;
    private final AssetManager assets;
    private final ResearchSamProcessor.GpuMode gpuMode;
    private final boolean budgetSem8;
    private final PowerManager power;
    private volatile BudgetPreview latestBudget;
    private final ArrayDeque<Luma> history = new ArrayDeque<>(LUMA_CAPACITY);
    private Thread worker;
    private long revision, latestLumaNs, dropped;
    private String geometry;
    private boolean closed, busy;
    private Observation pending;

    private record Luma(long ns, int width, int height, byte[] bytes) {}
    public record BudgetPreview(FastSamFrameToken token, int width, int height, int rgbGroups,
                                List<InstanceMask> additions) {}
    private record Observation(FastSamFrameToken token, long revision, int[] argb, float[][] tensors,
                               boolean home, boolean delivered, double samMs, double originalDecodeMs,
                               long enqueueNs, BooleanSupplier isCurrent, Consumer<BudgetPreview> onBudgetPreview) {}

    public ResearchSamProfiler(Context context, String gpuMode, boolean budgetSem8) {
        assets = context.getApplicationContext().getAssets();
        this.gpuMode = ResearchSamProcessor.GpuMode.parse(gpuMode);
        this.budgetSem8 = budgetSem8;
        power = budgetSem8 ? context.getSystemService(PowerManager.class) : null;
    }

    public BudgetPreview latestBudgetPreview() {
        var preview = latestBudget;
        return preview != null && preview.token.isFreshAt(SystemClock.elapsedRealtimeNanos(), 2_000L)
                ? preview : null;
    }

    // Synchronously copies only the Y plane, never retains Image. The 5 Hz target is a ceiling,
    // not a promise that the underlying camera/eligibility path supplies 5 Hz.
    public void offerImage(Image image, FastSamFrameToken token) {
        if (budgetSem8) return; // Frozen budget_sem8 has no LK/interframe continuation.
        long ns = token.capturedElapsedNs;
        if (token.width != image.getWidth() || token.height != image.getHeight() ||
                token.cpuImageTimestampNs != image.getTimestamp()) return;
        long version;
        synchronized (this) {
            if (closed) return;
            if (!token.geometryId.equals(geometry)) {
                clearStream();
                geometry = token.geometryId;
            }
            if (ns <= latestLumaNs || (latestLumaNs != 0 && ns - latestLumaNs < LUMA_INTERVAL_NS)) return;
            latestLumaNs = ns;
            version = revision;
        }
        try {
            var plane = image.getPlanes()[0];
            var data = plane.getBuffer().duplicate();
            int width = token.width, height = token.height;
            int row = plane.getRowStride(), step = plane.getPixelStride(), start = data.position();
            if (row <= 0 || step <= 0 || start + (long) (height - 1) * row + (long) (width - 1) * step >= data.limit()) return;
            byte[] packed = new byte[width * height];
            if (step == 1 && row == width) data.get(packed);
            else for (int y = 0; y < height; y++) {
                int offset = start + y * row, to = y * width;
                if (step == 1) {
                    data.position(offset);
                    data.get(packed, to, width);
                } else {
                    for (int x = 0; x < width; x++) packed[to + x] = data.get(offset + x * step);
                }
            }
            synchronized (this) {
                if (closed || version != revision || ns != latestLumaNs) return;
                if (history.size() == LUMA_CAPACITY) history.removeFirst();
                history.addLast(new Luma(ns, width, height, packed));
            }
        } catch (RuntimeException ex) {
            Log.w(TAG, "LUMA_NOT_CAPTURED " + ex.getClass().getSimpleName());
        }
    }

    public synchronized long revisionFor(FastSamFrameToken token) {
        if (!closed && budgetSem8 && !token.geometryId.equals(geometry)) {
            clearStream();
            geometry = token.geometryId;
        }
        return closed || (geometry != null && !geometry.equals(token.geometryId)) ? -1L : revision;
    }

    /** Ownership: snapshots are immutable arrays dedicated to this native flight (no pooling). */
    public synchronized void offerObservation(FastSamFrameToken token, long acceptedRevision, int[] argb,
            float[][] tensors, boolean home, boolean delivered, double samMs, double originalDecodeMs,
            BooleanSupplier isCurrent, Consumer<BudgetPreview> onBudgetPreview) {
        if (closed || revision != acceptedRevision || (geometry != null && !geometry.equals(token.geometryId))) return;
        if (busy) {
            dropped++;
            return;
        }
        if (geometry == null) geometry = token.geometryId;
        pending = new Observation(token, revision, argb, tensors, home, delivered, samMs, originalDecodeMs,
                SystemClock.elapsedRealtimeNanos(), isCurrent, onBudgetPreview);
        busy = true;
        if (worker == null) {
            worker = new Thread(this::work, "walksafe-sam-temporal-diagnostics");
            worker.setDaemon(true);
            worker.start();
        }
        notifyAll();
    }

    public synchronized void reset() { clearStream(); }

    private void clearStream() {
        revision++;
        latestBudget = null;
        history.clear();
        latestLumaNs = 0;
        geometry = null;
    }

    private synchronized ArrayList<Luma> takeInterframes(long lastNs, long observationNs, long version) {
        var result = new ArrayList<Luma>(LUMA_CAPACITY);
        if (closed || revision != version) return result;
        while (!history.isEmpty() && history.peekFirst().ns <= observationNs) {
            Luma next = history.removeFirst();
            if (next.ns > lastNs && next.ns < observationNs && next.ns - lastNs <= TRACK_WINDOW_NS) result.add(next);
        }
        return result;
    }

    private void work() {
        long appliedRevision = -1, lastObservationNs = 0, nextThermalNs = 0;
        int thermal = -1;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            long assetsStart = System.nanoTime();
            try (var processor = ResearchSamProcessor.load(assets, gpuMode, budgetSem8)) {
                Log.i(TAG, "HEADS_READY postprocess=" + (budgetSem8 ? "budget_sem8" : "legacy") +
                    " backend=OPENCV_CPU gpu_mode=" + gpuMode +
                    " gpu_renderer=" + processor.gpuRenderer() + " load_ms=" + ms(System.nanoTime() - assetsStart));
                while (true) {
                    Observation job;
                    synchronized (this) {
                        while (!closed && pending == null) wait();
                        if (closed) return;
                        job = pending;
                        pending = null;
                        if (revision != job.revision) { busy = false; continue; }
                    }
                    if (job.revision != appliedRevision) {
                        processor.reset();
                        lastObservationNs = 0;
                        appliedRevision = job.revision;
                    }
                    var token = job.token;
                    if (lastObservationNs != 0 && token.capturedElapsedNs <= lastObservationNs) {
                        processor.reset();
                        lastObservationNs = 0;
                    }
                    long startedNs = SystemClock.elapsedRealtimeNanos();
                    int flowOnly = 0, replayed = 0;
                    if (!budgetSem8) {
                        var between = takeInterframes(lastObservationNs, token.capturedElapsedNs, job.revision);
                        replayed = between.size();
                        for (Luma frame : between) {
                            flowOnly += processor.intermediate(frame.ns, frame.width, frame.height, frame.bytes).size();
                        }
                    }
                    long replayNs = SystemClock.elapsedRealtimeNanos() - startedNs;
                    var frame = processor.observation(token.capturedElapsedNs, token.width, token.height,
                        job.argb, job.tensors[0], job.tensors[1]);
                    long completed = SystemClock.elapsedRealtimeNanos();
                    long previous = lastObservationNs;
                    lastObservationNs = token.capturedElapsedNs;
                    long skipped;
                    synchronized (this) {
                        busy = false;
                        if (closed || revision != job.revision) continue;
                        skipped = dropped;
                    }
                    var budget = frame.budget();
                    if (budget != null) {
                        if (completed >= nextThermalNs) {
                            thermal = power != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ?
                                power.getCurrentThermalStatus() : -1;
                            nextThermalNs = completed + 5_000_000_000L;
                        }
                        if (job.delivered && job.isCurrent.getAsBoolean() && token.isFreshAt(completed, 2_000L)) {
                            var masks = frame.observations();
                            var preview = new BudgetPreview(token, frame.width(), frame.height(), budget.baseCount(),
                                List.copyOf(masks.subList(budget.baseCount(), masks.size())));
                            synchronized (this) {
                                if (closed || revision != job.revision) continue;
                                latestBudget = preview;
                            }
                            if (job.onBudgetPreview != null) job.onBudgetPreview.accept(preview);
                        }
                        Log.i(TAG, String.format(Locale.US,
                            "BUDGET_FRAME camera=%s epoch=%d frame=%d original_delivered=%s thermal=%d " +
                            "base=%d attempted=%d inspected=%d evaluated=%d added=%d busy_skips=%d " +
                            "sam_ms=%.2f old_decode_ms=%.2f rgb200_ms=%.2f refinement_ms=%.2f process_ms=%.2f " +
                            "worker_queue_ms=%.2f capture_to_budget_ms=%.2f capture_gap_ms=%.2f",
                            job.home ? "HOME" : "WALK", token.sessionEpoch, token.frameId, job.delivered, thermal,
                            budget.baseCount(), budget.attempted(), budget.inspected().length, budget.eligible().length,
                            budget.added(), skipped, job.samMs, job.originalDecodeMs, ms(budget.prefixNs()),
                            ms(budget.refinementNs()), ms(completed - startedNs), ms(startedNs - job.enqueueNs),
                            ms(completed - token.capturedElapsedNs),
                            previous == 0 ? -1d : ms(token.capturedElapsedNs - previous)));
                        continue;
                    }
                    Log.i(TAG, String.format(Locale.US,
                            "SHADOW_FRAME camera=%s epoch=%d frame=%d stream=%d original_delivered=%s res=%dx%d raw=%d rgb=%d semantic=%d observed=%d " +
                            "boxes_at_capture=%d flow_frames=%d flow_boxes_between=%d busy_skips=%d capture_gap_ms=%.2f prototype_backend=%s distribution_backend=%s semantic_rf_backend=%s " +
                            "sam_ms=%.2f old_decode_ms=%.2f input_ms=%.2f decode_ms=%.2f plane_ms=%.2f context_ms=%.2f " +
                            "base_ms=%.2f prototype_ms=%.2f distribution_ms=%.2f rf_ms=%.2f selection_ms=%.2f " +
                            "rgb_policy_ms=%.2f extension_ms=%.2f parts_ms=%.2f flow_at_capture_ms=%.2f " +
                            "flow_between_ms=%.2f shadow_wall_ms=%.2f capture_to_shadow_ms=%.2f",
                            job.home ? "HOME" : "WALK", token.sessionEpoch, token.frameId, job.revision, job.delivered,
                            frame.width(), frame.height(),
                            frame.rawCount(), frame.rgbCount(), frame.semanticCount(), frame.observations().size(),
                            frame.boxes().size(), replayed, flowOnly, skipped,
                            previous == 0 ? -1d : ms(token.capturedElapsedNs - previous), frame.gpuPrototype() ? "GLES31" : "CPU",
                            frame.gpuDistribution() ? "GLES31" : "CPU", frame.gpuForest() ? "GLES31" : "CPU",
                            job.samMs, job.originalDecodeMs,
                            ms(frame.inputNs()), ms(frame.decodeNs()), ms(frame.planeNs()), ms(frame.contextNs()),
                            ms(frame.baseNs()), ms(frame.prototypeNs()), ms(frame.distributionsNs()), ms(frame.rankNs()),
                            ms(frame.selectionNs()), ms(frame.rgbPolicyNs()), ms(frame.extensionNs()), ms(frame.partsNs()),
                            ms(frame.flowNs()), ms(replayNs), ms(completed - job.enqueueNs),
                            ms(completed - token.capturedElapsedNs)));
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException | LinkageError ex) {
            Log.e(TAG, "SHADOW_DISABLED " + ex.getClass().getSimpleName(), ex);
        } finally { close(); }
    }

    @Override public synchronized void close() {
        closed = true;
        clearStream();
        pending = null;
        notifyAll();
    }

    private static double ms(long ns) { return ns / 1e6; }
}
