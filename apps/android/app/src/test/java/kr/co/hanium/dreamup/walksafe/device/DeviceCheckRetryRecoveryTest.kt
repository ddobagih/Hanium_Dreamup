package kr.co.hanium.dreamup.walksafe.device

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.UUID

/** Final compiled adapter + Android authority worker + core. Only disk/native process observation are fixtures. */
class DeviceCheckRetryRecoveryTest {
    @Test fun explicitRetryMustReobserveNativeAbsenceBeforeAllowingUserAction() = exerciseRetry()
    private fun exerciseRetry() {
        for (committed in listOf(false,true)) {
            val old = DeviceCheckAuthorityCoreTest.Fixture()
            val pair = old.pair()
            if (committed) {
                val frozen = requireNotNull(old.core.freezeSuccess(pair.attempt,1100,old.full,old.choice,pair.proof))
                assertTrue(old.core.commitSuccess(UUID.randomUUID().toString(),frozen) is DeviceCheckAuthorityOutcome.Committed)
            }
            var observation = DeviceCheckProcessObservation.UNKNOWN
            var observations = 0
            val core = DeviceCheckAuthorityCore(old.io, DeviceCheckProcessObserver { observations++; observation },
                { 1100 },{ 8 },true, requireSessionObservation=true)
            val authority = AndroidDeviceCheckAuthority(core,true,5000)
            val events=mutableListOf<DeviceCheckTraceEvent>()
            val saved = AuthorityPostLoginDeviceCheckSavedResults(authority,{old.binding},{null},{true},
                {a,s -> a=="actor" && s==3L},{false},{1100},trace=DeviceCheckTraceSink {events+=it})
            val result = PostLoginDeviceCheckResultBinding("actor","installation","maker","model","device",33,
                "fingerprint","app",1,"1","source","policy",null,null,"registry","sha",null,null,
                emptySet(),true,true,true,true)
            try {
                saved.bindSession("actor",3)
                val initial=saved.refresh(result).toCompletableFuture().get(2,TimeUnit.SECONDS)
                assertEquals(DeviceCheckAuthorityRead.Blocked("native_recovery_required"),initial)
                assertFalse(saved.startupVerificationPending())
                assertFalse(saved.mayBeginAttempt())
                val originalBytes=old.io.text
                val sampled=observations
                repeat(3) {
                    val retry=saved.prepareExplicitRetry(result).toCompletableFuture().get(2,TimeUnit.SECONDS)
                    assertEquals(initial,retry)
                    assertFalse(saved.mayBeginAttempt())
                }
                assertTrue(observations >= sampled)
                assertEquals(originalBytes,old.io.text)
                assertTrue(events.any {it.stage==DeviceCheckTraceStage.AUTHORITY_READ && it.outcome==DeviceCheckTraceOutcome.BLOCKED && it.reason==DeviceCheckTraceReason.NATIVE_RELEASE_PENDING})
                // External process actually becomes positively absent. The retry still never reaches the observer.
                observation=DeviceCheckProcessObservation.ABSENT
                val fresh=saved.prepareExplicitRetry(result).toCompletableFuture().get(2,TimeUnit.SECONDS)
                assertTrue("User retry must re-observe native absence, not return a permanent cached block", observations>sampled && fresh !is DeviceCheckAuthorityRead.Blocked)
                assertTrue(observations>sampled)
                if(committed) assertTrue(fresh is DeviceCheckAuthorityRead.Ready)
                else assertTrue(fresh is DeviceCheckAuthorityRead.NeedsCheck)
                assertTrue(saved.mayBeginAttempt())
                println("committed=$committed initial=native_recovery_required after_positive_absence_explicit_retry=${fresh.javaClass.simpleName}")
            } finally {authority.shutdownForTests()}
        }
    }
    @Test fun retryNeverPromotesLiveUnknownCancelledOrWrongBindingHistory() {
        for (kind in listOf("unknown", "live", "cancelled", "wrong_actor", "wrong_build")) {
            val old = DeviceCheckAuthorityCoreTest.Fixture()
            val pair = old.pair()
            if (kind == "cancelled") {
                assertTrue(old.core.reserveCancellation(pair.attempt))
                assertTrue(old.core.cancelAttempt(pair.attempt, UUID.randomUUID().toString(), "user_cancelled") is DeviceCheckAuthorityOutcome.Committed)
            } else {
                val frozen = requireNotNull(old.core.freezeSuccess(pair.attempt, 1100, old.full, old.choice, pair.proof))
                assertTrue(old.core.commitSuccess(UUID.randomUUID().toString(), frozen) is DeviceCheckAuthorityOutcome.Committed)
            }
            var observation = DeviceCheckProcessObservation.UNKNOWN
            var observations = 0
            var currentSession = true
            val core = DeviceCheckAuthorityCore(old.io, DeviceCheckProcessObserver { observations++; observation }, {1100}, {8}, true, requireSessionObservation = true)
            val authority = AndroidDeviceCheckAuthority(core, true, 5000)
            val binding = when (kind) {
                "wrong_actor" -> old.binding.copy(actorBindingHash = "f".repeat(64))
                "wrong_build" -> old.binding.copy(runtimeBuildId = "f".repeat(64))
                else -> old.binding
            }
            val saved = AuthorityPostLoginDeviceCheckSavedResults(authority, {binding}, {null}, {true}, {a,s -> currentSession && a == "actor" && s == 3L}, {false}, {1100})
            val result = PostLoginDeviceCheckResultBinding("actor","installation","maker","model","device",33,
                "fingerprint","app",1,"1","source","policy",null,null,"registry","sha",null,null, emptySet(),true,true,true,true)
            try {
                saved.bindSession("actor",3)
                assertTrue(saved.refresh(result).toCompletableFuture().get(2,TimeUnit.SECONDS) is DeviceCheckAuthorityRead.Blocked)
                val bytes = old.io.text
                val sampled = observations
                observation = when (kind) {
                    "unknown" -> DeviceCheckProcessObservation.UNKNOWN
                    "live" -> DeviceCheckProcessObservation.SAME_PROCESS
                    else -> DeviceCheckProcessObservation.ABSENT
                }
                val retry = saved.prepareExplicitRetry(result).toCompletableFuture().get(2,TimeUnit.SECONDS)
                assertTrue("Each explicit recovery rereads exactly through authority", observations > sampled)
                assertNull(saved.historical())
                assertNull(saved.restore(result))
                if (kind in listOf("unknown", "live")) {
                    assertEquals(DeviceCheckAuthorityRead.Blocked("native_recovery_required"), retry)
                    assertFalse(saved.mayBeginAttempt())
                    assertEquals(bytes, old.io.text)
                } else assertTrue("No cancelled or foreign completion is revived", retry is DeviceCheckAuthorityRead.NeedsCheck)
                currentSession = false
                val beforeStale = observations
                assertEquals(DeviceCheckAuthorityRead.Blocked("stale_session"), saved.prepareExplicitRetry(result).toCompletableFuture().get(2,TimeUnit.SECONDS))
                assertEquals(beforeStale, observations)
                assertFalse(saved.mayBeginAttempt())
            } finally { authority.shutdownForTests() }
        }
    }

