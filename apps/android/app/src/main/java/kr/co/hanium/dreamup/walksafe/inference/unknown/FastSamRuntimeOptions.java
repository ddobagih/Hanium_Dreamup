package kr.co.hanium.dreamup.walksafe.inference.unknown;

import java.util.Objects;

/** A selected configuration, not a claim that the configuration passed device calibration. */
public final class FastSamRuntimeOptions {
    public enum Backend { CPU, GPU }
    public final Backend requestedBackend;
    public final int numThreads;
    public final boolean allowCpuFallback, captureRawOutputs;
    public final boolean gpuPrecisionLossAllowed, gpuSerializationCacheEnabled;
    public final long loadDeadlineElapsedNs, maximumResultAgeMs, calibrationFixtureDeadlineElapsedNs;
    final boolean cameraTest;

    public FastSamRuntimeOptions(Backend requestedBackend,int numThreads,boolean allowCpuFallback,
            long loadDeadlineElapsedNs,long maximumResultAgeMs,boolean captureRawOutputs) {
        this(requestedBackend,numThreads,allowCpuFallback,loadDeadlineElapsedNs,maximumResultAgeMs,
            captureRawOutputs,false,false);
    }

    /** Precision relaxation/cache use are explicit experiments until device evidence selects them.
     * Cache configuration does not prove a native cache hit or numerical output equivalence. */
    public FastSamRuntimeOptions(Backend requestedBackend,int numThreads,boolean allowCpuFallback,
            long loadDeadlineElapsedNs,long maximumResultAgeMs,boolean captureRawOutputs,
            boolean gpuPrecisionLossAllowed,boolean gpuSerializationCacheEnabled) {
        this(requestedBackend,numThreads,allowCpuFallback,loadDeadlineElapsedNs,maximumResultAgeMs,
            captureRawOutputs,gpuPrecisionLossAllowed,gpuSerializationCacheEnabled,0L);
    }

    /** Static numerical references use the caller's absolute work deadline, never a live-age budget.
     * Zero preserves the existing fixture/live freshness contract. Live tokens always retain their TTL. */
    public FastSamRuntimeOptions(Backend requestedBackend,int numThreads,boolean allowCpuFallback,
            long loadDeadlineElapsedNs,long maximumResultAgeMs,boolean captureRawOutputs,
            boolean gpuPrecisionLossAllowed,boolean gpuSerializationCacheEnabled,
            long calibrationFixtureDeadlineElapsedNs) {
        this(requestedBackend,numThreads,allowCpuFallback,loadDeadlineElapsedNs,maximumResultAgeMs,
            captureRawOutputs,gpuPrecisionLossAllowed,gpuSerializationCacheEnabled,calibrationFixtureDeadlineElapsedNs,false);
    }

    public static FastSamRuntimeOptions forCameraTest(long loadDeadlineElapsedNs,long maximumResultAgeMs) {
        return new FastSamRuntimeOptions(Backend.CPU,2,false,loadDeadlineElapsedNs,maximumResultAgeMs,
            false,false,false,0L,true);
    }

    private FastSamRuntimeOptions(Backend requestedBackend,int numThreads,boolean allowCpuFallback,
            long loadDeadlineElapsedNs,long maximumResultAgeMs,boolean captureRawOutputs,
            boolean gpuPrecisionLossAllowed,boolean gpuSerializationCacheEnabled,
            long calibrationFixtureDeadlineElapsedNs,boolean cameraTest) {
        this.requestedBackend=Objects.requireNonNull(requestedBackend,"backend");
        if(numThreads<1 || numThreads>Math.max(1,Runtime.getRuntime().availableProcessors()))
            throw new IllegalArgumentException("threads must be within 1..availableProcessors");
        if(loadDeadlineElapsedNs<=0 || maximumResultAgeMs<1 || maximumResultAgeMs>5000 ||
                calibrationFixtureDeadlineElapsedNs<0 || calibrationFixtureDeadlineElapsedNs>loadDeadlineElapsedNs)
            throw new IllegalArgumentException("Invalid load deadline or result age");
        this.numThreads=numThreads;this.allowCpuFallback=allowCpuFallback;
        this.loadDeadlineElapsedNs=loadDeadlineElapsedNs;this.maximumResultAgeMs=maximumResultAgeMs;
        this.calibrationFixtureDeadlineElapsedNs=calibrationFixtureDeadlineElapsedNs;
        this.captureRawOutputs=captureRawOutputs;
        this.gpuPrecisionLossAllowed=gpuPrecisionLossAllowed;
        this.gpuSerializationCacheEnabled=gpuSerializationCacheEnabled;
        this.cameraTest=cameraTest;
    }
}
