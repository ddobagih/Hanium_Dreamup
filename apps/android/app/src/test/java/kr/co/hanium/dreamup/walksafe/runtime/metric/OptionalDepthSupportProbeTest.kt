package kr.co.hanium.dreamup.walksafe.runtime.metric

import org.junit.Assert.*
import org.junit.Test

class OptionalDepthSupportProbeTest {
    @Test fun pendingProbeResolvesExactlyOnceForTheCurrentRequest() {
        val f = Fixture()
        val owner = Any()
        f.start(owner)
        f.start(owner)
        assertEquals(1, f.callbacks.size)
        assertTrue(f.probe.pending(owner))
        f.callbacks.single()(true)
        f.callbacks.single()(false)
        assertEquals(listOf(true), f.published)
        assertFalse(f.probe.pending(owner))
        assertTrue(f.timers.isEmpty())
    }

    @Test fun deadlineUnblocksRouteWithoutPromotingLateOrRetiredDepthSupport() {
        val f = Fixture()
        val owner = Any()
        f.start(owner)
        f.timers.single().run()
        assertFalse(f.probe.pending(owner))
        f.callbacks.last()(true)
        assertEquals(listOf<Boolean?>(null), f.published)

        f.start(Any())
        val retired = f.callbacks.last()
        val replacement = Any()
        f.start(replacement)
        retired(true)
        assertTrue(f.probe.pending(replacement))
        f.callbacks.last()(false)
        assertEquals(listOf(null, false), f.published)
    }

    private class Fixture {
        val timers = mutableSetOf<Runnable>()
        val callbacks = mutableListOf<(Boolean?) -> Unit>()
        val published = mutableListOf<Boolean?>()
        val probe = OptionalDepthSupportProbe<Any>({ timers.add(it) }, { timers.remove(it) })

        fun start(owner: Any) = probe.startIfNeeded(owner, { true }, { _, done -> callbacks.add(done) }, published::add)
    }
}
