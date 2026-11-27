package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArDisplayGeometryUpdatesTest {
    @Test fun anUnchangedArNotificationCannotTriggerAnotherNotification() {
        val updates = ArDisplayGeometryUpdates()
        var notificationPending = false
        val setGeometry = { _: Int, _: Int, _: Int -> notificationPending = true }

        updates.applyIfNeeded(7, 0, 1080, 1920, false, setGeometry)
        assertTrue(notificationPending)
        notificationPending = false // The next Session.update consumes the notification.
        updates.applyIfNeeded(7, 0, 1080, 1920, true, setGeometry)
        assertFalse(notificationPending)
    }

    @Test fun rotationResizeAndSessionReplacementReachArCore() {
        val updates = ArDisplayGeometryUpdates()
        val applied = mutableListOf<Triple<Int, Int, Int>>()
        val setGeometry = { rotation: Int, width: Int, height: Int ->
            applied.add(Triple(rotation, width, height)); Unit
        }

        updates.applyIfNeeded(7, 0, 1080, 1920, false, setGeometry)
        updates.applyIfNeeded(7, 1, 1080, 1920, true, setGeometry)
        updates.applyIfNeeded(7, 1, 1920, 1080, false, setGeometry)
        updates.applyIfNeeded(7, 1, 1920, 1080, true, setGeometry)
        updates.applyIfNeeded(8, 1, 1920, 1080, true, setGeometry)
        assertEquals(listOf(Triple(0, 1080, 1920), Triple(1, 1080, 1920),
            Triple(1, 1920, 1080), Triple(1, 1920, 1080)), applied)
    }
}
