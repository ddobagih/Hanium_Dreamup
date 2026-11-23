package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class SamWalkingDiagnosticExportTest {
    @Test fun oneAcceptedCutDefersAllWorkAndRejectsAnUnboundedBroadcastBurst() {
        val queued = java.util.ArrayDeque<Runnable>()
        val exporter = SamWalkingDiagnosticExport(Executor { queued.add(it) })
        var snapshots = 0
        var finishes = 0
        assertTrue(exporter.submit({ snapshots++ }, { finishes++ }))
        repeat(10_000) { assertFalse(exporter.submit({ fail("busy work must not run") }, { fail("caller owns rejected finish") })) }
        assertEquals(1, queued.size)
        assertEquals(0, snapshots)
        assertEquals(0, finishes)
        val worker = Thread { queued.removeFirst().run() }
        worker.start(); worker.join(3_000)
        assertFalse(worker.isAlive)
        assertEquals(1, snapshots)
        assertEquals(1, finishes)
        assertTrue(exporter.submit({ throw java.io.IOException("controlled failed export") }, { finishes++ }))
        queued.removeFirst().run()
        assertEquals(2, finishes)
        assertTrue(exporter.submit({}, {}))
        queued.removeFirst().run()
    }

    @Test fun rejectedExecutorReleasesTheGateWithoutFinishingTheCallersReceipt() {
        var reject = true
        var finished = 0
        val exporter = SamWalkingDiagnosticExport(Executor { if (reject) throw RejectedExecutionException() else it.run() })
        assertFalse(exporter.submit({ fail() }, { finished++ }))
        assertEquals(0, finished)
        reject = false
        assertTrue(exporter.submit({}, { finished++ }))
        assertEquals(1, finished)
    }

    @Test fun receiverDefersSnapshotAndUsesBoundedExporterWithCheckedRename() {
        val source = File("src/debug/java/kr/co/hanium/dreamup/walksafe/runtime/vision/unknown/SamWalkingDiagnosticReceiver.kt").readText()
        val submission = source.indexOf("exporter.submit(")
        assertTrue("No snapshot lock/string work on the broadcast thread", submission >= 0 && submission < source.indexOf("UnknownWalkingDiagnostics.latestText()"))
        assertTrue("Rename must be checked", source.contains("check(temporary.renameTo("))
        assertTrue("One shared worker, not per-broadcast threads", source.contains("Executors.newSingleThreadExecutor"))
    }
}
