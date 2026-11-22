package kr.co.hanium.dreamup.walksafe.depth

import kotlin.math.abs

internal enum class PersonDepthConflict { SURFACE, SURFACE_AND_DISPLAY_Z }

private val support = DepthSampleOptions()

/**
 * Overlapping detector boxes alone cannot establish ownership. Check whether the actual winning
 * surface extends into a second person's interior outside this person's entire detector box.
 * This affects named numeric presentation only. The observed obstacle still supports immediate risk.
 */
internal fun contestedPersonDepth(
    input: ObjectDepthInput, source: DepthSource, stats: DepthStats, radialPoints: List<DepthSurfaceSample>?,
): PersonDepthConflict? {
    if (input.competingPeople.isEmpty()) return null
    val depth = when (source) {
        DepthSource.ARCORE_RAW_DEPTH -> input.rawDepth?.takeIf { input.rawDepthMatchesCameraFrame }
        DepthSource.ARCORE_FULL_DEPTH -> input.fullDepth?.takeIf { input.fullDepthMatchesCameraFrame && radialPoints != null }
        else -> null
    } ?: return null
    val raw = source == DepthSource.ARCORE_RAW_DEPTH
    val confidence = if (raw) input.rawConfidence ?: return null else null
    val minimum = if (raw) MIN_RAW_VALID_SAMPLES else MIN_FULL_VALID_SAMPLES
    val farther = stats.supportedUpperDepthM ?: return null
    if (radialPoints == null && stats.surfaceSamples.none { it.zM + support.minOutlierBandM < farther }) return null
    val nearest = radialPoints ?: nearestCoherentZSamples(stats) ?: return null
    val surfaceZ = nearest.map { it.zM }.sorted()[1]
    if (farther <= surfaceZ + support.minOutlierBandM) return null
    val ownBox = input.mapper.imagePolygonToDepthPolygon(bboxPolygon(input.geometry.bboxNorm, 0f))
    if (ownBox.size < 3) return null
    val median = stats.medianM ?: return null
    val p20 = stats.p20M ?: return null
    // The near person policy can use the median or a shifted p20. Test the actual measured statistic
    // that selected the displayed number, independently from the three nearest radial returns.
    val displaySourceZ = if (median <= p20 + PERSON_P20_MARGIN_M) median else p20
    var conflict: PersonDepthConflict? = null
    for (other in input.competingPeople) {
        val box = input.mapper.imagePolygonToDepthPolygon(bboxPolygon(other.bboxNorm, 0f))
        val interior = erodePolygonTowardCentroid(input.mapper.imagePolygonToDepthPolygon(other.polygonNorm), support.polygonErosionRatio)
        if (box.size < 3 || interior.size < 3 || nearest.any { !pointInPolygon(it.depthUv, box) }) continue
        val region = CompetingPersonRegion(depth, confidence, ownBox, box, interior, minimum)
        fun supporting(z: Float) = stats.surfaceSamples.filter {
            (!raw || it.confidence?.let { c -> c in MIN_MEASURED_SURFACE_CONFIDENCE..1f } == true) &&
                abs(it.zM - z) <= MAX_MEASURED_RANGE_SPREAD_M
        }
        val corroboration = supporting(surfaceZ)
        if (corroboration.count { !pointInPolygon(it.depthUv, box) } >= 3 ||
            !region.connectedToExclusiveInterior(nearest, surfaceZ)) continue
        conflict = PersonDepthConflict.SURFACE
        // Interpolated Full has no independent per-pixel confidence. An ambiguous nearest
        // surface cannot invalidate the separately computed Full Z or the obstacle itself.
        if (!raw) continue
        val displayPoints = supporting(displaySourceZ)
        val (inside, outside) = displayPoints.partition { pointInPolygon(it.depthUv, box) }
        if (outside.size >= 3 || inside.size < 3) continue
        // Any retained member of this statistic's depth band may connect to the rival surface.
        // Start at the target boundary, where that connection can be observed within the budget.
        val edgeFirst = inside.map { region.distanceToTargetEdgeSquared(it.depthUv) to it }.sortedBy { it.first }
        if (region.connectedToExclusiveInterior(edgeFirst.map { it.second }, displaySourceZ)) {
            return PersonDepthConflict.SURFACE_AND_DISPLAY_Z
        }
    }
    return conflict
}

private class CompetingPersonRegion(
    val depth: DepthImage16, val confidence: ConfidenceImage8?, val ownBox: List<Point2>,
    val otherBox: List<Point2>, val otherInterior: List<Point2>, val minimumExclusive: Int,
) {
    fun distanceToTargetEdgeSquared(point: Point2): Float = ownBox.indices.minOf { i ->
        val a = ownBox[i]
        val b = ownBox[(i + 1) % ownBox.size]
        val x = (point.x - a.x) * depth.width
        val y = (point.y - a.y) * depth.height
        val dx = (b.x - a.x) * depth.width
        val dy = (b.y - a.y) * depth.height
        val length2 = dx * dx + dy * dy
        val t = if (length2 == 0f) 0f else ((x * dx + y * dy) / length2).coerceIn(0f, 1f)
        (x - t * dx) * (x - t * dx) + (y - t * dy) * (y - t * dy)
    }

    /** Bounded eight-connected source cells, each admitted at its calibrated pixel center. */
    fun connectedToExclusiveInterior(seeds: List<DepthSurfaceSample>, sourceZ: Float): Boolean {
        val queue = ArrayDeque<Int>()
        val seen = HashSet<Int>()
        fun enqueue(x: Int, y: Int) {
            if (x !in 0 until depth.width || y !in 0 until depth.height) return
            val index = y * depth.width + x
            if (!seen.add(index)) return
            val z = depth.depthMetersAt(x, y) ?: return
            if (z !in support.minDepthM..support.maxDepthM || abs(z - sourceZ) > MAX_MEASURED_RANGE_SPREAD_M ||
                (confidence != null && (confidence.confidenceAt(x, y) ?: 0f) < MIN_MEASURED_SURFACE_CONFIDENCE)) return
            if (pointInPolygon(depthPixelCenter(x, y, depth.width, depth.height), otherBox)) queue.addLast(index)
        }
        var checked = 0
        for (seed in seeds) {
            enqueue(depthCellAt(seed.depthUv.x, depth.width), depthCellAt(seed.depthUv.y, depth.height))
            var exclusive = 0
            while (queue.isNotEmpty()) {
                if (checked >= support.maxSamples) return false
                checked++
                val index = queue.removeFirst()
                val x = index % depth.width
                val y = index / depth.width
                val point = depthPixelCenter(x, y, depth.width, depth.height)
                if (!pointInPolygon(point, ownBox) && pointInPolygon(point, otherInterior)) {
                    exclusive++
                    if (exclusive >= minimumExclusive) return true
                }
                for (dy in -1..1) for (dx in -1..1) enqueue(x + dx, y + dy)
            }
        }
        return false
    }
}
