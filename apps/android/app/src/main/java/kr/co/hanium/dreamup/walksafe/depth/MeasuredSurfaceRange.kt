package kr.co.hanium.dreamup.walksafe.depth

private const val MAX_MEASURED_RANGE_SPREAD_M = .08f

/** Three-sample radial coherence for the unknown-object policy. */
internal fun nearestCoherentMeasuredRange(ranges: List<Float>): Float? {
    val sorted = ranges.filter { it.isFinite() && it in .1f..20f }.sorted()
    return sorted.indices.firstOrNull {
        it + 2 < sorted.size && sorted[it + 2] - sorted[it] <= MAX_MEASURED_RANGE_SPREAD_M
    }
        ?.let { sorted[it] }
}

/** Follow-up speech needs coherent ranges from neighboring samples on the same capture grid. */
internal fun measuredSurfaceRange(stats: DepthStats, mapper: CoordinateMapper, pose: CameraPoseEvidence): Float? {
    val origin = Vec3(pose.positionX, pose.positionY, pose.positionZ)
    val ranges = stats.surfaceSamples.mapNotNull { sample ->
        if (sample.confidence?.let { it !in .55f..1f } == true) return@mapNotNull null
        val imagePoint = mapper.depthToImage(sample.depthUv) ?: return@mapNotNull null
        val position = pose.objectCenterInAnchor(imagePoint, sample.zM) ?: return@mapNotNull null
        val range = (position - origin).norm()
        if (range !in .1f..20f) return@mapNotNull null
        (sample.gridRow to sample.gridColumn) to range
    }.toMap()

    var nearest: Float? = null
    for ((cell, center) in ranges) {
        val (row, column) = cell
        val adjacent = buildList {
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    ranges[(row + dy) to (column + dx)]?.let(::add)
                }
            }
        }
        // A center with two neighbors also admits a three-cell strip across the sample grid.
        for (first in adjacent.indices) {
            for (second in first + 1 until adjacent.size) {
                val lower = minOf(center, adjacent[first], adjacent[second])
                val upper = maxOf(center, adjacent[first], adjacent[second])
                if (upper - lower <= MAX_MEASURED_RANGE_SPREAD_M && (nearest == null || lower < nearest)) {
                    nearest = lower
                }
            }
        }
    }
    return nearest
}
