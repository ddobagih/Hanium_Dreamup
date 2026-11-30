package kr.co.hanium.dreamup.walksafe.navigation.session

import kr.co.hanium.dreamup.walksafe.navigation.*
import kr.co.hanium.dreamup.walksafe.navigation.positioning.*
import kr.co.hanium.dreamup.walksafe.session.*
import org.junit.Assert.*
import org.junit.Test

/** Real Navigator and controller; SDK admission, UI scheduling and speech terminals are explicit ports. */
class RouteGuidanceControllerTest {
    @Test fun checkedEightMeterTurnStartsAcrossCompassInvalidationButNotRouteReplacement() {
        val f = GuidanceFixture(vicinityEnabled = true)
        f.installTurn()
        f.controller.updateRouteGuidance(f.fix)
        val speech = f.sent.single()
        assertTrue(speech.mappedTurn)
        assertEquals("안내 지점 부근입니다. 경로 기준으로 3시 방향으로 꺾으세요.", speech.message)
        assertTrue(speech.current())

        f.now += 100L
        f.revision++
        f.invalidation = true
        f.heading = RouteCompassHeadingResult(null, RouteCompassHeadingReason.HEADING_ACCURACY)
        f.validatingStarted = true
        assertTrue("The actual START must not need the compass's prior owner or observation", speech.current())
        f.install()
        assertFalse("A fresh route install always revokes the previous turn", speech.current())
    }

    @Test fun rightCrosswalkReferenceStartsAndFinishesWithoutUsingTheBodyHeading() {
        val f = GuidanceFixture(vicinityEnabled = true, recordDiagnostics = true)
        f.installTurn(turnType = 213)
        f.controller.updateRouteGuidance(f.fix)
        val cue = f.sent.single()
        assertFalse("A crossing reference uses ordinary NAV, not protected turn speech", cue.mappedTurn)
        assertEquals("경로 기준 3시 방향에 횡단보도가 있습니다. 주변을 확인하세요.", cue.message)
        val decision = f.recorded.single { it.first == "route_turn_decision" }.second
        assertEquals("crosswalk_approach_selected", decision["reason"])

        f.now += 200L
        f.revision++
        f.invalidation = true
        f.heading = RouteCompassHeadingResult(null, RouteCompassHeadingReason.HEADING_ACCURACY)
        f.validatingStarted = true
        assertTrue(cue.current())
        f.validatingStarted = false
        f.now += 800L
        cue.done()
        val terminal = f.recorded.single { it.first == "route_speech" && it.second["stage"] == "DONE" }.second
        assertEquals(decision["cue_id"], terminal["cue_id"])
    }

    @Test fun crossingNativeStartStillRejectsInterruptedPositionOrReplacedPositionOwner() {
        for (invalidate in listOf<(GuidanceFixture) -> Unit>(
                { it.nav.onPositioningEvidenceInterrupted() },
                { it.positioningGeneration++ },
            )) {
            val f = GuidanceFixture(vicinityEnabled = true)
            f.installTurn(turnType = 213)
            f.controller.updateRouteGuidance(f.fix)
            val crossing = f.sent.single()
            assertTrue(crossing.current())
            invalidate(f)
            f.validatingStarted = true
            assertFalse(crossing.current())
        }
    }

    @Test fun verifiedManeuverOrCrossingDoesNotWaitForUnsubmittedInstalledSummary() {
        for (turnType in listOf(13, 14, 213)) {
            val f = GuidanceFixture(vicinityEnabled = true)
            f.installTurn(turnType = turnType)
            f.installedStart.install("Installed route summary.") { true }
            f.controller.updateRouteGuidance(f.fix)
            assertTrue(f.installedSent.isEmpty())
            val urgent = f.sent.single()
            assertTrue(urgent.current())
            assertEquals(turnType == 13, urgent.mappedTurn)
            f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
            assertTrue(f.installedSent.isEmpty())
            urgent.done()
            f.runNextSpeechCallback()
            assertTrue("A preempted introduction must not replay out of band", f.installedSent.isEmpty())
        }
    }

