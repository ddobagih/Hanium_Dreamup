package kr.co.hanium.dreamup.walksafe.feedback.delivery

import kr.co.hanium.dreamup.walksafe.depth.DetectionCandidate
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyCoordinator
import kr.co.hanium.dreamup.walksafe.device.WalkRuntimeSafetyObservation
import kr.co.hanium.dreamup.walksafe.feedback.AdvisorySpeechReceipt
import kr.co.hanium.dreamup.walksafe.feedback.NonMetricAdvisoryGate
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraNonMetricAdvisoryDeliveryControllerTest {
    @Test fun queuedDeliveryCannotSurviveRetirementEvenWithTheSameSourceValues() {
        val f = Fixture()
        f.stable()
        f.controller.retire()
        f.stable()

        f.runUi()
        assertEquals(0, f.speechLookups)
        assertTrue(f.actor.requests.isEmpty())

        f.runUi()
        assertTrue(f.current(f.actor.requests.single()))
    }

    @Test fun everyGenerationIsRecheckedBeforeQueuedSubmission() {
        val successors: List<(Source) -> Source> = listOf(
            { it.copy(epoch = WalkRuntimeEpoch("next", 2L)) },
            { it.copy(camera = it.camera + 1) },
            { it.copy(feedback = it.feedback + 1) },
            { it.copy(detector = it.detector + 1) },
        )
        successors.forEach { successor ->
            val f = Fixture()
            f.stable()
            f.live = successor(requireNotNull(f.live))
            f.runUi()
            assertEquals(0, f.speechLookups)
            assertTrue(f.actor.requests.isEmpty())
        }
    }

    @Test fun stableCameraObservationsDeliverAndOnlyActualDoneStartsCooldown() {
        val f = Fixture()
        repeat(2) { f.frame() }
        assertTrue(f.ui.isEmpty())
        f.frame()
        assertEquals(1, f.ui.size)
        f.runUi()
        val failed = f.actor.requests.single()
        assertEquals("카메라 참고 안내입니다. 화면 가운데에 사람이 감지됐습니다. 거리는 확인할 수 없습니다.", failed.message)
        assertTrue(f.current(failed))
        failed.failed()

        f.frame()
        f.runUi()
        val delivered = f.actor.requests.last()
        assertEquals(2, f.actor.requests.size)
        assertTrue(f.current(delivered))
        f.frame(detections = emptyList())
        assertFalse(f.current(delivered))
        repeat(2) { f.frame() }
        assertFalse(f.current(delivered))
        assertTrue(f.ui.isEmpty())
        assertTrue(f.actor.cancelled.isEmpty())

        f.now = maxOf(f.now, delivered.validUntilMs + 1)
        delivered.completed()
        delivered.failed()
        repeat(19) { f.frame() }
        assertTrue(f.ui.isEmpty())
        f.frame() // 8 s since DONE, not since camera observation or speech request.
        f.runUi()
        assertEquals(3, f.actor.requests.size)
    }

    @Test fun defaultSafetyOwnerAllowsCameraReferenceButAStopWithdrawsItBeforeSpeechStart() {
        val stops = mutableListOf<WalkRuntimeEpoch>()
        val safety = WalkRuntimeSafetyCoordinator(onSafeStop = { stops += it.epoch })
        val f = Fixture { epoch, now -> safety.evaluate(now).allowsInformationalOutput(epoch) }
        val epoch = requireNotNull(f.live).epoch
        safety.beginEpoch(epoch)
        f.stable()
        f.runUi()
        val reference = f.actor.requests.single()
        assertTrue(reference.message.endsWith("거리는 확인할 수 없습니다."))
        assertTrue(f.current(reference))
        assertFalse(safety.evaluate(f.now).safetyOutputsAllowed)

        safety.observe(WalkRuntimeSafetyObservation(epoch, f.now, thermalCritical = true))
        assertEquals(listOf(epoch), stops)
        assertFalse(f.current(reference))
    }

    @Test fun nativeStartRechecksLiveOutputAndTerminalRejectsStaleSource() {
        val f = Fixture()
        val source = requireNotNull(f.live)
        f.stable()
        f.runUi()
        val request = f.actor.requests.single()
        assertTrue(f.current(request))
        f.allowed = false
        assertFalse(f.current(request))
        f.allowed = true
        f.live = null
        assertFalse(f.current(request))
        request.completed()
        assertTrue(f.actor.cancelled.isEmpty())

        f.live = source
        f.frame()
        f.runUi()
        assertEquals(2, f.actor.requests.size)
    }

    @Test fun sourceSwitchFencesLateFramesAndCancelsOnlyTheOldActorsReceipt() {
        val f = Fixture()
        val oldSource = requireNotNull(f.live)
        f.stable()
        f.runUi()
        val oldActor = f.actor
        val old = oldActor.requests.single()
        assertTrue(f.current(old))

        f.live = oldSource.copy(camera = oldSource.camera + 1)
        f.actor = Speech()
        f.frame()
        f.frame(source = oldSource)
        repeat(2) { f.frame() }
        assertEquals(2, f.ui.size)
        f.runUi(last = true) // Let the new owner register before old cancellation executes.
        val current = f.actor.requests.single()
        assertFalse(f.current(old))
        f.runUi()
        assertEquals(listOf(old.receipt), oldActor.cancelled)
        assertTrue(f.actor.cancelled.isEmpty())
        old.completed()
        assertTrue(f.current(current))

        f.live = null
        f.controller.retire()
        f.controller.retire()
        f.runUi()
        assertEquals(listOf(current.receipt), f.actor.cancelled)
        assertTrue(f.ui.isEmpty())
    }

    @Test fun reentrantRetirementCancelsReceiptRegisteredAfterTheNewOwner() {
        val f = Fixture()
        f.actor.onSpeak = {
            f.controller.retire()
            true // Receipt registration can arrive after the retirement.
        }
        f.stable()
        f.runUi()
        val retired = f.actor.requests.single()
        assertFalse(f.current(retired))

        f.actor.onSpeak = { it.register(); true }
        f.stable()
        f.runUi()
        val current = f.actor.requests.last()
        retired.register()
        f.runUi()
        retired.completed()
        retired.failed()
        assertEquals(listOf(retired.receipt), f.actor.cancelled)
        assertTrue(f.current(current))
    }

    @Test fun synchronousDoneBeforeFalseReturnStillCountsAsDelivered() {
        val f = Fixture()
        f.actor.onSpeak = { request ->
            request.register()
            request.completed()
            false
        }
        f.stable()
        f.runUi()
        f.frame()
        assertTrue(f.ui.isEmpty())
        f.controller.retire()
        assertTrue(f.ui.isEmpty())
        assertTrue(f.actor.cancelled.isEmpty())
    }

    private data class Source(
        val epoch: WalkRuntimeEpoch = WalkRuntimeEpoch("walk", 1L),
        val camera: Int = 2,
        val feedback: Int = 3,
        val detector: Int = 4,
    )

    private class Fixture(
        private val safetyAllows: (WalkRuntimeEpoch, Long) -> Boolean = { _, _ -> true },
    ) {
        private val gate = NonMetricAdvisoryGate(true, true, true, true, false)
        private val obstacle = listOf(DetectionCandidate("person", 0.9f, RectNorm(0.4f, 0.4f, 0.2f, 0.5f)))
        private var frameId = 0L
        private var onUi = false
        var now = 1_000L
        var live: Source? = Source()
        var allowed = true
        var actor = Speech()
        var speechLookups = 0
        val ui = ArrayDeque<() -> Unit>()
        val controller = CameraNonMetricAdvisoryDeliveryController(
            sourceCurrent = { epoch, camera, feedback, detector ->
                val current = live
                current != null && current.epoch == epoch && current.camera == camera &&
                    current.feedback == feedback && current.detector == detector
            },
            outputAllowed = { epoch, now -> check(onUi); allowed && safetyAllows(epoch, now) },
            speech = { check(onUi); speechLookups += 1; actor },
            elapsedRealtimeMs = { now },
            onUiThread = { ui.addLast(it) },
        )

        fun frame(source: Source = requireNotNull(live), detections: List<DetectionCandidate> = obstacle) {
            now += 400L
            controller.onFrame(source.epoch, source.camera, source.feedback, source.detector, detections, gate, ++frameId, now)
        }

        fun stable() = repeat(3) { frame() }

        fun runUi(last: Boolean = false) = onUi {
            (if (last) ui.removeLast() else ui.removeFirst()).invoke()
        }

        fun current(request: Request): Boolean = onUi { request.current() }

        private fun <T> onUi(action: () -> T): T {
            check(!onUi)
            onUi = true
            return try { action() } finally { onUi = false }
        }
    }

    private class Request(
        val message: String,
        val validUntilMs: Long,
        val current: () -> Boolean,
        private val registered: (AdvisorySpeechReceipt) -> Unit,
        val completed: () -> Unit,
        val failed: () -> Unit,
    ) {
        val receipt = AdvisorySpeechReceipt()
        fun register() = registered(receipt)
    }

    private class Speech : CameraAdvisorySpeech {
        val requests = mutableListOf<Request>()
        val cancelled = mutableListOf<AdvisorySpeechReceipt>()
        var onSpeak: (Request) -> Boolean = { it.register(); true }

        override fun speak(
            message: String,
            validUntilMs: Long,
            current: () -> Boolean,
            registered: (AdvisorySpeechReceipt) -> Unit,
            completed: () -> Unit,
            failed: () -> Unit,
        ): Boolean {
            val request = Request(message, validUntilMs, current, registered, completed, failed)
            requests += request
            return onSpeak(request)
        }

        override fun cancel(receipt: AdvisorySpeechReceipt) {
            cancelled += receipt
            requests.single { it.receipt === receipt }.failed()
        }
    }
}
