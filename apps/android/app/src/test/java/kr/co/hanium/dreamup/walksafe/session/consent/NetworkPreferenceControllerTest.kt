package kr.co.hanium.dreamup.walksafe.session.consent

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kr.co.hanium.dreamup.walksafe.network.ActiveNetworkTransport
import kr.co.hanium.dreamup.walksafe.network.MobileNetworkPreference
import kr.co.hanium.dreamup.walksafe.session.PermissionSessionPolicy
import kr.co.hanium.dreamup.walksafe.session.PermissionSessionSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkPreferenceControllerTest {
    @Test
    fun constructionDoesNotReadPolicyPlatformOrPublishEffects() {
        val harness = Harness()
        assertTrue(harness.events.isEmpty())
        assertTrue(harness.statuses.isEmpty())
        assertTrue(harness.speeches.isEmpty())
        assertEquals(0, harness.networkGeneration)
    }

    @Test
    fun lossInvalidatesSpeechOnceAndOnlineHandoverPreservesIt() {
        val h = Harness()
        for (transport in listOf(ActiveNetworkTransport.WIFI, ActiveNetworkTransport.CELLULAR, ActiveNetworkTransport.OTHER)) {
            h.transport = transport
            h.controller.refreshGatewayFeatureNetworkPolicy()
            assertTrue(h.controller.isGatewayNetworkAllowed("server_speech"))
        }
        assertEquals(0, h.networkGeneration)
        h.transport = ActiveNetworkTransport.OFFLINE
        repeat(2) { h.controller.refreshGatewayFeatureNetworkPolicy() }
        assertEquals(1, h.networkGeneration)
        assertEquals(4, h.events.count { it == "report" })
        assertEquals(1, h.voiceChecks.size)
    }

    @Test
    fun destroyedRefreshSkipsAllEffects() {
        val h = Harness()
        h.destroyed = true
        h.controller.refreshGatewayFeatureNetworkPolicy()
        assertEquals(listOf("destroyed"), h.events.toList())
    }

    @Test
    fun offlineRequestsReportAndSpeakOnceOnTheUiThread() {
        val h = Harness()
        h.probeReady = false
        h.mainThread = false
        assertFalse(h.controller.isGatewayFeatureNetworkAllowed())
        assertFalse(h.controller.isGatewayNetworkAllowed("destination_search"))
        assertTrue(h.statuses.isEmpty())
        h.runUiActions()
        assertEquals("network=blocked reason=destination_search transport=offline", h.statuses.single())
        assertEquals("인터넷 연결을 확인한 뒤 다시 시도하세요.", h.speeches.single())
    }

    @Test
    fun absentSurfacePublishesImmediatelyWithoutQueryingThreadAndSilenceKeepsStatus() {
        val harness = Harness()
        harness.probeReady = false
        harness.surfaceReady = false
        harness.mainThread = false
        assertFalse(harness.controller.isGatewayNetworkAllowed("walking_route", announce = false))
        assertFalse(harness.events.contains("main-thread"))
        assertFalse(harness.events.contains("post-ui"))
        assertEquals(1, harness.statuses.size)
        assertTrue(harness.speeches.isEmpty())
    }

    @Test
    fun pairIsStoredBeforeTheVoiceMarkPortCanReenterRefresh() {
        val harness = Harness()
        harness.onVoiceMark = { harness.controller.refreshGatewayFeatureNetworkPolicy() }
        harness.controller.refreshGatewayFeatureNetworkPolicy()
        assertEquals(1, harness.networkGeneration)
        assertEquals(1, harness.events.count { it == "report" })
        assertEquals(1, harness.events.count { it == "schedule-voice" })
    }

    @Test
    fun concurrentSamePairRefreshesInvalidateVoiceOnlyOnce() {
        val harness = Harness()
        val start = CountDownLatch(1)
        val done = CountDownLatch(8)
        val workers = List(8) {
            Thread {
                try {
                    start.await()
                    harness.controller.refreshGatewayFeatureNetworkPolicy()
                } finally {
                    done.countDown()
                }
            }.apply { start() }
        }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        workers.forEach { it.join() }
        assertEquals(1, harness.networkGeneration)
        assertEquals(1, harness.events.count { it == "report" })
        assertEquals(1, harness.events.count { it == "schedule-voice" })
    }

    private class Harness : NetworkPreferenceController.Ports {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val statuses = mutableListOf<String>()
        val speeches = mutableListOf<String>()
        val uiActions = mutableListOf<() -> Unit>()
        val voiceChecks = mutableListOf<() -> Unit>()
        var transport = ActiveNetworkTransport.OFFLINE
        var probeReady = true
        var destroyed = false
        var reportReady = true
        var debugBypass = false
        var surfaceReady = true
        var mainThread = true
        var networkGeneration = 0
        var activeVoiceTicket: Int? = null
        var onTransportRead: () -> Unit = {}
        var onVoiceMark: () -> Unit = {}
        val controller = NetworkPreferenceController(
            ports = this,
        )

        override fun isDestroyed(): Boolean { events += "destroyed"; return destroyed }
        override fun isNetworkProbeReady(): Boolean { events += "probe-ready"; return probeReady }
        override fun currentTransport(): ActiveNetworkTransport {
            events += "transport"
            onTransportRead()
            return transport
        }
        override fun isSurfaceInitialized(): Boolean { events += "surface"; return surfaceReady }
        override fun isMainThread(): Boolean { events += "main-thread"; return mainThread }
        override fun runOnUiThread(action: () -> Unit) { events += "post-ui"; uiActions += action }
        override fun markVoiceNetworkPolicyChanged() {
            events += "mark-voice"
            networkGeneration += 1
            onVoiceMark()
        }
        override fun isUserReportControllerReady(): Boolean { events += "report-ready"; return reportReady }
        override fun userReportNetworkPolicyChanged() { events += "report" }
        override fun cancelVoiceForNetworkPolicyIfNeeded() {
            events += "schedule-voice"
            voiceChecks += {
                val active = activeVoiceTicket
                if (active != null && active != networkGeneration) {
                    events += "cancel-voice"
                    activeVoiceTicket = null
                }
            }
        }
        override fun navigationStatus(message: String) { events += "status"; statuses += message }
        override fun speakInteraction(message: String) { events += "speech"; speeches += message }
        fun runUiActions() { uiActions.toList().also { uiActions.clear() }.forEach { it() } }
        fun runVoiceChecks() { voiceChecks.toList().also { voiceChecks.clear() }.forEach { it() } }
    }


}
