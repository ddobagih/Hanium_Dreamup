package kr.co.hanium.dreamup.walksafe.depth

internal const val MAX_MEASURED_RANGE_SPREAD_M = .08f
internal const val MIN_MEASURED_SURFACE_CONFIDENCE = .55f

internal data class MeasuredSurface(val rangeM: Float, val points: List<DepthSurfaceSample>)

internal fun measuredSurfaceRange(stats: DepthStats, mapper: CoordinateMapper, pose: CameraPoseEvidence): Float? =
    measuredSurface(stats, mapper, pose)?.rangeM

/** Three-sample radial coherence for the unknown-object policy. */
internal fun nearestCoherentMeasuredRange(ranges: List<Float>): Float? {
    val sorted = ranges.filter { it.isFinite() && it in .1f..20f }.sorted()
    return sorted.indices.firstOrNull {
        it + 2 < sorted.size && sorted[it + 2] - sorted[it] <= MAX_MEASURED_RANGE_SPREAD_M
    }
        ?.let { sorted[it] }
}

/** Follow-up speech needs coherent ranges from neighboring samples on the same capture grid. */
internal fun measuredSurface(stats: DepthStats, mapper: CoordinateMapper, pose: CameraPoseEvidence): MeasuredSurface? {
    val origin = Vec3(pose.positionX, pose.positionY, pose.positionZ)
    return nearestSurfaceSamples(stats) { sample ->
        val imagePoint = mapper.depthToImage(sample.depthUv) ?: return@nearestSurfaceSamples null
        val position = pose.objectCenterInAnchor(imagePoint, sample.zM) ?: return@nearestSurfaceSamples null
        (position - origin).norm()
    }
}

/** Only an attribution test for camera Z when a camera pose is missing. Never a spoken ray range. */
internal fun nearestCoherentZSamples(stats: DepthStats): List<DepthSurfaceSample>? =
    nearestSurfaceSamples(stats) { it.zM }?.points

private fun nearestSurfaceSamples(stats: DepthStats, distance: (DepthSurfaceSample) -> Float?): MeasuredSurface? {
    val ranges = stats.surfaceSamples.mapNotNull { sample ->
        if (sample.confidence?.let { it !in MIN_MEASURED_SURFACE_CONFIDENCE..1f } == true) return@mapNotNull null
        val range = distance(sample) ?: return@mapNotNull null
        if (range !in .1f..20f) return@mapNotNull null
        (sample.gridRow to sample.gridColumn) to (sample to range)
    }.toMap()

    var nearest: MeasuredSurface? = null
    for ((cell, measured) in ranges) {
        val (row, column) = cell
        val (sample, center) = measured
        val adjacent = buildList {
            for (dy in -1..1) {
                // Adjacent rows differ by at most one column. Including that shift covers
                // both diagonals, then the original native pixel centers decide membership.
                val reach = if (dy == 0) 1 else 2
                for (dx in -reach..reach) {
                    if (dx == 0 && dy == 0) continue
                    val neighbor = ranges[(row + dy) to (column + dx)] ?: continue
                    val other = neighbor.first
                    if (adjacentSampleColumns(column, sample.rowPixels, other.gridColumn, other.rowPixels)) add(neighbor)
                }
            }
        }
        // A center with two neighbors also admits a three-cell strip across the sample grid.
        for (first in adjacent.indices) {
            for (second in first + 1 until adjacent.size) {
                val a = adjacent[first]
                val b = adjacent[second]
                val lower = minOf(center, a.second, b.second)
                val upper = maxOf(center, a.second, b.second)
                if (upper - lower <= MAX_MEASURED_RANGE_SPREAD_M && (nearest == null || lower < nearest.rangeM)) {
                    nearest = MeasuredSurface(lower, listOf(sample, a.first, b.first))
                }
            }
        }
    }
    return nearest
}
