package kr.co.hanium.dreamup.walksafe.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CommandSpeechClipTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun sampleClockWaitsForTrailingSilenceAfterTheLatestSpeech() {
        val end = CommandSpeechEndDetector()
        val speechEnd = 26_000
        assertEquals(CommandSpeechEnd.LISTENING, end.observe(28_000, intArrayOf(25_000, speechEnd)))
        assertEquals(CommandSpeechEnd.LISTENING, end.observe(48_399, intArrayOf()))
        assertEquals(CommandSpeechEnd.FINISHED, end.observe(48_400, intArrayOf()))

        val resumed = CommandSpeechEndDetector()
        resumed.observe(28_000, intArrayOf(25_000, speechEnd))
        val secondWindowEnd = 48_400
        val secondWindowStart = secondWindowEnd - CommandSpeechClip.WINDOW
        assertEquals(CommandSpeechEnd.LISTENING,
            resumed.observe(secondWindowEnd, intArrayOf(45_000 - secondWindowStart, 47_000 - secondWindowStart)))
        assertEquals(CommandSpeechEnd.FINISHED, resumed.observe(69_400, intArrayOf()))
    }

    @Test fun silenceIsNotAnEndpointAndCannotBeCountedOnWallClock() {
        val end = CommandSpeechEndDetector()
        assertEquals(CommandSpeechEnd.LISTENING, end.observe(7 * 16_000 - 1, intArrayOf(9, 9)))
        assertFalse(end.sawSpeech)
        assertEquals(CommandSpeechEnd.NO_SPEECH, end.observe(7 * 16_000, intArrayOf()))
    }

    @Test fun clipNeverAcceptsTheLimitAndCopiesTheExactLatestWindow() {
        val clip = CommandSpeechClip()
        val samples = ShortArray(CommandSpeechClip.RATE * 12 - 1) { (it % 32_000).toShort() }
        assertTrue(clip.append(samples))
        assertFalse(clip.append(shortArrayOf(1)))
        val window = ShortArray(CommandSpeechClip.WINDOW)
        assertFalse(clip.copyWindow(samples.size + 1, window))
        assertTrue(clip.copyWindow(samples.size, window))
        assertArrayEquals(samples.copyOfRange(samples.size - window.size, samples.size), window)
        clip.clear()
        assertEquals(0, clip.size)
        assertFalse(clip.copyWindow(samples.size, window))
    }

    @Test fun waveEncodesTheSamePcmAcrossOutputBlocksWithoutSilentPadding() {
        val wave = files.newFile("voice.wav")
        val samples = ShortArray(10_301) { (it * 123).toShort() }
        val clip = CommandSpeechClip()
        assertTrue(clip.append(samples))
        clip.writeWave(wave)
        val bytes = wave.readBytes()
        fun ascii(offset: Int, length: Int) = String(bytes, offset, length, Charsets.US_ASCII)
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", ascii(0, 4))
        assertEquals(36 + samples.size * 2, header.getInt(4))
        assertEquals("WAVEfmt ", ascii(8, 8))
        assertEquals(1, header.getShort(20).toInt()) // uncompressed PCM
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16_000, header.getInt(24))
        assertEquals(32_000, header.getInt(28))
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", ascii(36, 4))
        assertEquals(samples.size * 2, header.getInt(40))
        assertEquals(44 + samples.size * 2, bytes.size)
        header.position(44)
        assertArrayEquals(samples, ShortArray(samples.size).also { header.asShortBuffer().get(it) })
    }
}
