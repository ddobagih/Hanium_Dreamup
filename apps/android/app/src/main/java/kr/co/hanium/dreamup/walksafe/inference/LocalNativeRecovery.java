package kr.co.hanium.dreamup.walksafe.inference;

import java.util.concurrent.CompletableFuture;

/** Process-lifetime quarantine, not a physical release receipt. No in-process reset. */
public final class LocalNativeRecovery {
    /** Hard physical JNI availability bound, not a live evidence/result delivery TTL. */
    public static final long INVOKE_HARD_BUDGET_MS=30_000L;
    private static final CompletableFuture<String> required=new CompletableFuture<>();
    private LocalNativeRecovery() {}
    public static CompletableFuture<String> requiredFuture(){return required;}
    public static boolean isRequired(){return required.isDone();}
    public static void requireAvailable(){if(isRequired())throw new IllegalStateException("Native release unconfirmed; fully exit and reopen app");}
    private static final java.util.concurrent.ScheduledExecutorService deadlines=
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"walksafe-local-native-watchdog");t.setDaemon(true);return t;});
    public static final class Operation implements AutoCloseable {
        private final java.util.concurrent.ScheduledFuture<?> timer;
        private Operation(String phase,long budgetMs){timer=deadlines.schedule(()->markRequired(phase),budgetMs,java.util.concurrent.TimeUnit.MILLISECONDS);}
        @Override public void close(){timer.cancel(false);}
    }
    public static Operation watch(String phase,long budgetMs){return new Operation(phase,budgetMs);}
    /** Bounded user outcome; the input remains the sole real physical cleanup result. */
    public static CompletableFuture<Boolean> boundedRelease(CompletableFuture<Boolean> physicalResult,long budgetMs){
        CompletableFuture<Boolean> outcome=new CompletableFuture<>();
        java.util.concurrent.atomic.AtomicBoolean terminal=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.ScheduledFuture<?> timer=deadlines.schedule(()->{
            if(terminal.compareAndSet(false,true)){markRequired("release");outcome.complete(false);}
        },budgetMs,java.util.concurrent.TimeUnit.MILLISECONDS);
        physicalResult.whenComplete((ok,error)->{if(terminal.compareAndSet(false,true))outcome.complete(error==null && Boolean.TRUE.equals(ok));timer.cancel(false);});
        return outcome;
    }
    public static boolean mayExitClone(boolean noCheck,String packageName,String processName,boolean userRequested){
        return noCheck && userRequested && isRequired() && "kr.co.hanium.dreamup.walksafe.e7nocheck".equals(packageName) && packageName.equals(processName);
    }
    public static void markRequired(String phase) {required.complete(phase);}
}
