package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatchResult
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason

internal fun RouteCorridorMatchResult.isBranchPending(): Boolean =
    reason == RouteMatchReason.ACTIVE_BRANCH_RETAINED || reason == RouteMatchReason.BRANCH_SWITCH_PENDING

/** Admission only. Never changes the matcher's score, coordinates, time or branch ownership. */
internal fun RouteCorridorMatchResult.usableForNavigation(noCheckTest: Boolean): Boolean =
    !(noCheckTest && isBranchPending()) &&
        (quality == RouteMatchQuality.HIGH || quality == RouteMatchQuality.MEDIUM ||
            (noCheckTest && quality == RouteMatchQuality.LOW &&
                (reason == RouteMatchReason.LOW_CONFIDENCE || reason == RouteMatchReason.MATCHED) &&
                segmentIndex != null && matchedPoint != null &&
                geometricProgressM?.let { it.isFinite() && it >= 0.0 } == true &&
                crossTrackDistanceM?.let { it.isFinite() && it >= 0.0 } == true &&
                segmentFraction?.let { it.isFinite() && it in 0.0..1.0 } == true &&
                bearingDeg?.isFinite() == true))