    @Test fun authorityBlockNoticesAreBoundedAndDoNotClaimReleaseOrPass() {
        val presenter = kr.co.hanium.dreamup.walksafe.ui.DeviceCheckPresenter
        assertNull(presenter.authorityBlockMessage(DeviceCheckTraceReason.NONE))
        assertTrue(requireNotNull(presenter.authorityBlockMessage(DeviceCheckTraceReason.NATIVE_RELEASE_PENDING)).contains("아직 확인하지 못했습니다"))
        assertTrue(requireNotNull(presenter.authorityBlockMessage(DeviceCheckTraceReason.STORAGE_UNCERTAIN)).contains("저장 완료"))
        assertTrue(requireNotNull(presenter.authorityBlockMessage(DeviceCheckTraceReason.READ_FAILED)).contains("읽지 못했습니다"))
        assertTrue(requireNotNull(presenter.authorityBlockMessage(DeviceCheckTraceReason.SCHEMA_BLOCKED)).contains("유효성"))
    }

    @Test fun realPreviewPolicyUsesPrimaryStartScreenNotChecklistAtNotRun() {
        val preview=kr.co.hanium.dreamup.walksafe.ui.NativePreviewPresentationPolicy.project(
            kr.co.hanium.dreamup.walksafe.ui.NativePreviewPresentationPolicy.Input(
                homeAvailable=false,homeVisible=false,settingsVisible=false,forceSettings=false,
                stage=kr.co.hanium.dreamup.walksafe.session.FirstRunOnboardingStage.DEVICE_CHECK,
                accountPanelVisible=false,training=false,deviceState=PostLoginDeviceCheckState.NOT_RUN,
                page=kr.co.hanium.dreamup.walksafe.ui.workflow.NativeWorkflowController.NativeUiPage.HOME,
                pendingPage=null,runtimeActive=false,devicePassesFeatureGate=false,prewalkPending=false,developmentBypass=false))
        assertTrue(preview.deviceScreen)
        assertFalse(preview.deviceDetails)
        assertFalse(preview.checking)
        println("real_preview deviceScreen=true deviceDetails=false checking=false")
    }
    @Test fun invalidAndStillUnknownRemainClosed() {
        val old=DeviceCheckAuthorityCoreTest.Fixture();old.pair()
        val unknown=old.restart(DeviceCheckProcessObservation.UNKNOWN)
        assertEquals(DeviceCheckAuthorityRead.Blocked("native_recovery_required"),unknown.read(old.binding))
        assertEquals(DeviceCheckAuthorityRead.Blocked("native_recovery_required"),unknown.read(old.binding))
        val bad=DeviceCheckAuthorityCore(object:DeviceCheckAuthorityPersistence {
            override fun read()="invalid"
            override fun publish(canonicalState:String)=error("must not write")
        },DeviceCheckProcessObserver {DeviceCheckProcessObservation.ABSENT},{1100},{8},true)
        assertTrue(bad.admit(old.binding))
        assertTrue(bad.read(old.binding) is DeviceCheckAuthorityRead.Blocked)
    }
}
