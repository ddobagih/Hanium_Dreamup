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
    final boolean cameraTest, allowGpuInvokeFallback, guidancePreload;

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
            captureRawOutputs,gpuPrecisionLossAllowed,gpuSerializationCacheEnabled,calibrationFixtureDeadlineElapsedNs,false,false,false);
    }

    public static FastSamRuntimeOptions forCameraTest(long loadDeadlineElapsedNs,long maximumResultAgeMs) {
        return noCheckGpu(2,loadDeadlineElapsedNs,maximumResultAgeMs,true);
    }

    public static FastSamRuntimeOptions forNoCheckLiveGuidance(int numThreads,long loadDeadlineElapsedNs,long maximumResultAgeMs) {
        return noCheckGpu(numThreads,loadDeadlineElapsedNs,maximumResultAgeMs,false);
    }

    /** Initialization failure must be reported before the user elects to use CPU. */
    public static FastSamRuntimeOptions forNoCheckGuidancePreload(Backend backend,int numThreads,
            long deadlineNs,long resultAgeMs) {
        return new FastSamRuntimeOptions(backend,numThreads,false,deadlineNs,resultAgeMs,
            false,false,false,0L,false,backend==Backend.GPU,true);
    }

    private static FastSamRuntimeOptions noCheckGpu(int numThreads,long loadDeadlineElapsedNs,
            long maximumResultAgeMs,boolean cameraTest) {
        return new FastSamRuntimeOptions(Backend.GPU,numThreads,true,loadDeadlineElapsedNs,maximumResultAgeMs,
            false,false,cameraTest,0L,cameraTest,true,false);
    }

    private FastSamRuntimeOptions(Backend requestedBackend,int numThreads,boolean allowCpuFallback,
            long loadDeadlineElapsedNs,long maximumResultAgeMs,boolean captureRawOutputs,
            boolean gpuPrecisionLossAllowed,boolean gpuSerializationCacheEnabled,
            long calibrationFixtureDeadlineElapsedNs,boolean cameraTest,boolean allowGpuInvokeFallback,boolean guidancePreload) {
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
        this.allowGpuInvokeFallback=allowGpuInvokeFallback;
        this.guidancePreload=guidancePreload;
    }
}
