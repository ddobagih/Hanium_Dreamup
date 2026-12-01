package kr.co.hanium.dreamup.walksafe.depth

import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownSpatialRelevance
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Only current raw depth can veto a warning; an unproven box keeps its original behavior. */
internal class NamedWalkingCorridor private constructor(
    private val snapshot: DepthFrameSnapshot,
    private val mapper: CoordinateMapper,
    private val footprint: MeasuredWalkingFootprint,
) {
    fun mark(output: TrackedObjectDepth): TrackedObjectDepth {
        if (output.frameId != snapshot.frameTimestampNs || output.timestampMs != footprint.timestampMs ||
            output.source != DepthSource.ARCORE_RAW_DEPTH || output.depthObservedAtMs != footprint.timestampMs ||
            output.depthReprojected != false || output.spatialCoverageLimited ||
            output.depthAvailability != DepthAvailability.MEASURED ||
            output.riskDistanceM?.let { it > 0f && it <= 2.5f } != true
        ) return output
        val z = output.zDistanceM?.takeIf { it.isFinite() && it >= .2f } ?: return output
        val box = output.bboxNorm
        val corners = footprint.fullBoxCorners(box) ?: return output
        val mapped = corners.map { mapper.imageToDepth(it) ?: return output }
        val depth = requireNotNull(snapshot.rawDepth)
        val support = CorridorRawSurface(depth, requireNotNull(snapshot.rawConfidence), z)
        val minX = floor(mapped.minOf { it.x } * depth.width).toInt().coerceAtLeast(0)
        val maxX = ceil(mapped.maxOf { it.x } * depth.width).toInt().coerceAtMost(depth.width)
        val minY = floor(mapped.minOf { it.y } * depth.height).toInt().coerceAtLeast(0)
        val maxY = ceil(mapped.maxOf { it.y } * depth.height).toInt().coerceAtMost(depth.height)
        if ((maxX - minX).toLong() * (maxY - minY) !in 8L..4_096L) return output

        for (y in minY until maxY) for (x in minX until maxX) {
            if (!withinQuad((x + .5f) / depth.width, (y + .5f) / depth.height, mapped)) continue
            support.observe(y * depth.width + x)
        }
        val nearest = support.nearestSupportedDepth() ?: return output
        return if (footprint.excludes(corners, nearest)) output.copy(outsideMeasuredWalkingCorridor = true) else output
    }

    private fun withinQuad(x: Float, y: Float, corners: List<Point2>): Boolean {
        var positive = false
        var negative = false
        for (i in corners.indices) {
            val a = corners[i]
            val b = corners[(i + 1) % corners.size]
            val cross = (b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x)
            positive = positive || cross > 0f
            negative = negative || cross < 0f
            if (positive && negative) return false
        }
        return true
    }

    companion object {
        fun from(snapshot: DepthFrameSnapshot, mapper: FrozenImageToTextureCoordinateMapper,
                 motion: MotionContext): NamedWalkingCorridor? {
            if (!snapshot.hasFreshMetricRawDepth || mapper.frameId != snapshot.frameTimestampNs) return null
            val footprint = MeasuredWalkingFootprint.fromCapture(snapshot, motion) ?: return null
            return NamedWalkingCorridor(snapshot, mapper, footprint)
        }
    }
}

/** Shared signed-distance test against the whole image extent, not just a detection's center. */
internal class MeasuredWalkingFootprint private constructor(
    private val pose: CameraPoseEvidence, private val forward: Vec3, private val lateral: Vec3,
) {
    val timestampMs: Long get() = pose.timestampMs

    fun fullBoxCorners(box: RectNorm): List<Point2>? {
        // A box clipped at the camera edge cannot account for the rest of the object.
        if (!(box.x > 0f && box.y > 0f && box.x + box.width < 1f && box.y + box.height < 1f &&
                box.width > 0f && box.height > 0f)) return null
        return bboxPolygon(box, erosionRatio = 0f)
    }

    /** Farther warnings require a center inside the measured path, not merely no side veto. */
    fun containsMeasuredCenter(output: TrackedObjectDepth): Boolean {
        if (output.timestampMs != timestampMs || output.spatialCoverageLimited) return false
        val box = output.bboxNorm
        if (!(box.x > 0f && box.y > 0f && box.x + box.width < 1f && box.y + box.height < 1f &&
                box.width > 0f && box.height > 0f)) return false
        val axialM = output.zDistanceM?.takeIf { it.isFinite() && it >= .2f } ?: return false
        val center = pose.objectCenterInAnchor(output.centerNorm, axialM) ?: return false
        val delta = center - Vec3(pose.positionX, pose.positionY, pose.positionZ)
        val ahead = delta.dot(forward)
        return ahead.isFinite() && UnknownSpatialRelevance.insideMeasuredTravel(delta.dot(lateral), ahead)
    }

    fun excludes(corners: List<Point2>, nearest: Float): Boolean {
        val origin = Vec3(pose.positionX, pose.positionY, pose.positionZ)
        var side = 0
        // At the lower depth bound, lateral/forward projections are affine along each edge.
        for (corner in corners) {
            val point = pose.objectCenterInAnchor(corner, nearest - .1f) ?: return false
            val delta = point - origin
            val across = delta.dot(lateral)
            if (!UnknownSpatialRelevance.clearlyOutsideMeasuredTravel(across, delta.dot(forward))) return false
            val sign = if (across > 0f) 1 else -1
            if (side != 0 && side != sign) return false
            side = sign
        }
        return side != 0
    }

    companion object {
        fun fromCapture(snapshot: DepthFrameSnapshot, motion: MotionContext): MeasuredWalkingFootprint? {
            val pose = motion.copy(cameraPoseEvidence = snapshot.cameraPoseEvidence).reliableCameraPoseEvidence()
                ?.takeIf { it.timestampMs == snapshot.frameTimestampNs / 1_000_000L } ?: return null
            return from(pose)
        }

        fun from(pose: CameraPoseEvidence): MeasuredWalkingFootprint? {
            val travel = pose.measuredTravelVelocityInAnchorMps ?: return null
            val up = pose.gravityUpInAnchor?.takeIf { abs(it.norm() - 1f) <= .01f } ?: return null
            val horizontal = travel - up * travel.dot(up)
            if (horizontal.norm() !in .20f..3.0f) return null
            val forward = horizontal.normalized()
            val lateral = Vec3(forward.y * up.z - forward.z * up.y,
                forward.z * up.x - forward.x * up.z, forward.x * up.y - forward.y * up.x).normalized()
            return MeasuredWalkingFootprint(pose, forward, lateral)
        }
    }
}

/** No erosion or outlier removal for a veto: a single nearer supported sample widens the bound. */
internal class CorridorRawSurface(
    private val depth: DepthImage16, private val confidence: ConfidenceImage8, private val measuredAxialM: Float,
) {
    private var total = 0
    private var onSurface = 0
    private var nearest = Float.POSITIVE_INFINITY

    fun observe(index: Int) {
        total++
        val quality = confidence.values[index].toInt() and 0xff
        if (quality < 128) return
        val sample = depth.millimeters[index] / 1_000f
        if (sample !in .1f..15f) return
        nearest = minOf(nearest, sample)
        if (quality >= 192 && abs(sample - measuredAxialM) <= .35f) onSurface++
    }

    fun nearestSupportedDepth(): Float? =
        nearest.takeIf { onSurface >= 8 && onSurface * 10 >= total * 9 && it > .1f }
}
