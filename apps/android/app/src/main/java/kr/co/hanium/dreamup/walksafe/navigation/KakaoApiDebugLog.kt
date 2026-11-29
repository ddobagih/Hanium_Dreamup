package kr.co.hanium.dreamup.walksafe.navigation

/** Latest search and route exchanges only. No files, logs, shared state, or background retention. */
internal class KakaoApiDebugLog {
    data class Entry(val request: String, val result: String, val body: String = "")

    private var active = false
    private var search = 0L
    private var walk = 0L
    private val entries = arrayOfNulls<Entry>(2)

    @Synchronized fun resume() { active = true }

    @Synchronized fun pause() {
        active = false
        clear()
    }

    @Synchronized fun clear() {
        search++
        walk++
        entries.fill(null)
    }

    @Synchronized fun begin(walking: Boolean, request: String): ((String, String) -> Unit)? {
        if (!active) return null
        val slot = if (walking) 1 else 0
        val generation = if (walking) ++walk else ++search
        entries[slot] = Entry(request, "응답 대기 중")
        return { result, body ->
            synchronized(this) {
                if (active && generation == (if (walking) walk else search)) {
                    entries[slot] = Entry(request, result, body)
                }
            }
        }
    }

    @Synchronized fun snapshot(): List<Entry> = entries.filterNotNull()
}