    @Test fun verifiedApproachWaitsForTheSubmittedSummaryBeforeSpeaking() {
        for (turnType in listOf(13, 213)) {
            val f = GuidanceFixture(vicinityEnabled = true)
            f.installTurn(turnType = turnType)
            f.installedStart.install("Installed route summary.") { true }
            assertTrue(f.controller.holdRouteInstructionsForStartAnnouncement(locationReady = { true }))
            val summary = f.installedSent.single()
            assertTrue(summary.current())

            val update = f.nav.update(f.fix, f.now, requestInFlight = false, facingObservation = f.heading.observation)
            f.controller.tryDispatchRouteInstruction(update, f.epoch)
            assertTrue(summary.current())
            assertEquals(0, f.retiredInstalledStarts)
            assertTrue(f.sent.isEmpty())
            summary.done()
            f.runNextSpeechCallback()
            assertTrue(f.sent.single().current())
            assertEquals(listOf("ROUTE_START_SPEECH_REQUESTED", "ROUTE_START_SPEECH_TERMINAL"), f.startStages)
        }
    }

    @Test fun completedIntroductionDoesNotAddIdleSpeechAfterTheFirstDirection() {
        val f = GuidanceFixture(vicinityEnabled = true)
        f.installTurn()
        val summary = routeStartAnnouncementKo("편의점")
        f.installedStart.install(summary) { true }
        assertTrue(f.controller.holdRouteInstructionsForStartAnnouncement(locationReady = { true }))
        f.installedSent.single().also { assertEquals(summary, it.message); it.done() }
        f.controller.updateRouteGuidance(f.fix)
        f.sent.single().done()
        f.runNextSpeechCallback()
        assertEquals(listOf(summary), f.installedSent.map { it.message })
    }

    @Test fun nonImminentGuidanceStillWaitsForInstalledSummaryTerminal() {
        val f = GuidanceFixture(vicinityEnabled = true)
        f.install()
        f.installedStart.install("Installed route summary") { true }
        f.controller.updateRouteGuidance(f.fix)
        val summary = f.installedSent.single()
        assertTrue(summary.current())
        assertTrue(f.sent.isEmpty())
        summary.done()
        f.pending.single().second.run()
        assertTrue(f.sent.single().current())
        assertEquals(0, f.retiredInstalledStarts)
    }

    @Test fun selectedTurnKeepsOneDiagnosticIdFromSelectionThroughDone() {
        val f = GuidanceFixture(vicinityEnabled = true, recordDiagnostics = true)
        f.installTurn()
        f.controller.updateRouteGuidance(f.fix)
        val turn = f.sent.single()
        val selection = f.recorded.single { it.first == "route_turn_decision" }.second
        assertEquals("turn_selected", selection["reason"])
        assertNotNull(selection["cue_id"])
        assertFalse(selection.containsValue(turn.message))

        f.now += 100L
        f.validatingStarted = true
        assertTrue(turn.current())
        f.validatingStarted = false
        f.now += 400L
        turn.done()
        val lifecycle = f.recorded.filter { it.first == "route_speech" }.map { it.second }
        assertEquals(listOf("GENERATED", "SUBMITTED", "STARTED", "DONE"), lifecycle.map { it["stage"] })
        assertEquals(setOf(selection["cue_id"]), lifecycle.map { it["cue_id"] }.toSet())
        assertFalse(lifecycle.any { it.containsValue(turn.message) })
    }

    @Test fun mappedTurnPrecedesSummaryAndDoesNotCarryPendingRecovery() {
        val f = GuidanceFixture(vicinityEnabled = true)
        f.installTurn(announceStartSummary = true)
        var recoveryDelivered = false
        f.controller.updateRouteRecoverySpeech(emitAnnouncements = true) {
            RouteGuidanceController.RouteRecoverySpeech({ true }, { recoveryDelivered = true })
        }
        f.controller.updateRouteGuidance(f.fix)
        val turn = f.sent.single()
        assertTrue(turn.mappedTurn)
        assertEquals("안내 지점 부근입니다. 경로 기준으로 3시 방향으로 꺾으세요.", turn.message)
        assertTrue(turn.current())
        turn.done()

        assertFalse(recoveryDelivered)
        assertEquals(2, f.sent.size)
        val information = f.sent.last()
        assertFalse(information.mappedTurn)
        assertEquals("전체 경로는 약 200m입니다.", information.message)
    }

