package kr.co.hanium.dreamup.walksafe.voice

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Extracts the packaged, pinned wake models into app-private storage. */
internal object WhisperWakeAssets {
    private val hashes = mapOf(
        "model.bin" to "777fc6ff35f369d1cab3e500197fad94a90e75d760bf0a6bedd849ef658194bf",
        "vad.bin" to "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987",
    )
    private val verified = mutableMapOf<String, Pair<Long, Long>>()

    fun prepare(context: Context): File = prepare(context, hashes.keys)

    fun prepareVad(context: Context): File = prepare(context, listOf("vad.bin")).resolve("vad.bin")

    @Synchronized private fun prepare(context: Context, names: Collection<String>): File {
        val directory = File(context.noBackupFilesDir, "whisper-wake")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create wake model directory" }
        for (name in names) {
            val expected = hashes.getValue(name)
            val target = File(directory, name)
            if (isVerified(target, expected)) continue
            val temp = File.createTempFile("wake-", ".tmp", directory)
            try {
                context.assets.open("voice-models/whisper-wake/$name").use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                }
                check(digest(temp) == expected) { "Wake model checksum mismatch" }
                check(!target.exists() || target.delete()) { "Cannot replace wake model" }
                check(temp.renameTo(target)) { "Cannot install wake model" }
                verified[target.path] = target.length() to target.lastModified()
            } finally {
                temp.delete()
            }
        }
        return directory
    }

    private fun isVerified(file: File, expected: String): Boolean {
        if (!file.isFile) return false
        val metadata = file.length() to file.lastModified()
        if (verified[file.path] == metadata) return true
        if (digest(file) != expected) return false
        verified[file.path] = metadata
        return true
    }

    private fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }
}
