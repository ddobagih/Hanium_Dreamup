package kr.co.hanium.dreamup.walksafe.runtime.camera

/** One CameraX analyzer, no queued or borrowed frames. An unavailable lane never owns a turn. */
internal class CameraXModelScheduler {
    enum class Model { PRIMARY, SAM }
    private var next = Model.PRIMARY
    @Synchronized fun select(primaryDue: Boolean, samDue: Boolean): Model? {
        val selected = when {
            primaryDue && samDue -> next
            primaryDue -> Model.PRIMARY
            samDue -> Model.SAM
            else -> return null
        }
        next = if (selected == Model.PRIMARY) Model.SAM else Model.PRIMARY
        return selected
    }
}