    @Test fun gpsRecoveryAfterCrossingOrTurnDoesNotReplayItAndRequiresNoticeCompletion() {
        for (turnType in listOf(13, 213)) {
            val f = GuidanceFixture(vicinityEnabled = true).apply { captureStatus = true }
            f.installTurn(turnType = turnType)
            f.controller.updateRouteGuidance(f.fix)
            val cue = f.sent.single()
            f.validatingStarted = true
            assertTrue(cue.current())
            f.validatingStarted = false
            cue.done()

            var recoveryDelivered = 0
            f.controller.restrictGpsNavigation()
            f.controller.resumeGpsNavigation {}
            f.controller.updateRouteRecoverySpeech(emitAnnouncements = true) {
                RouteGuidanceController.RouteRecoverySpeech({ true }, { recoveryDelivered++ })
            }
            f.now += 250L
            f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
            assertEquals(listOf(cue), f.sent)
            val failedNotice = f.statusSent.single()
            assertEquals("위치가 다시 확인되어 방향 안내를 이어갑니다.", failedNotice.message)
            assertTrue(failedNotice.current())
            assertEquals(0, recoveryDelivered)
            failedNotice.failed()
            failedNotice.done()
            assertEquals(0, recoveryDelivered)
            assertTrue(f.controller.resumePending)

            f.now += f.nav.instructionRetryIntervalMs
            f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
            val recovery = f.statusSent.last()
            assertNotSame(failedNotice, recovery)
            assertTrue(recovery.current())
            recovery.done()
            recovery.done()
            assertFalse(f.controller.resumePending)

            repeat(3) {
                f.now += 250L
                f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
            }
            assertEquals(1, recoveryDelivered)
            assertEquals(listOf(cue), f.sent)
            assertEquals(2, f.statusSent.size)
        }
    }

    @Test fun normalFacingCueStillNeedsItsCurrentCompassOwnerAtStart() {
        for (invalidationPending in listOf(false, true)) {
            val f = GuidanceFixture()
            f.install()
            f.controller.updateRouteGuidance(f.fix)
            val speech = f.sent.single()
            assertFalse(speech.mappedTurn)
            assertTrue(speech.message.contains("약 12시 방향"))
            assertTrue(speech.current())
            if (invalidationPending) f.invalidation = true else f.revision++
            f.validatingStarted = true
            assertFalse(speech.current())
        }
    }

    @Test fun nonDirectionalFallbackSurvivesCompassInvalidationButNotPositionOwnerChange() {
        val f = GuidanceFixture().apply { captureStatus = true }
        f.install()
        f.heading = RouteCompassHeadingResult(null, RouteCompassHeadingReason.STALE)
        f.controller.updateRouteGuidance(f.fix)
        assertTrue(f.sent.isEmpty())
        f.now += 1_500L
        f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
        f.statusSent.single().done()
        f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
        val explanation = f.sent.single()
        assertTrue(explanation.message.contains("방향이 확인되면"))
        assertFalse(explanation.message.contains("가세요"))
        f.revision++
        f.invalidation = true
        assertFalse(f.nav.invalidateDirectionClaim(preserveMappedTurn = true))
        f.validatingStarted = true
        assertTrue("A compass-only fault cannot revoke an otherwise valid non-facing explanation", explanation.current())
        f.positioningGeneration++
        assertFalse(explanation.current())
    }

    @Test fun fieldGateLogsAreBoundedAndContainOnlyNavigationEvidenceCodes() {
        val f = GuidanceFixture(vicinityEnabled = true, fieldDiagnostics = true)
        f.install(KAKAO_WALKING_PROVIDER)
        f.heading = RouteCompassHeadingResult(null, RouteCompassHeadingReason.REAR_AXIS_VERTICAL)
        f.controller.updateRouteGuidance(f.fix)
        val log = f.logs.single()
        assertEquals("WalkSafeNavigation", log.first)
        assertTrue("trigger=fix" in log.second)
        assertTrue("mode=guidance_facing_recheck_wait" in log.second)
        assertTrue("match=MATCHED" in log.second)
        assertTrue("branch_samples=0" in log.second)
        assertTrue("direction_gate=no_observation" in log.second)
        assertTrue("turn_gate=guide_not_a_turn" in log.second)
        assertTrue("compass_result=REAR_AXIS_VERTICAL" in log.second)
        assertFalse(log.second.contains("127."))
        assertFalse(log.second.contains("guidance-private"))
        assertFalse(log.second.contains("안내"))
        f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
        f.now += 100L
        f.controller.retryCurrentNavigationSpeechAfterReady(f.now)
        assertEquals(listOf("fix", "retry"), f.logs.map { it.second.substringAfter("trigger=").substringBefore(' ') })
        assertTrue(f.recorded.isEmpty())
    }

