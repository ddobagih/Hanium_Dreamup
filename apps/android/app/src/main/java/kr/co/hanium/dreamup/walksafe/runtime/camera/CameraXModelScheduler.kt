package kr.co.hanium.dreamup.walksafe.runtime.camera

/** One analyzer makes a source-local decision; there is no pending or borrowed CameraX frame. */
internal class CameraXModelScheduler {
    enum class Model { PRIMARY, SAM }

    private var next = Model.PRIMARY
    private var lastSamAtMs: Long? = null

    fun select(primaryDue: Boolean, samDue: Boolean, nowMs: Long, samIntervalMs: Long): Model? {
        val samAvailable = samDue && lastSamAtMs?.let { nowMs - it >= samIntervalMs } != false
        val selected = when {
            primaryDue && samAvailable -> next
            primaryDue -> Model.PRIMARY
            samAvailable -> Model.SAM
            else -> return null
        }
        next = if (selected == Model.PRIMARY) Model.SAM else Model.PRIMARY
        if (selected == Model.SAM) lastSamAtMs = nowMs
        return selected
    }
}
