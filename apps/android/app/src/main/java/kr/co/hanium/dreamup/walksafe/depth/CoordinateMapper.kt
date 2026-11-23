package kr.co.hanium.dreamup.walksafe.depth

import kotlin.math.roundToInt

/** Maps a captured homogeneous transform, then intersects the polygon with the depth texture.
 * Clipping edges preserves the visible ROI; clamping each vertex would invent a different mask. */
internal fun mapAndClipDepthPolygon(polygon: List<Point2>, matrix: DoubleArray): List<Point2> {
    if (polygon.size < 3 || matrix.size != 9 || matrix.any { !it.isFinite() } ||
        polygon.any { !it.x.isFinite() || !it.y.isFinite() }) return emptyList()
    val denominators = polygon.map { matrix[6] * it.x + matrix[7] * it.y + matrix[8] }
    if (denominators.any { !it.isFinite() || it == 0.0 } ||
        denominators.any { (it > 0) != (denominators.first() > 0) }) return emptyList()
    var clipped = polygon.mapIndexed { index, p ->
        Point2(((matrix[0] * p.x + matrix[1] * p.y + matrix[2]) / denominators[index]).toFloat(),
            ((matrix[3] * p.x + matrix[4] * p.y + matrix[5]) / denominators[index]).toFloat())
    }
    if (clipped.any { !it.x.isFinite() || !it.y.isFinite() }) return emptyList()
    for (edge in 0..3) {
        if (clipped.isEmpty()) return emptyList()
        fun coordinate(p: Point2) = if (edge < 2) p.x else p.y
        val boundary = if (edge % 2 == 0) 0f else 1f
        fun inside(p: Point2) = if (edge % 2 == 0) coordinate(p) >= 0f else coordinate(p) <= 1f
        val output = mutableListOf<Point2>()
        var previous = clipped.last()
        for (current in clipped) {
            if (inside(previous) != inside(current)) {
                val fraction = (boundary - coordinate(previous)) / (coordinate(current) - coordinate(previous))
                val point = Point2(previous.x + fraction * (current.x - previous.x),
                    previous.y + fraction * (current.y - previous.y))
                output += if (edge < 2) Point2(boundary, point.y) else Point2(point.x, boundary)
            }
            if (inside(current)) output += current
            previous = current
        }
        clipped = output
    }
    return clipped.distinct().takeIf { it.size >= 3 && mappedPolygonArea(it) > 0f } ?: emptyList()
}

internal fun mappedPolygonArea(polygon: List<Point2>): Float = kotlin.math.abs(polygon.indices.sumOf { i ->
    val a = polygon[i]; val b = polygon[(i + 1) % polygon.size]
    a.x.toDouble() * b.y - b.x.toDouble() * a.y
}).toFloat() / 2f

data class ImageSize(val width: Int, val height: Int)

data class ModelInputTransform(
    val imageWidth: Int,
    val imageHeight: Int,
    val modelWidth: Int,
    val modelHeight: Int,
    val scale: Float,
    val padX: Float,
    val padY: Float,
    val rotationDeg: Int = 0,
    val mirrored: Boolean = false,
)

/** Maps normalized points between model, camera-image and depth-image coordinate spaces. */
interface CoordinateMapper {
    fun modelToImage(point: Point2): Point2
    fun imageToModel(point: Point2): Point2
    fun imageToDepth(point: Point2): Point2?
    fun depthToImage(point: Point2): Point2?
    fun imagePolygonToDepthPolygon(polygon: List<Point2>): List<Point2>
    fun depthPixelToCameraPoint(x: Int, y: Int, zM: Float, intrinsics: CameraIntrinsics): Vec3?
}

/**
 * Reverses model-input letterboxing, rotation and mirroring. Its image/depth mapping assumes those
 * normalized planes are already aligned; ARCore production code must supply its frame transform.
 */
class LetterboxCoordinateMapper(
    private val transform: ModelInputTransform,
    private val depthSize: ImageSize,
) : CoordinateMapper {
    override fun modelToImage(point: Point2): Point2 {
        val modelX = point.x * transform.modelWidth
        val modelY = point.y * transform.modelHeight
        val unrotated = Point2(
            ((modelX - transform.padX) / transform.scale) / transform.imageWidth,
            ((modelY - transform.padY) / transform.scale) / transform.imageHeight,
        )
        return normalize(rotateFromModelInput(Point2(applyMirrorX(unrotated.x), unrotated.y)))
    }

    override fun imageToModel(point: Point2): Point2 {
        val rotated = rotateToModelInput(normalize(point))
        val unmirroredX = applyMirrorX(rotated.x)
        val modelX = unmirroredX * transform.imageWidth * transform.scale + transform.padX
        val modelY = rotated.y * transform.imageHeight * transform.scale + transform.padY
        return normalize(Point2(modelX / transform.modelWidth, modelY / transform.modelHeight))
    }

    override fun imageToDepth(point: Point2): Point2? {
        val image = normalize(point)
        if (depthSize.width <= 0 || depthSize.height <= 0) return null
        return image
    }

    override fun depthToImage(point: Point2): Point2? {
        if (depthSize.width <= 0 || depthSize.height <= 0) return null
        return normalize(point)
    }

    override fun imagePolygonToDepthPolygon(polygon: List<Point2>): List<Point2> {
        return polygon.mapNotNull { imageToDepth(it) }
    }

    override fun depthPixelToCameraPoint(x: Int, y: Int, zM: Float, intrinsics: CameraIntrinsics): Vec3? {
        return kr.co.hanium.dreamup.walksafe.depth.depthPixelToCameraPoint(x, y, zM, intrinsics)
    }

    fun depthPixelToNorm(x: Int, y: Int): Point2 {
        return Point2(
            x.coerceIn(0, depthSize.width - 1) / (depthSize.width - 1).coerceAtLeast(1).toFloat(),
            y.coerceIn(0, depthSize.height - 1) / (depthSize.height - 1).coerceAtLeast(1).toFloat(),
        )
    }

    fun normToDepthPixel(point: Point2): Pair<Int, Int> {
        val normalized = normalize(point)
        return (normalized.x * (depthSize.width - 1)).roundToInt() to (normalized.y * (depthSize.height - 1)).roundToInt()
    }

    private fun applyMirrorX(x: Float): Float = if (transform.mirrored) 1f - x else x

    private fun rotateToModelInput(point: Point2): Point2 {
        return when (normalizedRotation()) {
            90 -> Point2(point.y, 1f - point.x)
            180 -> Point2(1f - point.x, 1f - point.y)
            270 -> Point2(1f - point.y, point.x)
            else -> point
        }
    }

    private fun rotateFromModelInput(point: Point2): Point2 {
        return when (normalizedRotation()) {
            90 -> Point2(1f - point.y, point.x)
            180 -> Point2(1f - point.x, 1f - point.y)
            270 -> Point2(point.y, 1f - point.x)
            else -> point
        }
    }

    private fun normalizedRotation(): Int = ((transform.rotationDeg % 360) + 360) % 360

    private fun normalize(point: Point2): Point2 = Point2(point.x.coerceIn(0f, 1f), point.y.coerceIn(0f, 1f))
}