    @Test fun arrivalAcceptanceWaitsForOneTerminalAndRetiresItsTimeout() {
        for (failure in listOf(false, true)) {
            val f = GuidanceFixture(); f.captureStatus = true
            var finishes = 0
            val owner = object : RouteGuidanceController.ArrivalCompletion {
                override fun isCurrent() = true
                override fun finish() { finishes++ }
            }
            f.controller.completeArrivalAfterSpeech(owner)
            assertEquals(0, finishes)
            val spoken = f.statusSent.single()
            assertEquals("도착했습니다. 안내를 종료합니다", spoken.message)
            assertEquals(RouteGuidanceController.ARRIVAL_COMPLETION_TIMEOUT_MS + f.now, f.pending.single().first)
            if (failure) spoken.failed() else spoken.done()
            spoken.done(); spoken.failed()
            assertEquals(1, finishes)
            assertTrue(f.pending.isEmpty())
        }
    }

    @Test fun arrivalRejectionAndTimeoutEachFinishOnceWithoutASecondUtterance() {
        val rejected = GuidanceFixture(); var rejectedFinishes = 0
        rejected.controller.completeArrivalAfterSpeech(object : RouteGuidanceController.ArrivalCompletion {
            override fun isCurrent() = true
            override fun finish() { rejectedFinishes++ }
        }, { _, _, _, _ -> false })
        assertEquals(1, rejectedFinishes)
        assertTrue(rejected.pending.isEmpty())

        val f = GuidanceFixture(); f.captureStatus = true; var timedOut = 0
        f.controller.completeArrivalAfterSpeech(object : RouteGuidanceController.ArrivalCompletion {
            override fun isCurrent() = true
            override fun finish() { timedOut++ }
        })
        val old = f.statusSent.single()
        f.pending.single().second.run()
        old.done(); old.failed()
        assertEquals(1, timedOut)
        assertEquals(listOf(1L), f.failedCommands)
        assertEquals(1, f.statusSent.size)
    }

    @Test fun backgroundRetiresArrivalBeforeEpochChangesWithoutCancellingNewerSpeech() {
        val f = GuidanceFixture(); f.captureStatus = true
        f.lifecycle.handle(WalkSessionEvent.RecheckRequested)
        val paused = f.lifecycle.snapshot().epoch
        var finishes = 0
        f.controller.completeArrivalAfterSpeech(object : RouteGuidanceController.ArrivalCompletion {
            override fun isCurrent() = f.lifecycle.snapshot().let { it.epoch == paused && it.state == WalkSessionState.PAUSED }
            override fun finish() { finishes++; f.lifecycle.handle(WalkSessionEvent.EndRequested) }
        })
        val old = f.statusSent.single()
        f.commandGeneration++ // An onRetired callback may still be queued behind this replacement.
        f.controller.retireArrivalForExit()
        f.lifecycle.handle(WalkSessionEvent.EnteredBackground)
        old.failed(); old.done(); f.controller.retireArrivalForExit()
        assertEquals(1, finishes)
        assertEquals(WalkSessionState.ENDED, f.lifecycle.snapshot().state)
        assertTrue("A newer response cannot be cancelled", f.failedCommands.isEmpty())
        assertTrue(f.pending.isEmpty())
    }

