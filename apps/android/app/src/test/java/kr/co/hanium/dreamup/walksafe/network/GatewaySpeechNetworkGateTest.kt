package kr.co.hanium.dreamup.walksafe.network

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewaySpeechNetworkGateTest {
    @Test
    fun switchingBetweenUsableNetworksKeepsTheSpeechTicket() {
        var transport = ActiveNetworkTransport.WIFI
        val gate = GatewaySpeechNetworkGate { AndroidNetworkTransferPolicy.isAllowed(transport) }
        val ticket = checkNotNull(gate.capture())
        transport = ActiveNetworkTransport.CELLULAR
        assertEquals("response", gate.bind(ticket, CancellableNetworkCall.blocking { "response" }).execute())
        assertTrue(gate.isCurrent(ticket))
    }

    @Test
    fun offlineIsBlockedAndWifiWorksWithCellularDisabled() {
        var transport = ActiveNetworkTransport.OFFLINE
        val gate = GatewaySpeechNetworkGate { AndroidNetworkTransferPolicy.isAllowed(transport) }

        assertNull(gate.capture())
        transport = ActiveNetworkTransport.WIFI
        assertNotNull(gate.capture())
    }

    @Test
    fun queuedExecutionRechecksTransportEvenBeforeTheObserverRuns() {
        var transport = ActiveNetworkTransport.WIFI
        val gate = GatewaySpeechNetworkGate { AndroidNetworkTransferPolicy.isAllowed(transport) }
        val ticket = checkNotNull(gate.capture())
        val executed = AtomicBoolean(false)
        val underlying = CancellableNetworkCall.blocking { executed.set(true) }
        val call = gate.bind(ticket, underlying)

        transport = ActiveNetworkTransport.OFFLINE

        assertThrows(CancellationException::class.java) { call.execute() }
        assertFalse(executed.get())
        assertTrue(underlying.isCancelled())
        assertFalse(gate.isCurrent(ticket))
    }

    @Test
    fun disconnectionInvalidatesQueuedCallAcrossReconnection() {
        var online = true
        val gate = GatewaySpeechNetworkGate { online }
        val ticket = checkNotNull(gate.capture())
        val executed = AtomicBoolean(false)
        val call = gate.bind(ticket, CancellableNetworkCall.blocking { executed.set(true) })

        online = false
        gate.onNetworkPolicyChanged()
        online = true

        assertThrows(CancellationException::class.java) { call.execute() }
        assertFalse(executed.get())
        assertFalse(gate.isCurrent(ticket))
        assertNotNull(gate.capture())
    }

    @Test
    fun allowedCellularExecutesTheRequest() {
        val gate = GatewaySpeechNetworkGate {
            AndroidNetworkTransferPolicy.isAllowed(ActiveNetworkTransport.CELLULAR)
        }
        val ticket = checkNotNull(gate.capture())

        assertEquals("response", gate.bind(ticket, CancellableNetworkCall.blocking { "response" }).execute())
        assertTrue(gate.isCurrent(ticket))
    }

    @Test
    fun disconnectionCancelsInFlightAndInvalidatesEvenAnUncooperativeLateResult() {
        var transport = ActiveNetworkTransport.CELLULAR
        val gate = GatewaySpeechNetworkGate { AndroidNetworkTransferPolicy.isAllowed(transport) }
        val ticket = checkNotNull(gate.capture())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val call = gate.bind(
            ticket,
            CancellableNetworkCall(
                executeBlock = {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    "late response"
                },
                cancelBlock = { cancelled.set(true) },
            ),
        )
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<String> { call.execute() }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            transport = ActiveNetworkTransport.OFFLINE
            gate.onNetworkPolicyChanged()

            assertTrue(cancelled.get())
            assertTrue(call.isCancelled())
            release.countDown()
            assertEquals("late response", result.get(3, TimeUnit.SECONDS))
            assertFalse(gate.isCurrent(ticket))
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }
}
