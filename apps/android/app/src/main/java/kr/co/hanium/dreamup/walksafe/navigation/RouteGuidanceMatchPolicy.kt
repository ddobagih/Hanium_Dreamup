package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatchResult
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason

/** Admission only: never changes matcher scores, coordinates, measurement times or branch ownership. */
internal fun RouteCorridorMatchResult.usableForNavigation(admitUnambiguousLow: Boolean = false): Boolean =
    quality == RouteMatchQuality.HIGH || quality == RouteMatchQuality.MEDIUM ||
        (admitUnambiguousLow && quality == RouteMatchQuality.LOW &&
            (reason == RouteMatchReason.LOW_CONFIDENCE || reason == RouteMatchReason.MATCHED) &&
            segmentIndex != null && segmentIndex >= 0 &&
            matchedPoint?.let { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 } == true &&
            filteredPoint.latitude in -90.0..90.0 && filteredPoint.longitude in -180.0..180.0 &&
            geometricProgressM?.let { it.isFinite() && it >= 0.0 } == true &&
            crossTrackDistanceM?.let { it.isFinite() && it >= 0.0 } == true &&
            segmentFraction?.let { it in 0.0..1.0 } == true &&
            bearingDeg?.let { it in 0f..360f } == true && confidence in 0.0..1.0)