    @Test fun staleArrivalTerminalCannotEndOrCancelTheReplacementOwner() {
        val f = GuidanceFixture(); f.captureStatus = true
        var current = true; var oldFinishes = 0; var newFinishes = 0
        f.controller.completeArrivalAfterSpeech(object : RouteGuidanceController.ArrivalCompletion {
            override fun isCurrent() = current
            override fun finish() { oldFinishes++ }
        })
        val old = f.statusSent.single(); val oldTimeout = f.pending.single().second
        current = false; f.commandGeneration++
        f.controller.completeArrivalAfterSpeech(object : RouteGuidanceController.ArrivalCompletion {
            override fun isCurrent() = true
            override fun finish() { newFinishes++ }
        })
        oldTimeout.run(); old.done(); old.failed()
        assertEquals(0, oldFinishes); assertEquals(0, newFinishes)
        assertTrue(f.failedCommands.isEmpty())
        f.statusSent.last().done()
        assertEquals(1, newFinishes)
    }

    @Test fun constructionDoesNotReadScopeOrStartSpeech() {
        val f = GuidanceFixture()
        assertEquals(0, f.scopeReads)
        assertTrue(f.sent.isEmpty())
        assertTrue(f.pending.isEmpty())
    }

    @Test fun actualCueIsReservedAndOnlyActualDoneAcknowledgesItsSpeech() {
        val f = GuidanceFixture()
        f.install()
        f.controller.updateRouteGuidance(f.fix)
        val speech = f.sent.single()
        assertTrue(speech.message, speech.message.contains("약 12시 방향"))
        assertTrue(speech.current())
        assertTrue(f.lastResults.isEmpty())
        assertEquals("guidance_in_flight", f.nav.retryGuidance(f.now, f.heading.observation)?.reason)
        f.now += 100L
        f.heading = f.heading.copy(observation = f.heading.observation!!.copy(observedAtElapsedRealtimeMs = f.now))
        speech.done()
        assertEquals(listOf(speech.message), f.lastResults)
        assertEquals(1, f.pending.size)
        assertEquals("guidance_rate_limited", f.nav.retryGuidance(f.now, f.heading.observation)?.reason)
    }

    @Test fun queuedDistanceIsRecheckedAtStartEvenDuringTheOriginalFacingLease() {
        for (delay in listOf(100L, 600L)) {
            val f = GuidanceFixture(); f.install(); f.controller.updateRouteGuidance(f.fix)
            val old = f.sent.single()
            f.now += delay
            f.heading = f.heading.copy(observation = f.heading.observation!!.copy(observedAtElapsedRealtimeMs = f.now))
            val advanced = f.fix.copy(longitude = f.fix.longitude + 8.0 / 88_804.0, elapsedRealtimeMs = f.now)
            f.nav.update(advanced, f.now, false, facingObservation = f.heading.observation)
            f.validatingStarted = true
            assertFalse("Stale queued distance at delay=$delay", old.current())
            f.validatingStarted = false
            old.failed()
            assertTrue(f.lastResults.isEmpty())
        }
    }

    @Test fun ordinaryProgressAfterActualStartDoesNotLoseDone() {
        val f = GuidanceFixture(); f.install(); f.controller.updateRouteGuidance(f.fix)
        val speech = f.sent.single()
        f.validatingStarted = true
        assertTrue(speech.current())
        f.validatingStarted = false
        f.now += 100L
        val advanced = f.fix.copy(longitude = f.fix.longitude + 8.0 / 88_804.0, elapsedRealtimeMs = f.now)
        f.nav.update(advanced, f.now, false, facingObservation = f.heading.observation)
        assertTrue(speech.current())
        speech.done()
        assertEquals(listOf(speech.message), f.lastResults)
    }

    @Test fun delayedRetryCannotCrossRequestOrFeedbackOwnership() {
        for (change in listOf<(GuidanceFixture) -> Unit>({ it.requestGeneration++ }, { it.feedbackCurrent = false })) {
            val f = GuidanceFixture(); f.install()
            f.controller.scheduleNavigationSpeechRetry()
            val retry = f.pending.single().second
            change(f); f.now += 250L; retry.run()
            assertTrue(f.sent.isEmpty())
            assertNull(f.nav.currentAcceptedRouteMatchFor(f.now))
        }
    }

