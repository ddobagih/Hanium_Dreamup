package kr.co.hanium.dreamup.walksafe.voice

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded 16 kHz mono PCM16. The VAD and WAV use the same captured samples. */
internal class CommandSpeechClip {
    private val samples = ShortArray(RATE * LIMIT_MS / 1000)
    var size = 0
        private set

    // Reaching the limit is terminal; never upload a clip truncated at the limit.
    fun append(chunk: ShortArray): Boolean {
        if (chunk.size >= samples.size - size) return false
        chunk.copyInto(samples, size)
        size += chunk.size
        return true
    }

    fun copyWindow(end: Int, into: ShortArray): Boolean {
        if (end > size) return false
        require(into.size == minOf(end, WINDOW))
        samples.copyInto(into, startIndex = end - into.size, endIndex = end)
        return true
    }

    fun clear() {
        samples.fill(0, 0, size)
        size = 0
    }

    fun writeWave(file: File) {
        require(size > 0)
        val bytes = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        bytes.putInt(0x46464952).putInt(36 + size * 2) // RIFF
        bytes.putInt(0x45564157).putInt(0x20746d66).putInt(16) // WAVE and fmt chunk
        bytes.putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        bytes.putInt(0x61746164).putInt(size * 2) // data
        val buffer = bytes.array()
        try {
            file.outputStream().use { output ->
                output.write(buffer, 0, bytes.position())
                var offset = 0
                bytes.clear()
                val pcm = bytes.asShortBuffer()
                while (offset < size) {
                    val count = minOf(pcm.capacity(), size - offset)
                    pcm.clear()
                    pcm.put(samples, offset, count)
                    output.write(buffer, 0, count * 2)
                    offset += count
                }
            }
        } finally {
            buffer.fill(0)
        }
    }

    companion object {
        const val RATE = 16_000
        const val LIMIT_MS = 12_000
        const val STEP = 5120 // 320 ms, ten Silero frames
        const val WINDOW = STEP * 8
    }
}

internal enum class CommandSpeechEnd { LISTENING, FINISHED, NO_SPEECH }

/** Advance only on observed sample positions; worker latency is not silence. */
internal class CommandSpeechEndDetector {
    private var lastSpeechEnd = 0
    val sawSpeech: Boolean get() = lastSpeechEnd > 0

    fun observe(end: Int, ranges: IntArray): CommandSpeechEnd {
        val start = (end - CommandSpeechClip.WINDOW).coerceAtLeast(0)
        require(ranges.size % 2 == 0)
        for (i in ranges.indices step 2) {
            val left = ranges[i].coerceIn(0, end - start)
            val right = ranges[i + 1].coerceIn(0, end - start)
            if (right > left) lastSpeechEnd = maxOf(lastSpeechEnd, start + right)
        }
        return when {
            sawSpeech && end - lastSpeechEnd >= 1400 * CommandSpeechClip.RATE / 1000 -> CommandSpeechEnd.FINISHED
            !sawSpeech && end >= 7 * CommandSpeechClip.RATE -> CommandSpeechEnd.NO_SPEECH
            else -> CommandSpeechEnd.LISTENING
        }
    }
}
