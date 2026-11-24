package kr.co.hanium.dreamup.walksafe.voice

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One bounded 16 kHz mono capture. The VAD and the uploaded file use the very same samples. */
internal class CommandSpeechClip {
    private val samples = ShortArray(RATE * LIMIT_MS / 1000)
    private var size = 0

    @Synchronized fun append(chunk: ShortArray): Boolean {
        if (chunk.size >= samples.size - size) return false
        chunk.copyInto(samples, size)
        size += chunk.size
        return true
    }

    @Synchronized fun size(): Int = size

    @Synchronized fun window(end: Int): ShortArray? =
        if (size < end) null else samples.copyOfRange((end - WINDOW).coerceAtLeast(0), end)

    @Synchronized fun clear() {
        samples.fill(0, 0, size)
        size = 0
    }

    @Synchronized fun writeWave(file: File) {
        require(size > 0)
        val bytes = ByteBuffer.allocate(44 + size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + size * 2)
        bytes.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16)
        bytes.putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        bytes.put("data".toByteArray(Charsets.US_ASCII)).putInt(size * 2)
        bytes.asShortBuffer().put(samples, 0, size)
        file.writeBytes(bytes.array())
    }

    companion object {
        const val RATE = 16_000
        const val LIMIT_MS = 12_000
        const val STEP = 5120 // 320 ms, ten Silero frames
        const val WINDOW = STEP * 8
    }
}

internal enum class CommandSpeechEnd { LISTENING, FINISHED, NO_SPEECH }

/** Feed consecutive windows in sample order; inference delay must not count as silence. */
internal class CommandSpeechEndDetector {
    private var lastSpeechEnd = 0
    fun observe(end: Int, ranges: IntArray): CommandSpeechEnd {
        val start = (end - CommandSpeechClip.WINDOW).coerceAtLeast(0)
        require(ranges.size % 2 == 0)
        for (i in ranges.indices step 2) {
            val left = ranges[i].coerceIn(0, end - start)
            val right = ranges[i + 1].coerceIn(0, end - start)
            if (right > left) lastSpeechEnd = maxOf(lastSpeechEnd, start + right)
        }
        return when {
            lastSpeechEnd > 0 && end - lastSpeechEnd >= 1400 * CommandSpeechClip.RATE / 1000 -> CommandSpeechEnd.FINISHED
            lastSpeechEnd == 0 && end >= 7 * CommandSpeechClip.RATE -> CommandSpeechEnd.NO_SPEECH
            else -> CommandSpeechEnd.LISTENING
        }
    }
}
