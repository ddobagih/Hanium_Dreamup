package kr.co.hanium.dreamup.walksafe.voice

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CommandSpeechClipTest {
    @Test fun aPauseInsideADestinationIsRetainedAndBackgroundAloneDoesNotExtendItsTail() {
        val end = CommandSpeechEndDetector()
        val rate = CommandSpeechClip.RATE
        assertEquals(CommandSpeechEnd.LISTENING, end.observe(rate, intArrayOf(0, rate)))
        assertEquals(CommandSpeechEnd.LISTENING, end.observe(2 * rate, intArrayOf(0, rate)))
        // After 1 s of hesitation, the second half of the command is spoken.
        val start = 3 * rate - CommandSpeechClip.WINDOW
        assertEquals(CommandSpeechEnd.LISTENING,
            end.observe(3 * rate, intArrayOf(2 * rate - start, 3 * rate - start)))
        assertEquals(CommandSpeechEnd.LISTENING, end.observe(4 * rate, intArrayOf()))
        assertEquals(CommandSpeechEnd.FINISHED, end.observe(4 * rate + 6400, intArrayOf()))
    }

    @Test fun backgroundAloneGetsNoSpeechAndOngoingSpeechNeverBecomesNormalEnd() {
        val silent = CommandSpeechEndDetector()
        assertEquals(CommandSpeechEnd.LISTENING, silent.observe(6 * CommandSpeechClip.RATE, intArrayOf()))
        assertEquals(CommandSpeechEnd.NO_SPEECH, silent.observe(7 * CommandSpeechClip.RATE, intArrayOf()))
        val talking = CommandSpeechEndDetector()
        for (end in CommandSpeechClip.STEP until CommandSpeechClip.RATE * 12 step CommandSpeechClip.STEP) {
            assertEquals(CommandSpeechEnd.LISTENING, talking.observe(end, intArrayOf(0, minOf(end, CommandSpeechClip.WINDOW))))
        }
    }

    @Test fun capturedSamplesAreUploadedOnceInOrderAndTheHardLimitRejectsOverflow() {
        val clip = CommandSpeechClip()
        assertTrue(clip.append(shortArrayOf(-3000, 0)))
        assertTrue(clip.append(shortArrayOf(1000)))
        assertArrayEquals(shortArrayOf(-3000, 0, 1000), clip.window(3))
        assertNull(clip.window(4))
        assertFalse(clip.append(ShortArray(12 * CommandSpeechClip.RATE - 3)))
        val file = File.createTempFile("walkmate-endpoint-test-", ".wav")
        try {
            clip.writeWave(file)
            val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(50, bytes.capacity())
            assertEquals(16_000, bytes.getInt(24))
            assertEquals(6, bytes.getInt(40))
            assertEquals((-3000).toShort(), bytes.getShort(44))
            assertEquals(1000.toShort(), bytes.getShort(48))
        } finally { file.delete() }
        clip.clear()
        assertEquals(0, clip.size())
    }
}
