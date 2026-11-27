package kr.co.hanium.dreamup.walksafe.navigation

/**
 * The origin one candidate list was measured from (S06-31): the point and the accuracy of the fix
 * that centered the search. A search fix may be up to [DestinationSearchLocationPolicy.MAX_ACCURACY_M]
 * uncertain, so the spoken distance and direction are never more precise than this origin.
 * [observedAtElapsedRealtimeMs] is when that fix was measured (elapsed realtime); null when unknown.
 */
data class DestinationSearchOrigin(
    val point: RoutePoint,
    val accuracyM: Float?,
    val observedAtElapsedRealtimeMs: Long? = null,
)

/** Age threshold for distance disclosures on the selected destination. */
internal const val DESTINATION_ORIGIN_STALE_AFTER_MS = 120_000L

/**
 * S06-31: a selected destination discloses when its search fix is over two minutes old.
 * Distances, numbers and order stay as searched. Null without a known fix time.
 */
fun destinationOriginAgeNoticeKo(origin: DestinationSearchOrigin?, nowElapsedRealtimeMs: Long?): String? {
    val observedAt = origin?.observedAtElapsedRealtimeMs ?: return null
    val now = nowElapsedRealtimeMs ?: return null
    if (observedAt < 0L || now < observedAt) return null
    return if (now - observedAt > DESTINATION_ORIGIN_STALE_AFTER_MS) {
        "검색한 지 시간이 지나 지금 거리는 달라졌을 수 있습니다."
    } else {
        null
    }
}

/** Above this origin accuracy distances are read in 100 m steps. */
internal const val DESTINATION_ORIGIN_COARSE_ACCURACY_M = 50f

/**
 * FP-022-DETAIL-01 '대략적 거리': 10 m steps under 100 m, 50 m steps under 1 km, 0.1 km above.
 * A coarse origin (> 50 m) widens every step under 1 km to 100 m (S06-31). Unknown stays unknown.
 */
fun approximateDestinationDistanceKo(distanceM: Int?, originAccuracyM: Float? = null): String {
    if (distanceM == null || distanceM < 0) return "거리 미상"
    val coarse = originAccuracyM != null && originAccuracyM.isFinite() &&
        originAccuracyM > DESTINATION_ORIGIN_COARSE_ACCURACY_M
    val step = when {
        distanceM >= 1_000 || coarse -> 100L
        distanceM < 100 -> 10L
        else -> 50L
    }
    if (distanceM < step) return "약 ${step}미터 이내"
    val rounded = ((distanceM.toLong() + step / 2) / step) * step
    if (rounded < 1_000L) return "약 ${rounded}미터"
    val tenths = (rounded + 50L) / 100L
    val kilometers = if (tenths % 10L == 0L) "${tenths / 10L}" else "${tenths / 10L}.${tenths % 10L}"
    return "약 ${kilometers}킬로미터"
}

/**
 * S06-30: a candidate's rough direction and distance with the kind of distance, so it is never taken
 * for a walking distance: "북쪽으로 직선 약 300미터". A provider radius is measured from the search
 * origin but is not guaranteed to be the geometric straight line (backend schemas.py
 * distance_source), so its own kind is named. Without a known kind the existing wording stays.
 */
fun destinationDirectionDistanceKo(
    direction: String?,
    distanceM: Int?,
    source: DestinationDistanceSource?,
    originAccuracyM: Float? = null,
): String {
    val approximate = approximateDestinationDistanceKo(distanceM, originAccuracyM)
    if (distanceM == null || distanceM < 0) return direction?.let { "$it $approximate" } ?: approximate
    return when (source) {
        DestinationDistanceSource.STRAIGHT_LINE ->
            direction?.let { "${it}으로 직선 $approximate" } ?: "직선으로 $approximate"
        DestinationDistanceSource.TMAP_RADIUS ->
            "검색 위치 기준 " + (direction?.let { "${it} 방향 반경 $approximate" } ?: "반경 $approximate") +
                ", 도보 거리는 아닙니다"
        null -> direction?.let { "$it $approximate" } ?: approximate
    }
}

/**
 * S06-7: the distance said when a candidate is chosen by voice (HOME and walking alike), on the basis
 * the confirmation screen shows: at search time, from the search origin and never a walking distance
 * (S06-30), no finer than the origin (S06-31). Null when the candidate has no distance.
 */
fun selectedDestinationDistanceSentenceKo(
    result: DestinationSearchResult,
    origin: DestinationSearchOrigin?,
    nowElapsedRealtimeMs: Long? = null,
): String? {
    val distanceM = result.distanceM?.takeIf { it >= 0 } ?: return null
    val distance = destinationDirectionDistanceKo(null, distanceM, result.distanceSource, origin?.accuracyM)
    val distanceSentence = if (result.distanceSource == DestinationDistanceSource.TMAP_RADIUS) {
        "검색 시점의 검색 위치 기준 반경 ${approximateDestinationDistanceKo(distanceM, origin?.accuracyM)}입니다. 도보 거리가 아닙니다."
    } else {
        "검색 시점 기준 $distance 거리입니다."
    }
    return listOfNotNull(
        distanceSentence,
        destinationOriginUncertaintyNoticeKo(origin),
        destinationOriginAgeNoticeKo(origin, nowElapsedRealtimeMs),
    ).joinToString(" ")
}

/**
 * S06-30: an optional distance annotation for the screen list and confirmation. The provider-radius
 * annotation is omitted in the UI; voice distance disclaimers remain unchanged. Null when unknown.
 */
fun destinationDistanceKindKo(source: DestinationDistanceSource?): String? = when (source) {
    DestinationDistanceSource.STRAIGHT_LINE -> "직선 거리"
    DestinationDistanceSource.TMAP_RADIUS -> null
    null -> null
}

/** The provider kind ("카페", "음식점>한식" → "한식"); omitted rather than cut when it is not short. */
fun destinationCategoryLabelKo(category: String?): String? {
    val last = category?.replace(WHITESPACE_RUN, " ")
        ?.split('>', '/', ';')
        ?.map(String::trim)
        ?.lastOrNull(String::isNotEmpty)
        ?: return null
    return last.takeIf { it.codePointCount(0, it.length) <= MAX_CATEGORY_LABEL_CODE_POINTS }
}

/** A coarse search fix remains disclosed in the selected destination summary. */
fun destinationOriginUncertaintyNoticeKo(origin: DestinationSearchOrigin?): String? {
    val accuracy = origin?.accuracyM ?: return null
    return if (accuracy.isFinite() && accuracy > DESTINATION_ORIGIN_COARSE_ACCURACY_M) {
        "현재 위치 오차가 커서 거리는 대략입니다."
    } else {
        null
    }
}

private val WHITESPACE_RUN = Regex("\\s+")
private const val MAX_CATEGORY_LABEL_CODE_POINTS = 20
