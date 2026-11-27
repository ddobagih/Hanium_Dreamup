package kr.co.hanium.dreamup.walksafe.navigation

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kr.co.hanium.dreamup.walksafe.navigation.MeasuredInputGuidanceFixture.Companion.report
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real phone pipeline and Korean TTS with explicitly SIMULATED original GPS/heading inputs. */
@RunWith(AndroidJUnit4::class)
class MeasuredInputGuidanceDeviceTest {
    @Test(timeout = 90_000L)
    fun bufferedMotionDoesNotDelayRouteStartOrRepeatCalibrationRendering() = withFixture(exerciseMotion = true) { f ->
        f.installRouteDuringMotionBurst()
        val action = f.firstStartedSpeech()
        f.awaitCompleted(action)
        f.assertHealthyCompleted(action)
        report("CASE_PASS", "case=buffered_motion route_and_native_speech_completed=true")
    }

    @Test(timeout = 120_000L)
    fun briefGpsJumpBurstRecoversWithoutRenewingRejectedFixOrInterruptingNativeSpeech() = withFixture { f ->
        f.installRoute()
        val action = f.firstStartedSpeech()
        f.burstGps()
        f.awaitRecoveredGps()
        f.assertGpsBurstPreservedOriginalFix()
        f.awaitCompleted(action)
        f.assertHealthyCompleted(action)
        report("CASE_PASS", "case=brief_gps_jump native_action_completed_once=true rejected_original_time_preserved=true")
    }

    @Test(timeout = 120_000L)
    fun briefHeadingAccuracyFaultRecoversThroughCompassWithoutInterruptingNativeSpeech() = withFixture { f ->
        f.installRoute()
        val action = f.firstStartedSpeech()
        f.faultHeading()
        f.awaitRecoveredHeading()
        f.awaitCompleted(action)
        f.assertHealthyCompleted(action)
        report("CASE_PASS", "case=brief_heading_accuracy actual_compass_grace_observed=true native_action_completed_once=true")
    }

    @Test(timeout = 120_000L)
    fun shortSoftGpsJumpIsDownweightedThenRecoversWhileTheNativeInstructionCompletes() = withFixture { f ->
        f.installRoute()
        val action = f.firstStartedSpeech()
        f.burstGps(offsetM = 200.0)
        f.awaitRecoveredGps()
        f.awaitCompleted(action)
        f.assertHealthyCompleted(action)
        f.assertSoftBurstDownweightedAndRecovered(action)
        report("CASE_PASS", "case=short_soft_gps_jump actual_disposition=DOWNWEIGHTED native_action_completed_once=true")
    }

    @Test(timeout = 180_000L)
    fun offRouteStartPausesWithoutNavigationActionThenFreshGpsJoinsNormalGuidance() = withFixture(30.0) { f ->
        f.installRoute(approach = true)
        f.awaitUnverifiedJoin()
        f.approachRoute()
        val joinedOriginalMs = f.awaitJoined()
        val normal = f.firstStartedSpeech()
        f.awaitCompleted(normal)
        f.assertJoinedGuidanceCompleted(normal)
        report("CASE_PASS", "case=safe_initial_join new_gps_original_ms=$joinedOriginalMs pre_join_navigation_actions=0 normal_native_done=1")
    }

    private fun withFixture(
        northM: Double = 0.0,
        exerciseMotion: Boolean = false,
        body: (MeasuredInputGuidanceFixture) -> Unit,
    ) {
        assumeTrue("Explicit opt-in required because the actual phone plays Korean speech",
            InstrumentationRegistry.getArguments().getString("allowMeasuredInputGuidanceTest") == "true")
        MeasuredInputGuidanceFixture(northM, exerciseMotion).use { fixture -> fixture.start(); body(fixture) }
    }
}
