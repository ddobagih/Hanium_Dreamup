package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy
import kotlin.math.abs

private const val CROSSWALK_VERTEX_TOLERANCE_M = 5.0
private const val TURN_BEARING_LOOKAHEAD_M = 6.0
private const val MIN_TURN_BEARING_BASELINE_M = 4.0
private const val TURN_CODE_TOLERANCE_DEG = 25.0

/** One owned route snapshot's fixed measurements, shared by progress and bearing selection. */
internal class RouteGeometryCache(polyline: List<RoutePoint>) {
    val points = polyline.toList()
    val segments: List<RouteGeometrySegment>
    val totalM: Double

    init {
        var cumulativeM = 0.0
        segments = List((points.size - 1).coerceAtLeast(0)) { index ->
            val start = points[index]
            val end = points[index + 1]
            val lengthM = haversineMeters(start.latitude, start.longitude, end.latitude, end.longitude)
            RouteGeometrySegment(index, start, end, lengthM, cumulativeM,
                bearingDegrees(start.latitude, start.longitude, end.latitude, end.longitude))
                .also { cumulativeM += lengthM }
        }
        totalM = cumulativeM
    }

    fun matchesPoints(polyline: List<RoutePoint>): Boolean = points == polyline

    /** Like the ordinary turn selector, bind the maneuver to the ordered interior vertex.
     * A crossing code alone describes a landmark; the two legs must agree before commanding a turn. */
    fun directionalCrosswalkTurn(guide: RoutePoint, guideProgressM: Double, hour: Int): RouteDirectionalTurn? {
        if (!guideProgressM.isFinite() || segments.size < 2) return null
        var nearestDeltaM = CROSSWALK_VERTEX_TOLERANCE_M
        var vertex: RoutePoint? = null
        var vertexProgressM = 0.0
        val firstCandidate = maxOf(1, segmentIndexAt(guideProgressM - nearestDeltaM))
        for (index in firstCandidate until segments.size) {
            val outgoing = segments[index]
            val deltaM = abs(outgoing.cumulativeM - guideProgressM)
            if (outgoing.cumulativeM > guideProgressM + nearestDeltaM) break
            if (deltaM > nearestDeltaM || (vertex != null && deltaM == nearestDeltaM)) continue
            if (haversineMeters(guide.latitude, guide.longitude, outgoing.start.latitude,
                    outgoing.start.longitude) > CROSSWALK_VERTEX_TOLERANCE_M) continue
            nearestDeltaM = deltaM
            vertex = outgoing.start
            vertexProgressM = outgoing.cumulativeM
        }
        val corner = vertex ?: return null
        val before = pointAt((vertexProgressM - TURN_BEARING_LOOKAHEAD_M).coerceAtLeast(0.0))
        val after = pointAt((vertexProgressM + TURN_BEARING_LOOKAHEAD_M).coerceAtMost(totalM))
        if (haversineMeters(before.latitude, before.longitude, corner.latitude, corner.longitude) < MIN_TURN_BEARING_BASELINE_M ||
            haversineMeters(corner.latitude, corner.longitude, after.latitude, after.longitude) < MIN_TURN_BEARING_BASELINE_M
        ) return null
        val incoming = bearingDegrees(before.latitude, before.longitude, corner.latitude, corner.longitude)
        val outgoing = bearingDegrees(corner.latitude, corner.longitude, after.latitude, after.longitude)
        val turnDeg = (outgoing - incoming + 540.0) % 360.0 - 180.0
        val expectedDeg = (if (hour <= 6) hour else hour - 12) * 30.0
        if (!turnDeg.isFinite() || abs(turnDeg) < TURN_CODE_TOLERANCE_DEG ||
            abs(turnDeg - expectedDeg) > TURN_CODE_TOLERANCE_DEG
        ) return null
        return RouteDirectionalTurn(corner, vertexProgressM, outgoing.toDouble())
    }

    private fun segmentIndexAt(progressM: Double): Int {
        var first = 0
        var last = segments.lastIndex
        while (first < last) {
            val middle = (first + last) ushr 1
            val edge = segments[middle]
            if (edge.cumulativeM + edge.lengthM < progressM) first = middle + 1 else last = middle
        }
        return first
    }

    private fun pointAt(progressM: Double): RoutePoint {
        val edge = segments[segmentIndexAt(progressM)]
        if (edge.lengthM <= 0.0) return edge.start
        val fraction = ((progressM - edge.cumulativeM) / edge.lengthM).coerceIn(0.0, 1.0)
        val longitudeDelta = LocalGeodesy.wrapLongitudeDegrees(edge.end.longitude - edge.start.longitude)
        return RoutePoint(
            edge.start.latitude + (edge.end.latitude - edge.start.latitude) * fraction,
            LocalGeodesy.wrapLongitudeDegrees(edge.start.longitude + longitudeDelta * fraction),
        )
    }
}

internal data class RouteDirectionalTurn(val point: RoutePoint, val progressM: Double, val outgoingBearingDegrees: Double)

internal data class RouteGeometrySegment(
    val index: Int,
    val start: RoutePoint,
    val end: RoutePoint,
    val lengthM: Double,
    val cumulativeM: Double,
    val bearingDeg: Float,
)