    @Test fun nativeStartAndDoneCannotUseAReplacementPositioningCollection() {
        val f=GuidanceFixture();f.install();f.controller.updateRouteGuidance(f.fix)
        val old=f.sent.single();assertTrue(old.current())
        f.positioningGeneration++ // A new collection is valid, but it does not own this packet.
        assertTrue(f.controller.isRouteSpeechCurrent(f.epoch,f.requestGeneration,1))
        assertFalse("Old START must recheck its captured positioning owner",old.current())
        old.done()
        assertTrue("Old DONE must not acknowledge a cue for a replacement owner",f.lastResults.isEmpty())
    }

    @Test fun noCurrentPositioningCollectionCannotDispatchANavigationCue() {
        val f=GuidanceFixture();f.install();f.positioningAvailable=false
        f.controller.updateRouteGuidance(f.fix)
        assertTrue(f.sent.isEmpty())
        assertFalse(f.controller.isRouteSpeechCurrent(f.epoch,f.requestGeneration,1))
    }

    @Test fun confidenceQueueAcceptanceDoesNotMarkTheAnnouncementDelivered() {
        val f = GuidanceFixture(); var delivered = 0; var terminal: (() -> Unit)? = null; var current = true
        assertTrue(f.controller.submitPositionConfidenceAnnouncement("위치 안내", { current },
            { _, validator, done -> assertTrue(validator()); terminal = done; true }) { delivered++ })
        assertEquals(0, delivered)
        terminal!!.invoke(); terminal!!.invoke(); assertEquals(1, delivered)
        f.controller.submitPositionConfidenceAnnouncement("새 소유자", { current },
            { _, _, done -> terminal = done; true }) { delivered++ }
        current = false; terminal!!.invoke(); assertEquals(1, delivered)
    }

    @Test fun providerFailurePauseStillBlocksActualRetryWithoutRefreshingPosition() {
        val f = GuidanceFixture(); f.install(); f.nav.update(f.fix, f.now, false, facingObservation = f.heading.observation)
        f.run.pauseDirection("tmap_unavailable")
        f.controller.retryAdmittedNavigationSpeech(f.now, f.epoch, f.heading) { _, _, _ -> fail("paused route dispatched") }
        assertNotNull(f.nav.currentAcceptedRouteMatchFor(f.fix.elapsedRealtimeMs))
        assertEquals("tmap_unavailable", f.run.directionPauseReason)
    }
}

