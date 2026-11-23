package kr.co.hanium.dreamup.walksafe.runtime.metric

/** Main-lane owner for an optional API-support query. No result here qualifies live depth output. */
internal class OptionalDepthSupportProbe<Owner : Any>(
    private val timeout: (Runnable) -> Unit,
    private val removeTimeout: (Runnable) -> Unit,
) {
    private class Attempt<T>(val owner: T) {
        @Volatile var pending = true
        lateinit var expiry: Runnable
    }
    private var attempt: Attempt<Owner>? = null

    fun pending(owner: Owner): Boolean = attempt?.let { it.owner === owner && it.pending } == true

    fun startIfNeeded(
        owner: Owner,
        ownerCurrent: () -> Boolean,
        request: (pending: () -> Boolean, complete: (Boolean?) -> Unit) -> Unit,
        publish: (Boolean?) -> Unit,
    ) {
        if (attempt?.owner === owner || !ownerCurrent()) return
        attempt?.let {
            it.pending = false
            removeTimeout(it.expiry)
        }
        val started = Attempt(owner)
        attempt = started
        val complete: (Boolean?) -> Unit = { supportsDepth ->
            if (attempt === started && started.pending) {
                started.pending = false
                removeTimeout(started.expiry)
                if (ownerCurrent()) publish(supportsDepth)
            }
        }
        started.expiry = Runnable { complete(null) }
        timeout(started.expiry)
        request({ started.pending }, complete)
    }
}
