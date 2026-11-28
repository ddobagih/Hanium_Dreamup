package kr.co.hanium.dreamup.walksafe.navigation

/**
 * S07-12 (FP-022-DETAIL-03 interim rule): stair avoidance is applied, and the user is told that no
 * other accessibility information was confirmed. A stair-free TMAP route is not a verified safe or
 * accessible route (FP-022 prohibited: TMAP alone never guarantees sidewalk state or nearby obstacles),
 * so this sentence never says "안전" or "적합". Do not apply this claim to other providers.
 */
fun routeScopeDisclosureKo(priority: String, provider: String = TMAP_WALKING_PROVIDER): String? =
    if (provider == TMAP_WALKING_PROVIDER && priority == "STAIR_AVOID") {
        "계단을 피하는 경로입니다. 보도 상태나 공사 같은 다른 접근성 정보는 확인되지 않았습니다."
    } else null

/** Spoken only after installing a route and verifying the current location. */
fun routeStartAnnouncementKo(destinationName: String?): String {
    val name = destinationName?.trim()?.takeIf { it.isNotEmpty() } ?: "목적지"
    return "${name}까지 안내를 시작합니다."
}