internal class GuidanceFixture(
    suppliedLifecycle: WalkSessionLifecycle? = null,
    suppliedRun: NavigationRunState? = null,
    vicinityEnabled: Boolean = false,
    recordDiagnostics: Boolean = false,
    fieldDiagnostics: Boolean = false,
) {
    var now = 1_000L
    var scopeReads = 0
    var requestGeneration = 1
    var feedbackCurrent = true
    var feedbackGeneration = 1
    var navigationAllowedReader: () -> Boolean = { true }
    var revision = 0L
    var invalidation = false
    var validatingStarted = false
    var commandGeneration = 0L
    val failedCommands = mutableListOf<Long>()
    var heading = RouteCompassHeadingResult(RouteFacingObservation(90.0, 3.0, now), RouteCompassHeadingReason.VALID)
    var compassPeer: RouteGuidanceController.CompassReader? = null
    val lifecycle = suppliedLifecycle ?: WalkSessionLifecycle({ "guidance-private" }, { now }, { now }).apply {
        handle(WalkSessionEvent.EnteredForeground)
        val collector = WalkSessionReadinessCollector(snapshot().epoch,
            WalkSessionReadinessPlan(WalkSessionAction.START_WALK, WalkSessionMode.FULL))
        collector.plan.requiredRequirements.forEach { collector.record(WalkSessionReadinessObservation(
            snapshot().epoch, it, WalkSessionReadinessStatus.READY)) }
        handle(WalkSessionEvent.InitialCheckCompleted(collector.build(now)))
        handle(WalkSessionEvent.StartRequested(requireNotNull(snapshot().confirmationToken)))
    }
    val epoch get() = lifecycle.snapshot().epoch
    val nav = suppliedRun?.navigator ?: RouteNavigator(RouteNavigatorConfig(routeGuideVicinityEnabled = vicinityEnabled),
        nowElapsedRealtimeMs = { now })
    val run = suppliedRun ?: NavigationRunState(nav)
    val fix = point(50.0).let { TrustedLocation(it.latitude, it.longitude, 2f, now) }
    val pending = mutableListOf<Pair<Long, Runnable>>()
    val sent = mutableListOf<Submission>()
    val statusSent = mutableListOf<Submission>()
    val installedStart = InstalledRouteStartSpeechCoordinator()
    val installedSent = mutableListOf<Submission>()
    val startStages = mutableListOf<String>()
    var retiredInstalledStarts = 0
        private set
    private var activeInstalledStart: Submission? = null
    var confidenceLease: RouteGuidanceController.ConfidenceLease? = null
    var externalSpeechBusy = false
    var captureStatus = false
    var beginArrival: (RouteNavigatorDecisionToken) -> RouteGuidanceController.ArrivalCompletion? = { null }
    var positioningGeneration = 0
    var positioningAvailable = true
    var steps = 0
    var unavailableMessage: () -> String = { "위치 정보를 받지 못했습니다." }
    val lastResults = mutableListOf<String>()
    val events = mutableListOf<String>()
    val recorded = mutableListOf<Pair<String, Map<String, Any?>>>()
    val logs = mutableListOf<Pair<String, String>>()
    val diagnostics = object : RouteGuidanceController.Diagnostics {
        override val debug = false
        override val recording = recordDiagnostics
        override val guidanceFieldLogEnabled = fieldDiagnostics
        override fun log(tag: String, message: String) { logs += tag to message }
        override fun record(event: String, values: Map<String, Any?>) {
            recorded += event to values
        }
        override fun confidenceLine(snapshot: PositioningSnapshot) = ""
    }
    data class Submission(
        val message: String,
        val current: () -> Boolean,
        val done: () -> Unit,
        val failed: () -> Unit,
        val mappedTurn: Boolean = false,
    )

    fun runNextSpeechCallback() {
        val (at, task) = pending.removeAt(0)
        now = maxOf(now, at)
        task.run()
    }
    val controller = RouteGuidanceController(run,
        object : RouteGuidanceController.ScopeReader {
            override val lifecycle get() = this@GuidanceFixture.lifecycle.also { scopeReads++ }
            override val foreground get() = true.also { scopeReads++ }
            override val runtimeActive get() = lifecycle.currentRuntimeEpochOrNull() != null
            override val navigationAllowed get() = navigationAllowedReader().also { scopeReads++ }
            override val requestPending get() = false.also { scopeReads++ }
            override val requestGeneration get() = this@GuidanceFixture.requestGeneration
            override val feedbackGeneration get() = this@GuidanceFixture.feedbackGeneration
            override val developmentBypass get() = false
            override fun feedbackCurrent(generation: Int) = feedbackCurrent && generation == feedbackGeneration
        }, object : RouteGuidanceController.PositionReader {
            override val latestTrusted get() = fix
            override val latestRaw get() = fix
            override val covariance: Pair<TrustedLocation, EnuPositionCovariance>? get() = null
            override val course: HeadingObservation? get() = null
            override val speed: WalkingSpeedObservation? get() = null
            override val stepCount get() = steps
            override val stepLengthM = .7f
            override fun currentLocation() = fix
            override fun confidenceLeaseOrNull(token: Long): RouteGuidanceController.ConfidenceLease? = confidenceLease
        }, object : RouteGuidanceController.CompassReader {
            override val revision get() = compassPeer?.revision ?: this@GuidanceFixture.revision
            override val invalidationPending get() = compassPeer?.invalidationPending ?: invalidation
            override fun heading(nowMs: Long) = compassPeer?.heading(nowMs) ?: heading
            override fun facing(nowMs: Long) = heading(nowMs)?.observation
        }, object : RouteGuidanceController.SpeechPort {
            override val commandGeneration get() = this@GuidanceFixture.commandGeneration
            override val commandPending get() = activeInstalledStart != null
            override val validatingStarted get() = this@GuidanceFixture.validatingStarted
            override val statusText: String? = null
            override fun busy() = externalSpeechBusy || activeInstalledStart != null
            override fun outputBusy() = externalSpeechBusy || activeInstalledStart != null
            override fun inputActive() = false
            override fun canSpeakNavigation(nowMs: Long) = true
            override fun cancelNavigation() { events += "cancel" }
            override fun cancelCommand() = Unit
            override fun failCommand(generation: Long) { failedCommands += generation }
            override fun submitNavigation(message: String, isInstructionStillCurrent: () -> Boolean,
                onCompleted: () -> Unit, onFailed: () -> Unit): Boolean {
                sent += Submission(message, isInstructionStillCurrent, onCompleted, onFailed); return true
            }
            override fun submitMappedTurn(message: String, isInstructionStillCurrent: () -> Boolean,
                onCompleted: () -> Unit, onFailed: () -> Unit): Boolean {
                sent += Submission(message, isInstructionStillCurrent, onCompleted, onFailed, mappedTurn = true)
                return true
            }
            override fun submitStatus(message: String, current: () -> Boolean, completed: () -> Unit,
                failed: (() -> Unit)?): Boolean {
                check(captureStatus) { "Unexpected status speech" }
                this@GuidanceFixture.commandGeneration++ // Direct status registers a response; deferral does not.
                statusSent += Submission(message, current, completed, { failed?.invoke() })
                return true
            }
            override fun submitInstalledStart(message: String, current: () -> Boolean, terminal: () -> Unit): Boolean {
                lateinit var submission: Submission
                val ownedTerminal = terminal as InstalledRouteStartSpeechCoordinator.SpeechTerminal
                fun finish(completed: Boolean) {
                    if (activeInstalledStart === submission) activeInstalledStart = null
                    if (completed) ownedTerminal.completed() else terminal()
                }
                submission = Submission(message, current, { finish(true) }, { finish(false) })
                installedSent += submission
                activeInstalledStart = submission
                ownedTerminal.bindRetirement {
                    retiredInstalledStarts++
                    submission.failed()
                }
                return true
            }
        }, object : RouteGuidanceController.Effects {
            override fun beginArrival(token: RouteNavigatorDecisionToken) = this@GuidanceFixture.beginArrival(token)
            override fun navigationStatus(text: String) = Unit
            override fun interaction(message: String) = Unit
            override fun pauseDirection(reason: String, message: String) { run.pauseDirection(reason) }
            override fun decisionActions(decision: RouteNavigatorUserDecision?) = Unit
            override fun progressBeep(nowMs: Long, offRoute: Boolean, arrived: Boolean) = Unit
            override fun pausedHaptic() = Unit
            override fun deviationHaptic() = Unit
            override fun preparationStage(stage: String) { startStages += stage }
            override fun clearWaitingFailure(current: () -> Boolean) = Unit
            override fun showLastResult(message: String) { lastResults += message }
            override fun unavailableLocationMessage() = unavailableMessage()
        }, diagnostics, installedStart, object : RouteCallbackScheduler {
            override fun post(task: Runnable) { pending += now to task }
            override fun postDelayed(task: Runnable, delayMs: Long) { pending += now + delayMs to task }
            override fun remove(task: Runnable) { pending.removeAll { it.second === task } }
        }, { now }, { true }, { it() }, {
            val capturedGeneration=positioningGeneration
            val current:()->Boolean={positioningAvailable&&positioningGeneration==capturedGeneration}
            current.takeIf{positioningAvailable}
        })
    fun install(provider: String = TMAP_WALKING_PROVIDER) {
        nav.setRoute(WalkingRoute("TEST", WalkingRouteSummary(200, 200), listOf(point(0.0), point(200.0)),
            listOf(WalkingRouteGuidePoint(0, point(100.0), null, 100, 100, turnType = 11)), provider = provider))
        run.markRequestActive(); run.selectDestination(point(200.0))
    }
    fun installTurn(announceStartSummary: Boolean = false, turnType: Int = 13) {
        install()
        nav.setRoute(WalkingRoute("TEST", WalkingRouteSummary(200, 200), listOf(point(0.0), point(200.0)),
            listOf(
                WalkingRouteGuidePoint(0, point(0.0), null, 0, 0, pointType = "SP"),
                WalkingRouteGuidePoint(1, point(57.9), null, 58, 142, turnType = turnType),
            )), announceStartSummary = announceStartSummary)
    }

    private fun point(eastM: Double) = RoutePoint(37.0, 127.0 + eastM / 88_804.0)
}
