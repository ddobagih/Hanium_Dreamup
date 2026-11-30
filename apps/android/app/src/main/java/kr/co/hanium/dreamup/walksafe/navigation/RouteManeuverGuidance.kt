package kr.co.hanium.dreamup.walksafe.navigation

import kotlin.math.ceil

/** A cue belongs to one installed route and one approach stage, never just its spoken text. */
data class RouteSpeechCueToken(
    val routeRevision: Long,
    val cueRevision: Long,
    val guideIndex: Int?,
    val distanceBand: Int,
    val directionOnly: Boolean = false,
    /** Installed route identity captured with this cue, in addition to its install revision. */
    val routeId: String? = null,
    /** Only explicitly non-relative sentences may omit the facing observation. */
    val requiresFacingEvidence: Boolean = true,
    val facingObservedAtElapsedRealtimeMs: Long? = null,
    val facingValidUntilElapsedRealtimeMs: Long? = null,
    /** Separate authorization; the original sensor observation and its normal lease stay intact. */
    val directionGraceEpisodeId: Long? = null,
    val directionGraceStartedAtElapsedRealtimeMs: Long? = null,
    val directionGraceDeadlineElapsedRealtimeMs: Long? = null,
    /** A short, verified maneuver in the route's frame, not the user's facing frame. */
    val isMappedTurn: Boolean = false,
    /** Directional crosswalk guidance never suppresses obstacle feedback. */
    val isCrosswalkApproach: Boolean = false,
    val isVerifiedTurnApproach: Boolean = false,
) {
    internal fun hasCurrentFacingEvidence(nowMs: Long): Boolean {
        if (!requiresFacingEvidence) return true
        val observedAt = facingObservedAtElapsedRealtimeMs ?: return false
        val validUntil = facingValidUntilElapsedRealtimeMs ?: return false
        return RouteFacingGuidance.isObservationAgeCurrent(observedAt, nowMs) && validUntil >= observedAt &&
            validUntil < Long.MAX_VALUE && nowMs <= validUntil
    }
}

/** Non-relative information belongs to the completed action, not to its facing lease. */
data class RouteInformationCueToken(
    val routeRevision: Long,
    val routeId: String,
    val actionCueRevision: Long,
    val guideIndex: Int?,
    val positionEstimateUncertain: Boolean,
)

data class RouteInformationUtterance(
    val message: String,
    val cueToken: RouteInformationCueToken,
)

internal fun routeGuidanceDistanceBand(distanceM: Int?): Int = when {
    distanceM == null -> -1
    distanceM <= 12 -> 0
    distanceM <= 30 -> 1
    distanceM <= 60 -> 2
    distanceM <= 100 -> 3
    else -> 3 + ceil(distanceM / 100.0).toInt()
}

/**
 * TMAP pedestrian Point turnType is the maneuver at that Point. Its description can also
 * describe the following LineString, so its distance must not be parsed as approach distance.
 * https://tmapapi.tmapmobility.com/webservice/docs/tmapRoutePedestrianDoc.html
 */
internal fun WalkingRouteGuidePoint.maneuverInstruction(): String? {
    ordinaryTurnClockHour()?.let { hour ->
        return when {
            hour == 6 -> "6시 방향으로 돌아가세요."
            turnClockHour != null || hour == 3 || hour == 9 -> "${hour}시 방향으로 꺾으세요."
            else -> "${hour}시 방향 길로 이동하세요."
        }
    }
    return when (turnType) {
        11 -> "직진하세요."
        125 -> "육교 진입 지점입니다."
        126 -> "지하보도 진입 지점입니다."
        128 -> "경사로 진입 지점입니다."
        218 -> "엘리베이터 진입 지점입니다."
        201 -> "목적지 근처 안내 지점입니다. 실제 목적지를 확인해 주세요."
        // Never promote unverified provider text to a movement command.
        else -> directionalCrosswalkHour()?.let { "다음 횡단보도는 ${it}시 방향입니다." }
    }
}

internal fun WalkingRouteGuidePoint.ordinaryTurnClockHour(): Int? = turnClockHour ?: when (turnType) {
    12 -> 9
    13 -> 3
    14 -> 6
    16 -> 8
    17 -> 10
    18 -> 2
    19 -> 4
    else -> null
}

/** These provider codes describe direction relative to the route, not permission to cross. */
internal fun WalkingRouteGuidePoint.directionalCrosswalkHour(): Int? = when (turnType) {
    212 -> 9
    213 -> 3
    214 -> 8
    215 -> 10
    216 -> 2
    217 -> 4
    else -> null
}

internal fun WalkingRouteGuidePoint.facilityNameKo(): String? = when (turnType) {
    125 -> "육교"
    126 -> "지하보도"
    128 -> "경사로"
    218 -> "엘리베이터"
    else -> null
}

/**
 * S08-27: the next mapped maneuver as a route overview, for when the facing is unknown and no
 * command may be executed from the current position. It has no movement imperative; ordinary
 * turns have no clock number, and a directional crossing's clock explicitly uses the route frame.
 * Provider text and other turn types give no overview.
 * nav-F7: the distance is measured along the route ("경로를 따라 Nm 가면"), never "ahead" of a
 * facing that is not known. nav-F3: a crossing marker is described with its reference notice and
 * any mapped turn, never as a crossing command or a signal judgement.
 */
internal fun WalkingRouteGuidePoint.maneuverOverview(distanceM: Int?): String? {
    facilityNameKo()?.let { facility ->
        val approach = if (distanceM != null && distanceM > 0) "경로를 따라 ${distanceM}m 가면" else "다음 안내 지점에"
        return "$approach $facility 진입 지점이 있습니다."
    }
    val maneuver = ordinaryTurnClockHour()?.let { "경로 기준 ${it}시 방향 회전이 있습니다." }
        ?: "경로는 직진으로 이어집니다.".takeIf { turnType == 11 }
    val place = if (distanceM != null && distanceM > 0) "경로를 따라 ${distanceM}m 가면 다음 안내 지점" else "다음 안내 지점"
    if (CrosswalkReferencePolicy.isCrosswalkGuide(this)) {
        if (turnType in 212..217) {
            return "${place}에서 경로 기준으로 ${maneuverInstruction()} $CROSSWALK_REFERENCE_NOTICE_KO"
        }
        val turn = maneuver?.let { if (turnType == 11) " 그 지점에서 $it" else " 그 지점에는 $it" }.orEmpty()
        return "${place}에 횡단보도가 있습니다.$turn $CROSSWALK_REFERENCE_NOTICE_KO"
    }
    maneuver ?: return null
    return if (turnType == 11) "${place}에서 $maneuver" else "${place}에는 $maneuver"
}
