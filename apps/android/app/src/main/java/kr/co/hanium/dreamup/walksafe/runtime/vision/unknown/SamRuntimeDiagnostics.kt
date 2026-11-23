package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamRuntimeService
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.RecognitionStageReason

internal enum class SamCutStatus { OK_BEST_EFFORT, ABSENT, VERSION_RACE, MAIN_TIMEOUT, FAILED }
internal data class SamOwnerCut(val owner: Long, val request: Long, val sourceGeneration: Long,
    val status: SamCutStatus, val service: FastSamRuntimeService.RuntimeScalars?)
internal data class SamRuntimeCut(val status: SamCutStatus, val owner: SamOwnerCut? = null,
    val primary: LongArray? = null, val recognition: RecognitionStageSnapshot? = null,
    val camera: LongArray? = null, val control: LongArray? = null) {
    fun text(): String = buildString {
        append("SAM_RUNTIME_SCALARS_V1\tstatus=").append(status.name)
        append("\tmeasurement=BEST_EFFORT_NOT_QUALIFICATION\n")
        fun row(key: String, value: Any?) { append(key).append('\t').append(value ?: "UNOBSERVED").append('\n') }
        val o = owner
        row("ownerStatus", o?.status?.name); row("owner", o?.owner); row("request", o?.request); row("sourceGeneration", o?.sourceGeneration)
        val s = o?.service
        if (s != null) {
            row("samEpoch", s.epoch); row("admitted", s.admitted); row("completed", s.completed); row("stale", s.stale)
            row("cpuPostCompleted", s.cpuPostCompleted); row("rejected", s.rejected); row("replaced", s.replaced)
            row("nativeEntries", s.nativeEntries); row("nativeReturns", s.nativeReturns)
            row("capturedNs", s.capturedNs); row("nativeEntryNs", s.nativeEntryNs)
            row("nativeReturnHandoffNs", s.nativeReturnNs); row("postFinishedNs", s.postFinishedNs)
            row("capturedFrameId", s.capturedFrameId); row("returnedFrameId", s.returnedFrameId); row("postFrameId", s.postFrameId)
            row("pending", s.pending); row("inflight", s.inflight); row("copying", s.copying); row("stopping", s.stopping)
            row("preparedNotAdmission", s.prepared); row("activatedNotAdmission", s.activated); row("failure", s.failure.name)
            row("observedActualBackend", s.actualBackend?.name); row("observedRequestedBackend", s.requestedBackend?.name)
            row("observedThreads", s.observedThreads); row("observedGpuDelegate", if(s.prepared) s.observedGpuDelegate else null)
            row("observedFallback", if(s.prepared) s.observedFallback else null)
        } else row("service", null)
        primary?.let { a -> PRIMARY_KEYS.forEachIndexed { i, k -> row(k, a[i].takeIf { it >= 0 }) } }
        recognition?.let { r ->
            row("recognitionGeneration", r.generation)
            RecognitionStageReason.entries.forEach { row("stage_" + it.name, r.counts[it.ordinal]) }
        }
        camera?.let { a -> CAMERA_KEYS.forEachIndexed { i,k -> row(k,a[i].takeIf { it >= 0 }) } }
        control?.let { a -> CONTROL_KEYS.forEachIndexed { i,k -> row(k,a[i].takeIf { it >= 0 }) } }
        SamRuntimeDiagnostics.speechSnapshot().forEachIndexed { i,n -> row("allLiveRisk_" + kr.co.hanium.dreamup.walksafe.feedback.SpeechOutputOutcome.entries[i].name, n) }
        SamRuntimeDiagnostics.controlSnapshot().forEachIndexed { i,n -> row("control_" + SamControlResult.entries[i].name, n) }
    }
    companion object {
        val PRIMARY_KEYS = listOf("primaryGeneration", "primaryLoadGeneration", "primaryAvailable", "primaryClosing", "primaryInflight",
            "primaryCaptureMs", "primaryNativeEntryMs", "primaryNativeReturnMs", "primaryTimingGeneration", "primaryStatusOrdinal")
        val CAMERA_KEYS = listOf("cameraSourceGeneration", "cameraDecisionOrdinal", "cameraOutputsAllowedObserved", "cameraDisplayCaptureMs", "cameraDisplaySamEpoch", "cameraDisplayCount", "lastEvaluatedEnvironmentOutputsActivityLifetime", "lastEvaluatedMountingOutputsActivityLifetime", "lastEvaluatedCameraOutputsActivityLifetime")
        val CONTROL_KEYS = listOf("testArmed", "testPrimaryMatches", "testSamMatches", "testRiskRequests", "testRiskDone", "testRiskError", "testRiskCancelled", "testPolicyLevelOrdinal", "testCurrentPairObserved", "testPairPrimaryNs", "testPairSamNs", "testPairDecisionOrdinal", "testSamEpoch", "testStartedMs", "testDurationMs")
    }
}

internal enum class SamControlResult { ARMED, RELEASE_OR_MODE, WRONG_EMULATOR, MISSING_ACK, INVALID_INPUT, NO_FOREGROUND_OWNER, GENERATION_RETIRED, OWNER_DECLINED, BEGIN_DECLINED, STOPPED, BUSY, FAILED }
internal data class SamDistanceInput(val targetClass: String, val x: Float, val y: Float, val width: Float,
    val height: Float, val controlledMeters: Float, val durationMs: Long) {
    fun valid() = targetClass.length in 1..80 && targetClass.all { it.isLetterOrDigit() || it in " _-" } &&
        listOf(x,y,width,height,controlledMeters).all { it.isFinite() } && controlledMeters > 0f &&
        x >= 0 && y >= 0 && width > 0 && height > 0 && x + width <= 1f && y + height <= 1f && durationMs in 1L..120_000L
}

