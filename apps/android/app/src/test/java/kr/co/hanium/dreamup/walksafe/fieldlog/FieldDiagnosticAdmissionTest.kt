package kr.co.hanium.dreamup.walksafe.fieldlog

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FieldDiagnosticAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun busySpeechArchiveDoesNotBlockDiagnosticReadsOrWritesAndQueueStaysBounded() = fixture { f ->
        val first = checkNotNull(f.log.start())
        val speech = f.holdSpeechStorage()
        try {
            val dropped = f.caller.submit<Int> {
                assertEquals(first, f.log.diagnosticSessionId())
                repeat(80) { n ->
                    f.log.offerDiagnosticEvent("busy_test", mapOf("state" to "sequence_$n", "raw_coordinate" to "private"))
                }
                f.log.diagnosticStatusText().substringAfter("dropped=").toInt()
            }.get(2, TimeUnit.SECONDS)
            assertEquals(15, dropped) // one running, 64 buffered, 15 refused without caller-runs
        } finally {
            speech.countDown()
        }
        f.await { f.records(first, "busy_test").contains("sequence_64") }
        assertEquals((0..64).map { "sequence_$it" }, f.records(first, "busy_test"))
    }

    @Test fun withdrawalInvalidatesQueuedArchiveWorkBeforeItCanReachDiskOrTheReplacementSession() = fixture { f ->
        val old = checkNotNull(f.log.start())
        val speech = f.holdSpeechStorage()
        val blocked = try {
            f.log.offerDiagnosticEvent("withdraw_test", mapOf("state" to "old_consent"))
            val fence = f.owner.submit<Boolean> { f.log.blockForRawSourceWithdrawal() }
            f.await { f.log.diagnosticSessionId() == null }
            assertFalse("durable receipt cannot finish before storage is released", fence.isDone)
            f.log.offerDiagnosticEvent("withdraw_test", mapOf("state" to "after_withdrawal"))
            fence
        } finally {
            speech.countDown()
        }
        assertTrue(blocked.get(5, TimeUnit.SECONDS))
        assertTrue(f.log.resetRawSourceAfterConfirmedConsent())
        val replacement = checkNotNull(f.log.startAfterUserConfirmation())
        assertNotEquals(old, replacement)
        f.log.offerDiagnosticEvent("withdraw_test", mapOf("state" to "new_consent"))
        f.await { f.records(replacement, "withdraw_test").contains("new_consent") }
        assertTrue(f.records(old, "withdraw_test").isEmpty())
        assertEquals(listOf("new_consent"), f.records(replacement, "withdraw_test"))
    }

    private fun fixture(test: (Fixture) -> Unit) {
        val f = Fixture(temporary.newFolder())
        try { test(f) } finally { f.close() }
    }

    private class Fixture(home: File) {
        private val root = File(home, "field_sessions")
        private val key = TestFieldAead()
        private val counter = AtomicInteger()
        // The shared mutex, atomic rename, and AEAD are real. Windows host directory fsync is unsupported.
        val log = PersistentFieldSessionLog(root, FieldSessionDeviceInfo("", "", "", ""),
            idFactory = { "field-diagnostic-test-${counter.incrementAndGet()}" }, aead = key.aead, directorySync = { true })
        private val speech = PersistentFieldSessionLog.SpeechStorageAccess.create(home, aead = key.aead, directorySync = { true })
        private val storage = Executors.newSingleThreadExecutor()
        val caller = Executors.newSingleThreadExecutor()
        val owner = Executors.newSingleThreadExecutor()

        fun holdSpeechStorage(): CountDownLatch {
            val acquired = CountDownLatch(1)
            val release = CountDownLatch(1)
            storage.submit {
                speech.withWritableStorage {
                    acquired.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            check(acquired.await(2, TimeUnit.SECONDS))
            return release
        }

        fun records(id: String, event: String): List<String> = key.readRecords(File(root, id))
            .filter { it.optString("event_name") == event }
            .map {
                val fields = it.getJSONObject("fields")
                assertFalse(fields.has("raw_coordinate"))
                fields.getString("state")
            }

        fun await(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (!predicate()) {
                assertTrue("condition not reached", System.nanoTime() < deadline)
                Thread.sleep(10)
            }
        }

        fun close() {
            storage.shutdownNow()
            caller.shutdownNow()
            owner.shutdownNow()
            log.close()
        }
    }
}
