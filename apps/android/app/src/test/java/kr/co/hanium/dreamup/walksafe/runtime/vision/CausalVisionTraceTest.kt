package kr.co.hanium.dreamup.walksafe.runtime.vision

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class CausalVisionTraceTest {
    @Test fun orderedBoundedPrimitiveRecordsAndContention() {
        val cls = try { Class.forName("kr.co.hanium.dreamup.walksafe.runtime.vision.CausalVisionTrace") }
            catch (_: ClassNotFoundException) { throw AssertionError("No causal trace on predecessor") }
        val trace = cls.declaredConstructors.single().newInstance({ 12L }, 4)
        fun field(name: String) = cls.getDeclaredField(name).apply { isAccessible = true }.get(trace)
        val kind = Class.forName(cls.packageName + ".VisionCause").enumConstants!!.first()
        val record = cls.declaredMethods.single { it.name == "record" }
        fun write(id: Long) = record.invoke(trace, kind, id, 2L, 3L, 4L, 5L, 6L, 7L)
        for (id in 1L..6L) write(id)
        assertEquals(2L, field("overwritten"))
        val rows = field("slots") as Array<*>
        assertEquals(4, rows.size)
        for (seq in 3L..6L) {
            val row = checkNotNull(rows[((seq - 1L) % 4L).toInt()])
            fun slot(n: String) = row.javaClass.getDeclaredField(n).apply { isAccessible = true }.get(row)
            assertEquals(seq, slot("start")); assertEquals(seq, slot("end")); assertEquals(12L, slot("elapsedMs"))
            assertEquals(seq, slot("id")); assertEquals(2L, slot("generation")); assertEquals(3L, slot("arGeneration"))
        }
        val lock = field("writer") as ReentrantLock
        val done = CountDownLatch(1)
        lock.lock()
        try {
            Thread { try { write(7L) } finally { done.countDown() } }.apply { isDaemon = true }.start()
            assertTrue("producer may not wait", done.await(2, TimeUnit.SECONDS))
        } finally { lock.unlock() }
        assertEquals(1L, (field("contentionDrops") as java.util.concurrent.atomic.AtomicLong).get())
        assertEquals(6L, field("committed"))
    }
}