/** Weak foreground registration only. No Activity, guard, frame, masks or exception payload retained.
 * UI captures primitives once; formatting and fixed-file IO remain on the bounded export worker. */
internal object SamRuntimeDiagnostics {
    interface Host {
        fun capture(): SamRuntimeCut
        fun begin(input: SamDistanceInput): SamControlResult
        fun stop()
    }
    data class Ticket internal constructor(internal val version: Long, internal val host: WeakReference<Host>)
    private var version = 0L
    private var live = WeakReference<Host>(null)
    private val counts = LongArray(SamControlResult.entries.size)
    private val speech = LongArray(kr.co.hanium.dreamup.walksafe.feedback.SpeechOutputOutcome.entries.size)
    @Synchronized fun observeSpeech(event: kr.co.hanium.dreamup.walksafe.feedback.SpeechOutputEvent) {
        if (event.kind != kr.co.hanium.dreamup.walksafe.feedback.SpeechOutputKind.RISK) return
        val i=event.outcome.ordinal; if(speech[i]<Long.MAX_VALUE) speech[i]++
    }
    @Synchronized fun speechSnapshot() = speech.copyOf()
    @Synchronized fun register(host: Host) { version++; live = WeakReference(host) }
    @Synchronized fun unregister(host: Host) { if (live.get() === host) { version++; live.clear() } }
    @Synchronized fun ticket() = Ticket(version, WeakReference(live.get()))
    @Synchronized private fun matches(t: Ticket) = version == t.version && live.get() === t.host.get() && t.host.get() != null
    @Synchronized fun note(result: SamControlResult): SamControlResult {
        val i=result.ordinal; if(counts[i]<Long.MAX_VALUE) counts[i]++; return result
    }
    @Synchronized fun controlSnapshot() = counts.copyOf()
    fun capture(t: Ticket): SamRuntimeCut {
        if (!matches(t)) return SamRuntimeCut(if(t.host.get()==null) SamCutStatus.ABSENT else SamCutStatus.VERSION_RACE)
        val result = t.host.get()?.capture() ?: return SamRuntimeCut(SamCutStatus.ABSENT)
        return if(matches(t)) result else SamRuntimeCut(SamCutStatus.VERSION_RACE)
    }
    fun export(postMain: (() -> Unit) -> Boolean): String {
        val t=ticket(); val future=CompletableFuture<SamRuntimeCut>()
        if (!postMain { if(!future.isDone) try { future.complete(capture(t)) } catch (_: Exception) { future.complete(SamRuntimeCut(SamCutStatus.FAILED)) } })
            return SamRuntimeCut(SamCutStatus.FAILED).text()
        val cut=try { future.get(1500,TimeUnit.MILLISECONDS) } catch (_: Exception) {
            future.cancel(false); SamRuntimeCut(SamCutStatus.MAIN_TIMEOUT)
        }
        return (if(cut.status == SamCutStatus.OK_BEST_EFFORT && !matches(t)) SamRuntimeCut(SamCutStatus.VERSION_RACE) else cut).text()
    }
    fun control(t: Ticket, debug: Boolean, noCheck: Boolean, exactPackage: Boolean, emulator: Boolean,
        ack: String?, input: SamDistanceInput?, stop: Boolean = false): SamControlResult {
        val denial = when {
            !debug || !noCheck || !exactPackage -> SamControlResult.RELEASE_OR_MODE
            !emulator -> SamControlResult.WRONG_EMULATOR
            ack != "TEST_ONLY_NOT_MEASURED" -> SamControlResult.MISSING_ACK
            !stop && input?.valid() != true -> SamControlResult.INVALID_INPUT
            t.host.get() == null -> SamControlResult.NO_FOREGROUND_OWNER
            !matches(t) -> SamControlResult.GENERATION_RETIRED
            else -> null
        }
        if(denial != null) return note(denial)
        val h=t.host.get() ?: return note(SamControlResult.NO_FOREGROUND_OWNER)
        return note(if(stop) { h.stop(); SamControlResult.STOPPED } else h.begin(requireNotNull(input)))
    }
}

internal enum class SamCameraDecision { UNOBSERVED, NO_SOURCE, SOURCE_RETIRED, PRIMARY_SELECTED, CURRENT_DENIED, CAMERA_DENIED, SUBMIT, DISPLAY_CALLBACK, FAILURE }
/** Activity-lifetime original CameraX facts. Does not read any guard at export time. */
internal class SamCameraFacts {
    private var decision=SamCameraDecision.UNOBSERVED
    private var cameraAllowed=-1L
    @Synchronized fun note(value: SamCameraDecision) { decision=value }
    @Synchronized fun cameraAllowed(value: Boolean) { cameraAllowed=if(value)1 else 0 }
    @Synchronized fun snapshot(generation: Long, displayedMs: Long, samEpoch: Long, count: Long,
        environment: Long, mounting: Long, camera: Long) =
        longArrayOf(generation,decision.ordinal.toLong(),cameraAllowed,displayedMs,samEpoch,count,environment,mounting,camera)
}
