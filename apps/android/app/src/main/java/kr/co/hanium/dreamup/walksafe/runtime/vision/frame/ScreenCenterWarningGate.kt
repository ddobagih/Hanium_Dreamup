package kr.co.hanium.dreamup.walksafe.runtime.vision.frame

import kr.co.hanium.dreamup.walksafe.depth.RectNorm

/** Captured IMAGE_NORMALIZED -> VIEW affine basis, including preview crop/rotation/mirror.
 * No detector list is mutated. Missing/retired geometry cannot authorize obstacle speech. */
internal class ScreenCenterWarningGate {
    private data class Mapping(val basis: FloatArray, val width: Int, val height: Int,
        val geometry: Long, val capturedAt: Long)
    private val mappings = LinkedHashMap<Long, Mapping>()

    @Synchronized fun capture(frameId: Long, basis: FloatArray, width: Int, height: Int, geometry: Long, at: Long) {
        if (frameId <= 0L || at < 0L || basis.size != 6 || basis.any { !it.isFinite() } ||
            width <= 0 || height <= 0 || mappings[frameId]?.geometry == geometry) return
        val determinant = (basis[2] - basis[0]) * (basis[5] - basis[1]) -
            (basis[4] - basis[0]) * (basis[3] - basis[1])
        if (!determinant.isFinite() || determinant == 0f) return
        mappings[frameId] = Mapping(basis.copyOf(), width, height, geometry, at)
        while (mappings.size > 128) mappings.remove(mappings.keys.first())
    }

    private fun mapping(frameId: Long, width: Int, height: Int, geometry: Long, now: Long): Mapping? =
        mappings[frameId]?.takeIf { it.width == width && it.height == height && it.geometry == geometry &&
            now >= it.capturedAt && now - it.capturedAt <= 2_500L }

    @Synchronized fun allows(frameId: Long, box: RectNorm, width: Int, height: Int, geometry: Long, now: Long): Boolean {
        val m = mapping(frameId, width, height, geometry, now) ?: return false
        if (!valid(box)) return false
        // Use the original bbox centre, never clipped edges or mask-support percentage.
        val x = box.x + box.width / 2f; val y = box.y + box.height / 2f
        val b = m.basis
        val screenX = (b[0] + x * (b[2] - b[0]) + y * (b[4] - b[0])) / m.width
        return screenX.isFinite() && screenX in 0.30f..0.70f
    }

    @Synchronized fun mappedRect(frameId: Long, box: RectNorm, width: Int, height: Int,
        geometry: Long, now: Long): RectNorm? {
        val m = mapping(frameId, width, height, geometry, now) ?: return null
        if (!valid(box)) return null
        val b = m.basis
        val corners = listOf(box.x to box.y, box.x + box.width to box.y,
            box.x to box.y + box.height, box.x + box.width to box.y + box.height)
        val xs = corners.map { (x,y) -> b[0] + x * (b[2] - b[0]) + y * (b[4] - b[0]) }
        val ys = corners.map { (x,y) -> b[1] + x * (b[3] - b[1]) + y * (b[5] - b[1]) }
        val left = xs.min().coerceIn(0f, m.width.toFloat()); val right = xs.max().coerceIn(0f, m.width.toFloat())
        val top = ys.min().coerceIn(0f, m.height.toFloat()); val bottom = ys.max().coerceIn(0f, m.height.toFloat())
        return if (right > left && bottom > top) RectNorm(left, top, right-left, bottom-top) else null
    }

    private fun valid(box: RectNorm) = box.x.isFinite() && box.y.isFinite() && box.width.isFinite() && box.height.isFinite() &&
        box.width > 0f && box.height > 0f
}
