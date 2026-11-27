package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

/** Last geometry successfully sent by the GL thread, for one published AR session. */
internal class ArDisplayGeometryUpdates {
    private var lastGeneration = -1L
    private var lastRotation = 0
    private var lastWidth = 0
    private var lastHeight = 0

    inline fun applyIfNeeded(generation: Long, rotation: Int, width: Int, height: Int,
        fromArCallback: Boolean, apply: (Int, Int, Int) -> Unit) {
        if (width <= 0 || height <= 0) return
        // Honor ARCore's notification but don't echo an unchanged setting to the next frame.
        if (fromArCallback && generation == lastGeneration && rotation == lastRotation &&
            width == lastWidth && height == lastHeight) return
        apply(rotation, width, height)
        lastGeneration = generation
        lastRotation = rotation
        lastWidth = width
        lastHeight = height
    }
}
