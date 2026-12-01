package kr.co.hanium.dreamup.walksafe.navigation

import kr.co.hanium.dreamup.walksafe.navigation.positioning.FilteredRoutePosition
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatchResult
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatcher
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteCorridorMatcherConfig
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteHeadingEstimate
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchQuality
import kr.co.hanium.dreamup.walksafe.navigation.positioning.RouteMatchReason
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

// Reject only grossly impossible turn-to-turn progress, not ordinary sparse fixes.
private const val MAX_IMPORTANT_TURN_EVIDENCE_SPEED_MPS = 80.0
// Declared guide distance usable for turn timing: the backend ordering/rounding noise bound.
// Larger (but still accepted) declared errors are replaced by the stored-shape position.
private const val TURN_GUIDE_DISTANCE_TOLERANCE_M = 10.0
// Smallest route progress beyond a guide that passes it (the whole margin in degraded guidance).
// S08-18-F2: the route bearing selector bounds its near-vertex hold with the same margin.
internal const val MINIMUM_GUIDE_PASSAGE_MARGIN_M = 3.0
// Provider endpoint provenance bound; distance within it does not prove a walkable connection.
internal const val MAXIMUM_ROUTE_APPROACH_DISTANCE_M = 100.0
// While recovering an unjoined departure, require both observations near the same matched leg.
private const val ROUTE_JOIN_LOCALITY_M = 8.0
// Kakao can snap across a road. This wider bound is for a straight-ahead reference only.
private const val KAKAO_DEPARTURE_SIDEWALK_MAX_OFFSET_M = 25.0
internal const val UNVERIFIED_ROUTE_JOIN_MESSAGE =
    "현재 위치에서 경로까지 안전하게 연결되는 보행로를 확인하지 못했습니다. " +
        "안전한 곳에 멈춰서 위치를 다시 확인하거나 새 경로를 요청해 주세요."
internal const val NEAR_DESTINATION_UNVERIFIED_JOIN_MESSAGE =
    "목적지 근처입니다. 안전한 보행 경로는 확인하지 못했습니다. " +
        "입구를 확인했다면 도착 확인을 선택하거나 말씀해 주세요."
// Less than one step: steps did not advance. A larger GNSS progress change is then only a claim.
private const val STATIONARY_STEP_PROGRESS_M = 0.5
private const val STATIONARY_GNSS_JUMP_MIN_M = 15.0
// S07-23: engineering default. A jump stays held while the steps do not explain it, for at most
// this long after the jump (step-counter batching); then GNSS progress is used again.
private const val STATIONARY_JUMP_HOLD_MS = 10_000L
// Used only when no recent movement was observed for a stored context (brisk walking pace).
private const val ASSUMED_CONTEXT_WALKING_SPEED_MPS = 1.5
// A just-offered cue must survive ordinary playback latency even right at a branch.
private const val MINIMUM_CONTEXT_TRAVEL_ALLOWANCE_M = 3.0
private const val WALKING_DIRECTION_FIX_AGE_MS = 3_000L
private const val WALKING_DIRECTION_LEG_WINDOW_MS = 8_000L
private const val WALKING_DIRECTION_MAX_OFFSET_M = 3.0
private const val WALKING_DIRECTION_MAX_BEARING_ERROR_DEG = 15.0
private const val WALKING_DIRECTION_TEXT = "걷고 있는 방향 기준 12시, 계속 직진하세요."
private const val COMPASSLESS_CONTINUE_TEXT = "가던 방향으로 계속 가세요."
private const val INCOMING_TURN_PREFIX = "걸어오던 방향 기준, "
internal const val WALKING_DIRECTION_GUIDANCE = "route_guidance_walking_direction"
private const val PARALLEL_SIDEWALK_MAX_OFFSET_M = 15.0
private const val PARALLEL_SIDEWALK_APPROACH_M = 18.0
private const val PARALLEL_SIDEWALK_CORNER_REFERENCE_M = 6.0
private const val PARALLEL_SIDEWALK_MOTION_WINDOW_MS = 12_000L
private const val PARALLEL_SIDEWALK_MAX_BEARING_ERROR_DEG = 30.0
private const val PARALLEL_SIDEWALK_REJOIN_STABLE_MS = 3_000L
private const val PARALLEL_SIDEWALK_STRAIGHT = "지금 걷는 방향으로, 보행로를 따라 계속 가세요."
// A small comparison band around a nominal clock's rounding boundary, not sensor accuracy.
// Keep the current measured clock; continuity and an offered nominal START may cross its edge.
// S08-18-F1: the turn sentence while the bearing is held near an unpassed guide. It is relative to
// the route, like the ordinary "경로 기준으로 ..." turn, and carries no clock or facing claim.
private const val NEAR_PENDING_TURN_PREFIX = "안내 지점 부근입니다. 경로 기준으로 "
private const val ROUTE_GUIDE_VICINITY_M = 10.0
private const val RAW_TURN_VICINITY_M = 15.0
private const val TURN_COMMAND_PROGRESS_WINDOW_M = 8.0
private const val TURN_ALIGNMENT_SETTLE_MS = 150L
private const val TURN_ALIGNMENT_MAX_SAMPLE_GAP_MS = 1_000L
private const val TURN_ALIGNMENT_MAX_ROTATION_DEG_PER_SEC = 35.0
private const val TURN_ALIGNMENT_MAX_BEARING_ERROR_DEG = 30.0
private const val TURN_ALIGNMENT_AHEAD_MARGIN_M = 4.0
private const val TURN_ALIGNMENT_FINISH_PROGRESS_M = 18.0
private const val CROSSWALK_ALIGNMENT_AHEAD_MARGIN_M = 8.0
private const val LEFT_HEADING_CORRECTION = "약간 왼쪽으로 방향을 맞춰 계속 가세요."
private const val RIGHT_HEADING_CORRECTION = "약간 오른쪽으로 방향을 맞춰 계속 가세요."
private const val BRANCH_TURN_HOLD_MS = 3_000L
private const val CROSSWALK_PASSAGE_RECHECK_MS = 8_000L
private const val CROSSWALK_PASSAGE_WITNESS_MS = 4_000L
// S07-37: an overlapping accuracy area is possible proximity, not a known entrance or arrival.
private const val POSSIBLE_DESTINATION_APPROACH = "목적지 근처일 수 있습니다. 출입구와 최종 접근을 실제로 확인해 주세요."

data class RouteNavigatorConfig(
    val arrivalRadiusM: Double = 12.0,
    val arrivalMaxAccuracyM: Float = 10f,
    val arrivalConfirmSamples: Int = 2,
    val offRouteDistanceM: Double = 35.0,
    val offRouteConfirmSamples: Int = 2,
    val maximumOffRouteSampleGapMs: Long = 10_000L,
    val guidanceIntervalMs: Long = 6_000L,
    val maximumProgressBacktrackM: Double = 8.0,
    val maximumProgressAdvanceM: Double = 80.0,
    val speechRetryIntervalMs: Long = 2_000L,
    val periodicGuidanceIntervalMs: Long = 10_000L,
    val decisionTimeoutMs: Long = 30_000L,
    val maximumArrivalSampleGapMs: Long = 10_000L,
    /**
     * S07-32 (R6, 07.txt:303/305): consecutive arrival evidence must also have lasted this long
     * (measurement time) before automatic arrival completion can begin.
     */
    val minimumArrivalDwellMs: Long = 3_000L,
    /** Base confirmation window; the Android walking composition selects three consecutive windows. */
    val directionRecheckGraceMs: Long = 1_500L,
    /** Shorter silence after a delivered clock direction; recovery/other notices keep their cadence. */
    val facingGuidanceIntervalMs: Long = 2_000L,
    val periodicFacingGuidanceIntervalMs: Long = 5_000L,
    /** Admit unambiguous LOW route guidance and use a paired 10 m guide vicinity. */
    val routeGuideVicinityEnabled: Boolean = false,
)

internal const val KAKAO_BRANCH_SWITCH_MINIMUM_COST_ADVANTAGE = 1.2

enum class RouteNavigatorUserDecision {
    REROUTE,
    LOCATION_RECHECK,
    ARRIVAL_CONFIRMATION,
}

enum class RouteDeviationChoice {
    NEW_ROUTE,
    RECHECK_LOCATION,
    END_NAVIGATION,
}

data class RouteNavigatorDecisionToken(
    val routeRevision: Long,
    val decisionRevision: Long,
    val routeId: String,
    val decision: RouteNavigatorUserDecision,
) {
    internal val isRouteCommandScopeOnly: Boolean get() = decisionRevision < 0L
}

data class RouteNavigatorUpdate(
    val instruction: String?,
    val arrived: Boolean,
    val offRoute: Boolean,
    val shouldReroute: Boolean,
    val reason: String,
    val guideIndex: Int? = null,
    val pendingUserDecision: RouteNavigatorUserDecision? = null,
    val stepProgressConsistent: Boolean? = null,
    val cancelStaleNavigationSpeech: Boolean = false,
    val speechCueToken: RouteSpeechCueToken? = null,
    val routeAlignmentDiagnostic: RouteAlignmentDiagnostic? = null,
    val directionOnly: Boolean = false,
    /** S08-34: relative angle and expression level of the facing part of this sentence. */
    val facingDiagnostic: RouteFacingSpeechDiagnostic? = null,
    /** S08-30: optional non-relative explanation, offered only after this action completes. */
    val infoUtterance: RouteInformationUtterance? = null,
    val revokedSpeechCueToken: RouteSpeechCueToken? = null,
) {
    val userDecisionRequired: Boolean
        get() = pendingUserDecision != null

    val arrivalCandidate: Boolean
        get() = pendingUserDecision == RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION
}

/** Frame-independent identity and nearest-segment evidence for the currently installed TMAP route. */
data class ActiveRouteProjection(
    val routeId: String,
    val segmentIndex: Int,
    val segmentStart: RoutePoint,
    val segmentEnd: RoutePoint,
    val distanceToRouteM: Double,
    val bearingDeg: Float,
    /** Install revision of the route this projection used; a re-installed route gets a new one. */
    val routeRevision: Long? = null,
)

/**
 * Stateful GPS route progress and reroute policy. Off-route confirmation uses successive trusted
 * fixes and subtracts reported accuracy before comparing the fix with the route corridor.
 */
class RouteNavigator(
    private val config: RouteNavigatorConfig = RouteNavigatorConfig(),
    private val allowDegradedRouteGuidance: Boolean = false,
    private val nowElapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(config.decisionTimeoutMs > 0L)
        require(config.maximumArrivalSampleGapMs > 0L)
        require(config.minimumArrivalDwellMs >= 0L)
    }
    private val routeAlignmentSelector = RouteAlignmentSelector(config.routeGuideVicinityEnabled)
    private var usesRelayBranchPolicy = false
    private var routeCorridorMatcher = newRouteCorridorMatcher(usesRelayBranchPolicy)

    private fun newRouteCorridorMatcher(relayBranchPolicy: Boolean): RouteCorridorMatcher {
        val matcherConfig = RouteCorridorMatcherConfig(
            progressSigmaM = config.maximumProgressAdvanceM.coerceAtLeast(1.0),
            allowReverseTravel = true,
            timeScaledProgressPrior = true,
        )
        return RouteCorridorMatcher(if (relayBranchPolicy) matcherConfig.copy(
            branchSwitchMinimumCostAdvantage = KAKAO_BRANCH_SWITCH_MINIMUM_COST_ADVANTAGE,
            orderedBranchContinuity = config.routeGuideVicinityEnabled,
        ) else matcherConfig)
    }

    // S07-15 (R7): the matcher's time-scaled progress prior terms above (its default speed bound, this floor).
    private val progressPriorSpeedBoundMps = RouteCorridorMatcherConfig().maximumTravelSpeedMps
    private val progressPriorFloorM = config.maximumProgressAdvanceM.coerceAtLeast(1.0)
    private var route: WalkingRoute? = null
    private var routeGeometry: RouteGeometryCache? = null
    private var routeRevision = 0L
    private var decisionRevision = 0L
    private var activeRouteId: String? = null
    private var initialRouteJoinPending = false
    private var requestedDestination: RoutePoint? = null
    private var requestedDestinationCoordinateEvidence: DestinationCoordinateEvidence? = null
    private var nextGuideIndex = 0
    private var passageConfirmationGuideIndex: Int? = null
    private var lastPassedImportantTurnProgressM: Double? = null
    private var lastPassedImportantTurnGuideProgressM: Double? = null
    private var lastPassedImportantTurnRawAtMs: Long? = null
    private var lastPassedImportantTurnFilteredAtMs: Long? = null
    private var passedImportantTurnEvidenceStage = 0
    private var passedImportantTurnEvidenceRawAtMs: Long? = null
    private var passedImportantTurnEvidenceFilteredAtMs: Long? = null
    private var passedImportantTurnBeyondUpperBoundM: Double? = null
    private var speechOnlyImportantTurnPassed = false
    private var lastGuidanceAtMs: Long? = null
    private var offRouteSampleCount = 0
    private var lastOffRouteCandidateAtMs: Long? = null
    private var lastOffRouteCandidateFilteredAtMs: Long? = null
    private var arrivalSampleCount = 0
    private var lastArrivalRawSampleAtMs: Long? = null
    private var lastArrivalFilteredSampleAtMs: Long? = null
    /** S07-32: measurement times of the first sample of the current consecutive arrival evidence. */
    private var firstArrivalRawSampleAtMs: Long? = null
    private var firstArrivalFilteredSampleAtMs: Long? = null
    private var arrivalRecheckArmed = true
    private var arrivalEvidenceStatus: String? = null
    private var kakaoTerminalApproach: TerminalApproachEvidence? = null
    private var arrivalDepartureSampleCount = 0
    private var arrivalDepartureSampleAtMs: Long? = null
    private var pendingDecision: RouteNavigatorUserDecision? = null
    private var decisionOpenedAtMs: Long? = null
    private var offRouteGuidanceSuspended = false
    private var deviationSuspectedLatched = false
    private var confirmedDeviationLatched = false
    private var locationRecheckAuthorized = false
    private var rerouteApprovedForCurrentDeviation = false
    private var progressDistanceM: Double? = null
    private var rewindGuideIndex: Int? = null
    private var rewindSampleCount = 0
    private var rewindSampleAtMs: Long? = null
    private var matchedGeometricProgressM: Double? = null
    private var latestRouteMatch: RouteCorridorMatchResult? = null
    private var latestRouteMatchUsableForGuidance = false
    // Speech-only test projection must never become accepted evidence for other consumers.
    private var latestGuidanceSourceAllowed = false
    private var latestLocationSample: RouteLocationSample? = null
    private var nearbyArrivalFixCurrent = false
    private var latestRouteMatchInputElapsedRealtimeMs: Long? = null
    private var latestRouteMatchRouteRevision: Long? = null
    private var positioningEvidenceInterrupted = false
    private var previousFilteredPosition: FilteredRoutePosition? = null
    private var latestUpdateNowMs: Long? = null
    private var latestRouteBearingDeg: Float? = null
    private var guideProgressDistancesM: List<Double?> = emptyList()
    private var directionalCrosswalkTurns: List<RouteDirectionalTurn?> = emptyList()
    private var ordinaryTurnAlignments: List<RouteDirectionalTurn?> = emptyList()
    private var turnAlignmentObservation: TurnAlignmentObservation? = null
    private var sidewalkTurnDelivery: SidewalkTurnDelivery? = null
    private var cueRevision = 0L
    private var offeredSpeechCue: RouteSpeechCueToken? = null
    private var offeredFacingMessage: String? = null
    private var offeredFacing: RouteFacingGuidanceResult? = null
    private var offeredCompletion: CompletedRouteSpeechCue? = null
    private var directionRecheckEpisode: DirectionRecheckEpisode? = null
    private var lastGoodDirection: RetainedRouteDirection? = null
    private var recoveredDirectionGracePacket: RecoveredDirectionGracePacket? = null
    private var normalDirectionGracePacket: NormalDirectionGracePacket? = null
    private var freshDirectionStartAuthorization: FreshDirectionStartAuthorization? = null
    private var firstDirectionFaultReceiptMs: Long? = null
    private var directionEpisodeSequence = 0L
    private var lastDirectionCheckedAtMs: Long? = null
    private var latestDirectionUnavailableReason: RouteCompassHeadingReason? = null
    private var lastFieldDirectionGateAtMs: Long? = null
    private var lastFieldDirectionGate: String? = null
    private var offeredDestinationNotice = false
    private var offeredGuidanceContext: RouteGuidanceContext? = null
    private val facingContinuityGate = RouteFacingContinuityGate()
    private var offeredPositionEstimateUncertain: Boolean? = null
    private var pendingSpeechCue: RouteSpeechCueToken? = null
    private var failedSpeechCue: RouteSpeechCueToken? = null
    private var completedSpeechCue: RouteSpeechCueToken? = null
    private var offeredInformationUtterance: RouteInformationUtterance? = null
    private var pendingInformationUtterance: RouteInformationUtterance? = null
    private var completedInformationActionCue: RouteSpeechCueToken? = null
    private var informationActivatedAtMs: Long? = null
    private var reservedInformationCue: RouteInformationCueToken? = null
    private var informationSpeechToCancel: RouteInformationCueToken? = null
    private var expiredContextActionSpeechToCancel = false
    private val completedSpeechCues = mutableSetOf<CompletedRouteSpeechCue>()
    private var lastDeliveredDirectionCue: CompletedRouteSpeechCue? = null
    private var routeGeometryRecovery: RouteGeometryRecoveryEpisode? = null
    private var branchRecoveryFixesRemaining = 0
    private var branchTurnValidUntilMs: Long? = null
    private var crosswalkPassage: DirectionalCrosswalkPassage? = null
    private var speechRetryNotBeforeMs: Long? = null
    private var includeRouteStartSummary = false
    private var manualGuidancePending = false
    private var reservedManualGuidance = false
    private var latestGuidanceContext: RouteGuidanceContext? = null
    private var parallelSidewalkEvidence: RouteWalkingEvidence? = null
    private var parallelSidewalkGate = "not_evaluated"
    private var parallelSidewalkOffsetM: Double? = null
    private var parallelSidewalkRemainingM: Double? = null
    private var lastStepProgressM: Double? = null
    /** S07-23: route and step progress before a stationary GNSS jump, and when it was measured. */
    private var stationaryJumpAnchor: StationaryJumpAnchor? = null
    /** S07-15: measurement time of the accepted progress passed to the matcher as its prior reference. */
    private var lastAcceptedProgress: Pair<Double, Long>? = null
    private var lastAcceptedSegmentIndex: Int? = null
    /** S07-15 (R7): the last accepted sample came after a long gap and only realigned. */
    private var realigningAfterGap = false

    @Synchronized
    fun setRoute(
        route: WalkingRoute,
        destination: RoutePoint? = null,
        origin: TrustedLocation? = null,
        destinationCoordinateEvidence: DestinationCoordinateEvidence? = null,
        /** An initial explicit route can wait for an accepted match without declaring deviation. */
        waitForInitialRouteJoin: Boolean = false,
        /** False when the installed-route output owner already announces the start and total distance. */
        announceStartSummary: Boolean = true,
    ) {
        routeRevision += 1L
        expiredContextActionSpeechToCancel = false
        // Own the installed lists so external replacements cannot leave cached measurements,
        // guides and the route shape describing different install revisions.
        val installedRoute = route.copy(
            polyline = route.polyline.toList(),
            guidePoints = route.guidePoints.toList(),
            steps = route.steps.map { it.copy(points = it.points.toList()) },
        )
        this.route = installedRoute
        initialRouteJoinPending = waitForInitialRouteJoin
        routeGeometry = RouteGeometryCache(installedRoute.polyline)
        activeRouteId = installedRoute.providerRouteId?.trim()?.takeIf(String::isNotEmpty) ?: installedRoute.localRouteFingerprint()
        requestedDestination = destination
        requestedDestinationCoordinateEvidence = destinationCoordinateEvidence
            ?.takeIf { destination != null }
            ?.let { it.copy(candidates = it.candidates.toList()) }
        routeAlignmentSelector.reset(origin)
        routeAlignmentSelector.installGeometry(requireNotNull(routeGeometry))
        nextGuideIndex = 0
        passageConfirmationGuideIndex = null
        resetPassedTurnEvidence()
        lastGuidanceAtMs = null
        lastDeliveredDirectionCue = null
        routeGeometryRecovery = null
        branchRecoveryFixesRemaining = 0
        branchTurnValidUntilMs = null
        offRouteSampleCount = 0
        lastOffRouteCandidateAtMs = null
        arrivalSampleCount = 0
        kakaoTerminalApproach = null
        arrivalRecheckArmed = true
        arrivalDepartureSampleCount = 0
        arrivalDepartureSampleAtMs = null
        resetRewindEvidence()
        updatePendingDecision(null)
        offRouteGuidanceSuspended = false
        deviationSuspectedLatched = false
        confirmedDeviationLatched = false
        locationRecheckAuthorized = false
        rerouteApprovedForCurrentDeviation = false
        progressDistanceM = null
        matchedGeometricProgressM = null
        latestRouteMatch = null
        latestRouteMatchUsableForGuidance = false
        latestGuidanceSourceAllowed = false
        latestLocationSample = null
        latestGuidanceContext = null
        positioningEvidenceInterrupted = false
        previousFilteredPosition = null
        latestUpdateNowMs = null
        val relayBranchPolicy = installedRoute.provider.isRelayWalkingRouteProvider
        if (usesRelayBranchPolicy == relayBranchPolicy) {
            routeCorridorMatcher.reset()
        } else {
            usesRelayBranchPolicy = relayBranchPolicy
            routeCorridorMatcher = newRouteCorridorMatcher(relayBranchPolicy)
        }
        latestRouteBearingDeg = null
        guideProgressDistancesM = resolveGuideProgressDistances(installedRoute)
        directionalCrosswalkTurns = if (config.routeGuideVicinityEnabled && installedRoute.summary.distanceM > 0) {
            val geometry = requireNotNull(routeGeometry)
            val scale = geometry.totalM / installedRoute.summary.distanceM
            installedRoute.guidePoints.mapIndexed { index, guide ->
                val hour = guide.directionalCrosswalkHour() ?: return@mapIndexed null
                val stationM = guideProgressDistancesM[index]?.times(scale) ?: return@mapIndexed null
                geometry.directionalCrosswalkTurn(guide.point, stationM, hour)
            }
        } else emptyList()
        ordinaryTurnAlignments = if (config.routeGuideVicinityEnabled && installedRoute.summary.distanceM > 0) {
            val geometry = requireNotNull(routeGeometry)
            val scale = geometry.totalM / installedRoute.summary.distanceM
            installedRoute.guidePoints.mapIndexed { index, guide ->
                val hour = guide.ordinaryTurnClockHour()?.takeUnless { it == 6 } ?: return@mapIndexed null
                val stationM = guideProgressDistancesM[index]?.times(scale) ?: return@mapIndexed null
                geometry.directionalCrosswalkTurn(guide.point, stationM, hour)
            }
        } else emptyList()
        turnAlignmentObservation = null
        sidewalkTurnDelivery = null
        includeRouteStartSummary = announceStartSummary && installedRoute.guidePoints.withIndex().any { (index, guide) ->
            isDepartureGuide(guide, guideProgressDistancesM.getOrNull(index))
        }
        completedSpeechCues.clear()
        resetClockSector()
        resetFacingSourceGate()
        lastStepProgressM = null
        stationaryJumpAnchor = null
        lastAcceptedProgress = null
        parallelSidewalkEvidence = null
        lastAcceptedSegmentIndex = null
        realigningAfterGap = false
        invalidateSpeechCue()
    }

    /** Only the installed destination owns these provider labels; they do not prove arrival. */
    @Synchronized
    fun destinationCoordinateEvidenceFor(destination: RoutePoint): DestinationCoordinateEvidence? {
        val installedDestination = requestedDestination ?: return null
        if (installedDestination != destination) return null
        return requestedDestinationCoordinateEvidence?.let { it.copy(candidates = it.candidates.toList()) }
    }

    @Synchronized
    fun clear() {
        routeRevision += 1L
        expiredContextActionSpeechToCancel = false
        route = null
        initialRouteJoinPending = false
        routeGeometry = null
        activeRouteId = null
        requestedDestination = null
        requestedDestinationCoordinateEvidence = null
        routeAlignmentSelector.reset()
        routeAlignmentSelector.clearGeometry()
        nextGuideIndex = 0
        resetPassedTurnEvidence()
        lastGuidanceAtMs = null
        lastDeliveredDirectionCue = null
        routeGeometryRecovery = null
        branchRecoveryFixesRemaining = 0
        branchTurnValidUntilMs = null
        offRouteSampleCount = 0
        lastOffRouteCandidateAtMs = null
        arrivalSampleCount = 0
        kakaoTerminalApproach = null
        arrivalRecheckArmed = true
        arrivalDepartureSampleCount = 0
        arrivalDepartureSampleAtMs = null
        resetRewindEvidence()
        updatePendingDecision(null)
        offRouteGuidanceSuspended = false
        deviationSuspectedLatched = false
        confirmedDeviationLatched = false
        locationRecheckAuthorized = false
        rerouteApprovedForCurrentDeviation = false
        progressDistanceM = null
        matchedGeometricProgressM = null
        latestRouteMatch = null
        latestRouteMatchUsableForGuidance = false
        latestGuidanceSourceAllowed = false
        latestLocationSample = null
        latestGuidanceContext = null
        positioningEvidenceInterrupted = false
        previousFilteredPosition = null
        latestUpdateNowMs = null
        routeCorridorMatcher.reset()
        latestRouteBearingDeg = null
        guideProgressDistancesM = emptyList()
        directionalCrosswalkTurns = emptyList()
        ordinaryTurnAlignments = emptyList()
        turnAlignmentObservation = null
        sidewalkTurnDelivery = null
        includeRouteStartSummary = false
        completedSpeechCues.clear()
        resetClockSector()
        resetFacingSourceGate()
        lastStepProgressM = null
        stationaryJumpAnchor = null
        lastAcceptedProgress = null
        parallelSidewalkEvidence = null
        lastAcceptedSegmentIndex = null
        realigningAfterGap = false
        invalidateSpeechCue()
    }

    @Synchronized
    fun currentBearingDeg(): Float? {
        if (
            initialRouteJoinPending || positioningEvidenceInterrupted ||
            (latestRouteMatch != null && !latestRouteMatchUsableForGuidance)
        ) {
            return null
        }
        val currentRoute = route ?: return null
        return latestRouteBearingDeg
            ?: currentRoute.guidePoints.getOrNull(nextGuideIndex)?.bearingDeg
            ?: currentRoute.guidePoints.firstOrNull { it.bearingDeg != null }?.bearingDeg
    }

    @Synchronized
    fun hasRoute(): Boolean = route != null

    /** Scope is the current install revision; only a new accepted position completes this wait. */
    @Synchronized
    fun isWaitingForInitialRouteJoin(): Boolean = initialRouteJoinPending

    @Synchronized
    internal fun hasCurrentDepartureSidewalkReference(nowMs: Long): Boolean =
        latestGuidanceContext?.takeIf { it.departureSidewalk }?.let { context ->
            route?.let { isGuidanceContextCurrent(it, context, nowMs) }
        } == true

    /** Latest evaluated direction is still unconfirmed, even when speech cadence hides its cue. */
    @Synchronized
    fun isDirectionRecheckPending(): Boolean = directionRecheckEpisode != null

    @Synchronized
    fun currentDirectionGraceSnapshot(): RouteDirectionGraceSnapshot? {
        val episode = directionRecheckEpisode
        val good = episode?.retained ?: lastGoodDirection
        if (episode == null && good == null) return null
        return RouteDirectionGraceSnapshot(
            mode = when {
                episode == null -> RouteDirectionGraceMode.NORMAL
                episode.lastCheckedAtMs >= episode.deadlineMs -> RouteDirectionGraceMode.PROBLEM
                episode.retained != null && episode.retentionUsable -> RouteDirectionGraceMode.GRACE_RETAINED
                else -> RouteDirectionGraceMode.RECHECK_WAIT
            },
            episodeId = episode?.id,
            onsetElapsedRealtimeMs = episode?.startedAtMs,
            deadlineElapsedRealtimeMs = episode?.deadlineMs,
            reason = latestDirectionUnavailableReason,
            retainedObservedAtElapsedRealtimeMs = good?.observation?.observedAtElapsedRealtimeMs,
            retainedSource = good?.observation?.source,
            retainedReportedHeadingAccuracyDegrees = good?.observation?.reportedHeadingAccuracyDegrees,
            authorizedCueRevision = when {
                freshDirectionStartAuthorization?.token == pendingSpeechCue -> freshDirectionStartAuthorization?.token?.cueRevision
                normalDirectionGracePacket?.token == pendingSpeechCue -> normalDirectionGracePacket?.token?.cueRevision
                recoveredDirectionGracePacket?.token == pendingSpeechCue -> recoveredDirectionGracePacket?.token?.cueRevision
                episode != null && pendingSpeechCue?.directionGraceEpisodeId == episode.id -> pendingSpeechCue?.cueRevision
                else -> null
            },
            authorizationKind = when {
                freshDirectionStartAuthorization != null -> RouteDirectionGraceAuthorization.NORMAL_FRESH_REVALIDATED
                normalDirectionGracePacket != null -> RouteDirectionGraceAuthorization.NORMAL_PENDING
                recoveredDirectionGracePacket != null -> RouteDirectionGraceAuthorization.RECOVERED_GRACE_PACKET
                episode != null && pendingSpeechCue?.directionGraceEpisodeId == episode.id ->
                    RouteDirectionGraceAuthorization.GRACE_PACKET
                else -> null
            },
            authorizationEpisodeId = normalDirectionGracePacket?.episodeId ?: recoveredDirectionGracePacket?.episodeId ?:
                pendingSpeechCue?.directionGraceEpisodeId,
            authorizationDeadlineElapsedRealtimeMs = freshDirectionStartAuthorization?.validUntilMs ?: recoveredDirectionGracePacket?.deadlineMs ?:
                episode?.deadlineMs?.takeIf { normalDirectionGracePacket != null || pendingSpeechCue?.directionGraceEpisodeId == episode.id },
            authorizationObservedAtElapsedRealtimeMs = freshDirectionStartAuthorization?.observation?.observedAtElapsedRealtimeMs,
        )
    }

    /** Fresh measured reversal is hard; loss of precision or a coarse UNKNOWN alone is soft. */
    @Synchronized
    fun hasHardInvalidatedDirectionClaim(nowMs: Long, observation: RouteFacingObservation?): Boolean {
        if (offeredSpeechCue?.isMappedTurn == true) return false
        val currentRoute = route ?: return false
        val context = latestGuidanceContext ?: return false
        if (context.routeRevision != routeRevision || nowMs < 0L || latestUpdateNowMs?.let { nowMs < it } == true) return true
        // Expired position/bearing context revokes output through the normal current-context
        // guard. It is not a measured body reversal and must not restart a sensor fault timer.
        if (!isGuidanceContextCurrent(currentRoute, context, nowMs)) return false
        if (!RouteFacingGuidance.isUsableObservation(observation, nowMs)) return false
        val measured = requireNotNull(observation)
        if (measured.magneticFieldSuspect || measured.headingTrend?.largeTurnPending == true) return false
        val comparison = (lastGoodDirection ?: directionRecheckEpisode?.retained)?.takeIf { it.matches(context) }
        val rawChange = comparison?.let {
            abs((measured.degreesTrueNorth - it.observation.degreesTrueNorth + 540.0) % 360.0 - 180.0)
        }
        if (rawChange != null && rawChange < 135.0 &&
            (facingSourceChanged(measured) || facingContinuityGate.facingSourceSwitchPending ||
                (measured.headingTrend?.let { it.sampleCount < 2 && !it.followsActualLargeTurn } == true))
        ) return false
        // Freshness was checked against the real receipt above. Judge a measured reversal at
        // its original sample time; extrapolating a fast turn must not hide that reversal.
        val fresh = RouteFacingGuidance.evaluateRaw(context.alignment.bearingDegrees, observation,
            measured.observedAtElapsedRealtimeMs,
            context.alignment.bearingUncertaintyDegrees)
        // An adjacent GOOD may update the retained comparison while an older command is still
        // playing. A real reversal must also retire that exact command, not only the latest GOOD.
        val pendingCommandReversed = offeredSpeechCue?.takeIf {
            it == pendingSpeechCue && it.requiresFacingEvidence &&
                measured.observedAtElapsedRealtimeMs > (it.facingObservedAtElapsedRealtimeMs ?: Long.MAX_VALUE)
        }?.let { offeredFacing?.commandReversedBy(fresh) == true || fresh.direction == offeredFacing?.direction?.reversed() } == true
        val previous = comparison
        val supportedLargeTurn = measured.headingTrend?.let {
            (it.followsActualLargeTurn || (it.sampleCount >= 2 && it.observedHeadingSpanDegrees <= 20.0)) &&
                previous != null && measured.observedAtElapsedRealtimeMs > previous.observation.observedAtElapsedRealtimeMs &&
                abs((it.representativeDegreesTrueNorth - previous.observation.degreesTrueNorth + 540.0) % 360.0 - 180.0) >= 60.0 - 0.000001
        } == true
        return supportedLargeTurn || pendingCommandReversed || (previous != null &&
            measured.observedAtElapsedRealtimeMs > previous.observation.observedAtElapsedRealtimeMs &&
            (fresh.direction == previous.facing.direction.reversed() || previous.facing.commandReversedBy(fresh)))
    }

    /** A sensor-only fault retires facing claims, not speech that makes no facing claim. */
    @Synchronized
    fun invalidateDirectionClaim(preserveMappedTurn: Boolean = false): Boolean {
        resetDirectionRecheckGrace()
        resetClockSector()
        if (preserveMappedTurn && offeredSpeechCue?.requiresFacingEvidence == false)
            return pendingSpeechCue?.requiresFacingEvidence != false
        invalidateSpeechCue()
        return true
    }

    /** A replaced audio actuator retires its output, while the same sensor fault keeps its age. */
    @Synchronized
    fun invalidateDirectionSpeechClaims() {
        clearDirectionSpeechAuthorizations()
        resetClockSector()
        invalidateSpeechCue()
    }

    /** The owner-admitted sensor event records time only; it never consumes samples or authorizes output. */
    @Synchronized
    fun recordFirstDirectionFaultReceipt(receivedAtMs: Long, expectedRouteRevision: Long?, isOwnerCurrent: () -> Boolean) {
        if (expectedRouteRevision != routeRevision || !isOwnerCurrent()) return
        val good = lastGoodDirection ?: return
        if (receivedAtMs < good.observation.observedAtElapsedRealtimeMs || receivedAtMs > good.normalValidUntilMs)
            return
        firstDirectionFaultReceiptMs = minOf(firstDirectionFaultReceiptMs ?: receivedAtMs, receivedAtMs)
    }

    /**
     * A sensor listener may classify loss before a later good observation replaces it. This read
     * neither consumes a confirmation sample nor changes speech/context ownership. The UI actor
     * must still evaluate the retained event through retryGuidance before changing any output.
     */
    @Synchronized
    fun hasInvalidatedDirectionClaim(nowMs: Long, facingObservation: RouteFacingObservation?): Boolean {
        val token = offeredSpeechCue ?: return false
        val offered = offeredFacing ?: return false
        val currentRoute = route ?: return false
        if (!token.requiresFacingEvidence || !offered.hasClockReference ||
            token.routeRevision != routeRevision || token.routeId == null || token.routeId != activeRouteId
        ) return false
        val context = latestGuidanceContext ?: return true
        if (!isGuidanceContextCurrent(currentRoute, context, nowMs)) return true
        val evaluated = RouteFacingGuidance.evaluate(
            context.alignment.bearingDegrees, facingObservation, nowMs,
            context.alignment.bearingUncertaintyDegrees,
        )
        // A read cannot count this sample as the second confirmation of a new source. It only
        // reports whether the actor's already accepted source can support the offered claim.
        val sourceUnconfirmed = facingObservation?.let {
            facingSourceChanged(it) || facingContinuityGate.facingSourceSwitchPending ||
                (it.sensorQuality == RouteFacingSensorQuality.CALIBRATED_WITHOUT_MOTION_CHECK &&
                    !hasConfirmedFacingDirection(evaluated)) ||
                (evaluated.clockReferenceKind == RouteClockReferenceKind.NOMINAL_TREND_CLOCK &&
                    !hasConfirmedFacingDirection(evaluated))
        } == true
        val measured = if (sourceUnconfirmed) evaluated.copy(direction = RouteFacingDirection.UNKNOWN) else evaluated
        // The original token's START lease may have elapsed while playback continues. Only the
        // new observation's actual age/precision and meaning are relevant to this loss check.
        return offered.losesEvidenceTo(measured, measured)
    }

    @Synchronized
    fun pendingUserDecision(): RouteNavigatorUserDecision? {
        expirePendingDecision()
        return pendingDecision
    }

    /** Expiring a question does not authorize recovery from its latched deviation. */
    @Synchronized
    fun canResumeAfterPositionRecovery(): Boolean = route != null && !confirmedDeviationLatched &&
        (!deviationSuspectedLatched || locationRecheckAuthorized || routeGeometryRecovery != null)

    /** An untrusted fix breaks evidence; test speech can resume only from a new actual fix. */
    @Synchronized
    fun onUntrustedLocation(): RouteNavigatorUpdate? {
        beginAutomaticPositionRecovery()
        resetDirectionRecheckGrace()
        routeAlignmentSelector.reset()
        resetRewindEvidence()
        interruptPassedTurnEvidence()
        arrivalDepartureSampleCount = 0
        arrivalDepartureSampleAtMs = null
        latestGuidanceContext = null
        parallelSidewalkEvidence = null
        sidewalkTurnDelivery = null
        turnAlignmentObservation = null
        resetClockSector()
        invalidateSpeechCue()
        offRouteSampleCount = 0
        lastOffRouteCandidateAtMs = null
        arrivalSampleCount = 0
        kakaoTerminalApproach = null
        matchedGeometricProgressM = null
        latestRouteMatch = null
        latestRouteMatchUsableForGuidance = false
        latestGuidanceSourceAllowed = false
        positioningEvidenceInterrupted = true
        nearbyArrivalFixCurrent = false
        previousFilteredPosition = null
        routeCorridorMatcher.reset()
        if (route == null) return null
        if (initialRouteJoinPending) return waitingForRouteJoinUpdate()
        if (allowDegradedRouteGuidance) {
            return RouteNavigatorUpdate(
                null, false, false, false, "location_untrusted_waiting_for_fix",
                cancelStaleNavigationSpeech = true,
            )
        }
        offRouteGuidanceSuspended = true
        locationRecheckAuthorized = false
        if (confirmedDeviationLatched) {
            updatePendingDecision(RouteNavigatorUserDecision.REROUTE)
            return deviationDecisionRequiredUpdate()
        }
        deviationSuspectedLatched = true
        updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
        return suspectedDeviationUpdate(
            reason = "location_untrusted_recheck_required",
            instruction = if (routeGeometryRecovery != null)
                "현재 위치를 다시 확인하고 있습니다. 위치가 확인되면 길 안내를 자동으로 이어갑니다."
            else "현재 위치 정확도를 신뢰할 수 없어 오래된 방향 안내를 중지했습니다. " +
                "위치 다시 확인을 선택할 때까지 다음 방향 안내를 하지 않습니다.",
        )
    }

    /**
     * Breaks evidence that must be consecutive without changing the installed route, stable
     * progress, or any suspected/confirmed deviation latch.
     */
    @Synchronized
    fun onPositioningEvidenceInterrupted() {
        branchRecoveryFixesRemaining = 0
        crosswalkPassage = null
        branchTurnValidUntilMs = null
        beginAutomaticPositionRecovery()
        resetDirectionRecheckGrace()
        routeAlignmentSelector.reset()
        resetRewindEvidence()
        interruptPassedTurnEvidence()
        arrivalDepartureSampleCount = 0
        arrivalDepartureSampleAtMs = null
        latestGuidanceContext = null
        parallelSidewalkEvidence = null
        sidewalkTurnDelivery = null
        turnAlignmentObservation = null
        resetClockSector()
        invalidateSpeechCue()
        offRouteSampleCount = 0
        lastOffRouteCandidateAtMs = null
        arrivalSampleCount = 0
        kakaoTerminalApproach = null
        if (pendingDecision == RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION) {
            updatePendingDecision(null)
        }
        latestRouteMatchUsableForGuidance = false
        latestGuidanceSourceAllowed = false
        positioningEvidenceInterrupted = true
        nearbyArrivalFixCurrent = false
        previousFilteredPosition = null
        routeCorridorMatcher.onPositioningEvidenceInterrupted()
    }

    @Synchronized
    fun pendingDecisionToken(): RouteNavigatorDecisionToken? {
        expirePendingDecision()
        val decision = pendingDecision ?: return null
        val routeId = activeRouteId ?: return null
        return RouteNavigatorDecisionToken(routeRevision, decisionRevision, routeId, decision)
    }

    @Synchronized
    fun currentRouteId(): String? = activeRouteId

    /** Speech remains reserved until its actual terminal callback retires this exact cue. */
    @Synchronized
    internal fun hasPendingInstruction(): Boolean = pendingSpeechCue != null

    @Synchronized
    internal fun hasPendingInformation(): Boolean = reservedInformationCue != null

    internal val instructionRetryIntervalMs: Long get() = config.speechRetryIntervalMs.coerceAtLeast(0L)

    @Synchronized
    fun remainingDistanceM(): Double? {
        val current = route ?: return null
        if (positioningEvidenceInterrupted || !latestRouteMatchUsableForGuidance ||
            offRouteGuidanceSuspended || pendingDecision != null) return null
        return progressDistanceM?.let { (current.summary.distanceM - it).coerceAtLeast(0.0) }
    }

    /**
     * S12-12: install revision and latest accepted matched segment for tactile route checks.
     * The segment is null unless a usable match exists for this exact route revision.
     */
    @Synchronized
    fun currentTactileRouteProgress(): TactileActiveRouteProgress {
        val match = latestRouteMatch?.takeIf {
            latestLocationSample?.navigationOnly != true &&
                route != null && !initialRouteJoinPending && !positioningEvidenceInterrupted && latestRouteMatchUsableForGuidance &&
                latestRouteMatchRouteRevision == routeRevision
        }
        return TactileActiveRouteProgress(
            routeVersion = routeRevision.takeIf { route != null },
            segmentIndex = match?.segmentIndex,
        )
    }

    /** Latest route-corridor evidence. Its filtered and matched coordinates remain separate. */
    @Synchronized
    fun currentRouteMatch(): RouteCorridorMatchResult? = latestRouteMatch

    @Synchronized
    fun currentAcceptedRouteMatchFor(
        inputElapsedRealtimeMs: Long,
    ): RouteCorridorMatchResult? {
        if (
            inputElapsedRealtimeMs < 0L ||
            latestLocationSample?.navigationOnly == true ||
            initialRouteJoinPending ||
            positioningEvidenceInterrupted ||
            !latestRouteMatchUsableForGuidance ||
            latestRouteMatchInputElapsedRealtimeMs != inputElapsedRealtimeMs ||
            latestRouteMatchRouteRevision != routeRevision
        ) return null
        return latestRouteMatch
    }

    /** Fixed, coordinate-free fields for the field log; eligibility is shared with cue selection. */
    @Synchronized
    internal fun routeTurnDecision(update: RouteNavigatorUpdate, nowMs: Long): Map<String, Any?>? {
        if (!config.routeGuideVicinityEnabled) return null
        val currentRoute = route ?: return null
        val guide = currentRoute.guidePoints.getOrNull(nextGuideIndex)
        val sample = latestLocationSample?.takeIf { latestUpdateNowMs == nowMs }
        val match = latestRouteMatch.takeIf { sample != null }
        val distanceM = if (guide != null && sample != null) sample.turnRadiusDistanceM(guide.point) else null
        val crosswalkTurn = directionalCrosswalkTurns.getOrNull(nextGuideIndex)
        val cornerDistanceM = if (crosswalkTurn != null && sample != null) sample.turnRadiusDistanceM(crosswalkTurn.point) else null
        val rawTurnDistanceM = guide?.let { sample?.rawTurnRadiusDistanceM(crosswalkTurn?.point ?: it.point) }
        val matchedTurnDistanceM = crosswalkTurn?.point?.let { vertex -> match?.matchedPoint?.let { point ->
            haversineMeters(point.latitude, point.longitude, vertex.latitude, vertex.longitude)
        } }
        val orderedTurnDistanceM = crosswalkTurn?.let { turn -> match?.geometricProgressM?.let { turn.progressM - it } }
        val context = latestGuidanceContext
        val token = update.speechCueToken ?: pendingSpeechCue
        val reason = when {
            update.reason == "mapped_turn_branch_hold" -> "retained_same_turn"
            update.reason == "crosswalk_passage_wait" || update.reason == "crosswalk_passage_recheck" -> update.reason
            update.userDecisionRequired || update.offRoute || update.arrived -> "route_safety_decision"
            initialRouteJoinPending -> "initial_route_join_pending"
            match?.isBranchPending() == true && update.reason == "guidance_branch_stabilizing" ->
                if (update.revokedSpeechCueToken?.isMappedTurn == true) "turn_hold_unverified" else "branch_change_pending"
            else -> turnPositionRejection(guide, sample, nowMs) ?: when {
                (cornerDistanceM ?: distanceM)?.insideTurnRadius() != true -> "outside_turn_radius"
                (crosswalkTurn != null || guide?.directionalCrosswalkHour() == null) &&
                    rawTurnDistanceM?.insideRawTurnRadius() != true -> "outside_raw_turn_radius"
                crosswalkTurn != null && matchedTurnDistanceM?.insideTurnRadius() != true -> "outside_matched_turn_radius"
                crosswalkTurn != null && orderedTurnDistanceM?.let { abs(it).insideTurnCommandProgressWindow() } != true ->
                    "outside_ordered_turn"
                context == null || context.instruction.guideIndex != nextGuideIndex -> "no_current_turn_context"
                context.alignment.lateralOffsetBeyondUncertainty -> "beside_route"
                !context.supportsTurnApproach() -> "turn_context_unsupported"
                token?.isCrosswalkApproach == true && context.instruction.crosswalkTurnAction -> "crosswalk_turn_selected"
                token?.isMappedTurn == true && context.instruction.directionalCrosswalkApproach -> "crosswalk_approach_selected"
                token != null -> "turn_selected"
                else -> update.reason
            }
        }
        return mapOf(
            "route_revision" to routeRevision,
            "reason" to reason,
            "mode" to update.reason,
            "guide_index" to nextGuideIndex.takeIf { guide != null },
            "turn_type" to guide?.turnType,
            "distance_m" to distanceM?.let { kotlin.math.round(it * 10.0) / 10.0 },
            "turn_vertex_distance_m" to cornerDistanceM?.let { kotlin.math.round(it * 10.0) / 10.0 },
            "raw_turn_distance_m" to rawTurnDistanceM?.let { kotlin.math.round(it * 10.0) / 10.0 },
            "raw_turn_radius_m" to RAW_TURN_VICINITY_M,
            "matched_turn_distance_m" to matchedTurnDistanceM?.let { kotlin.math.round(it * 10.0) / 10.0 },
            "ordered_turn_distance_m" to orderedTurnDistanceM?.let { kotlin.math.round(it * 10.0) / 10.0 },
            "segment_index" to match?.segmentIndex,
            "candidate_segment_index" to match?.competingSegmentIndex,
            "gate_reason" to match?.reason?.name,
            "cue_id" to token?.let { "${it.routeRevision}:${it.cueRevision}" },
        )
    }

    /** Speech readiness of a coarse raw reference, never a route-progress or arrival grant. */
    @Synchronized
    fun hasCurrentNavigationOnlyReference(nowMs: Long): Boolean {
        val sample = latestLocationSample ?: return false
        val context = latestGuidanceContext ?: return false
        return sample.navigationOnly && route != null && context.routeRevision == routeRevision &&
            !initialRouteJoinPending && !offRouteGuidanceSuspended && pendingDecision == null &&
            latestGuidanceSourceAllowed && sample.hasCurrentCoordinates(nowMs) &&
            context.rawLocation.hasCurrentCoordinates(nowMs) && context.guidanceLocation.hasCurrentCoordinates(nowMs)
    }

    /** UI callers avoid a platform-clock read when there is no coarse reference. */
    @Synchronized
    fun hasCurrentNavigationOnlyReference(elapsedRealtimeMs: () -> Long): Boolean =
        latestLocationSample?.navigationOnly == true && hasCurrentNavigationOnlyReference(elapsedRealtimeMs())

    @Synchronized
    fun currentProjection(location: TrustedLocation): ActiveRouteProjection? {
        if (
            location.navigationOnly || latestLocationSample?.navigationOnly == true ||
            initialRouteJoinPending || positioningEvidenceInterrupted ||
            (latestRouteMatch != null && !latestRouteMatchUsableForGuidance)
        ) {
            return null
        }
        val currentRoute = route ?: return null
        val routeId = activeRouteId ?: return null
        val projection = projectToRoute(
            location = location,
            route = currentRoute,
            previousDistanceFromStartM = progressDistanceM,
            maximumBacktrackM = config.maximumProgressBacktrackM,
            maximumAdvanceM = config.maximumProgressAdvanceM,
        ) ?: return null
        return ActiveRouteProjection(
            routeId = routeId,
            segmentIndex = projection.segmentIndex,
            segmentStart = projection.segmentStart,
            segmentEnd = projection.segmentEnd,
            distanceToRouteM = projection.distanceToRouteM,
            bearingDeg = projection.bearingDeg,
            routeRevision = routeRevision,
        )
    }

    @Synchronized
    fun currentInstruction(location: TrustedLocation): String? {
        val currentRoute = route ?: return null
        if (initialRouteJoinPending) return null
        if (latestGuidanceContext?.directionOnly == true) return null
        if (allowDegradedRouteGuidance) {
            if (!latestGuidanceSourceAllowed ||
                !location.hasCurrentCoordinates(latestUpdateNowMs ?: return null)
            ) return null
        } else if (
            positioningEvidenceInterrupted ||
            (latestRouteMatch != null && !latestRouteMatchUsableForGuidance)
        ) {
            return null
        }
        if (offRouteGuidanceSuspended || pendingDecision != null) return null
        latestGuidanceContext?.takeIf {
            it.instruction.destinationApproach && it.rawLocation.hasSameObservationAs(location) &&
                location.hasCurrentCoordinates(latestUpdateNowMs ?: return null)
        }?.let { return it.instruction.text }
        latestGuidanceContext?.takeIf { it.alignment.lateralOffsetBeyondUncertainty }?.let { context ->
            val instruction = context.instruction
            return instruction.text.takeIf { instruction.passageConfirmation || instruction.routeEndGapNotice }
        }
        return instructionForCurrentGuide(currentRoute, location).text
    }

    /** Reserves a current cue before dispatch; reservation is not successful delivery. */
    @Synchronized
    fun reserveInstruction(update: RouteNavigatorUpdate): Boolean {
        val token = update.speechCueToken ?: return false
        if (update.instruction == null || token != offeredSpeechCue || token == completedSpeechCue ||
            pendingSpeechCue != null
        ) return false
        if (token.routeRevision != routeRevision || token.routeId == null || token.routeId != activeRouteId ||
            !canDeliverRouteGuidance()
        ) return false
        clearInformation()
        pendingSpeechCue = token
        // Consume the request being dispatched, not a new request made during its playback.
        reservedManualGuidance = manualGuidancePending
        manualGuidancePending = false
        return true
    }

    /** A rejected, interrupted or failed utterance remains eligible after a short retry delay. */
    @Synchronized
    fun releaseInstruction(update: RouteNavigatorUpdate, failedAtMs: Long) {
        val token = update.speechCueToken ?: return
        if (token != pendingSpeechCue) return
        pendingSpeechCue = null
        recoveredDirectionGracePacket = null
        normalDirectionGracePacket = null
        freshDirectionStartAuthorization = null
        // A failed delivery did not satisfy its manual request. Preserve a newer request too.
        manualGuidancePending = manualGuidancePending || reservedManualGuidance
        reservedManualGuidance = false
        failedSpeechCue = token
        speechRetryNotBeforeMs = failedAtMs + config.speechRetryIntervalMs.coerceAtLeast(0L)
    }

    /** Queue/START guards may admit a soft episode before its queued sensor UI update runs. */
    @Synchronized
    fun prepareRetainedDirectionStart(
        update: RouteNavigatorUpdate,
        nowMs: Long,
        observation: RouteFacingObservation?,
    ): Boolean {
        val token = update.speechCueToken ?: return false
        if (token != offeredSpeechCue || token != pendingSpeechCue || !token.requiresFacingEvidence ||
            hasHardInvalidatedDirectionClaim(nowMs, observation)
        ) return false
        retryGuidance(nowMs, observation)
        return token == offeredSpeechCue && token == pendingSpeechCue && directionRecheckEpisode?.let {
            nowMs < it.deadlineMs && it.retained?.facingFor(currentGuidanceContext(nowMs) ?: return false) != null
        } == true
    }

    /** A new actual GOOD can authorize this exact NORMAL packet without changing its old lease. */
    @Synchronized
    fun prepareFreshDirectionStart(update: RouteNavigatorUpdate, nowMs: Long, observation: RouteFacingObservation?): Boolean {
        val token = update.speechCueToken ?: return false
        if (token != pendingSpeechCue || token != offeredSpeechCue || token == failedSpeechCue ||
            token == completedSpeechCue || !token.requiresFacingEvidence || token.directionGraceEpisodeId != null ||
            directionRecheckEpisode != null || firstDirectionFaultReceiptMs != null ||
            !RouteFacingGuidance.isUsableObservation(observation, nowMs) ||
            requireNotNull(observation).observedAtElapsedRealtimeMs <= (token.facingObservedAtElapsedRealtimeMs ?: Long.MAX_VALUE) ||
            hasHardInvalidatedDirectionClaim(nowMs, observation)
        ) return false
        val current = currentGuidanceContext(nowMs) ?: return false
        if (!offeredContextStillSupports(current)) return false
        val fresh = gateFacingSource(RouteFacingGuidance.evaluate(current.alignment.bearingDegrees,
            observation, nowMs, current.alignment.bearingUncertaintyDegrees), observation)
        if (!fresh.hasClockReference || offeredFacing?.fullySupportedBy(fresh) != true) return false
        freshDirectionStartAuthorization = FreshDirectionStartAuthorization(token, observation, nowMs,
            requireNotNull(RouteFacingGuidance.observationValidUntilElapsedRealtimeMs(observation, nowMs)))
        return true
    }

    /** A sensor START rejection may issue a new GRACE packet; a real transport failure keeps backoff. */
    @Synchronized
    fun releaseInstructionAfterDirectionStartRejection(update: RouteNavigatorUpdate, failedAtMs: Long) {
        val token = update.speechCueToken ?: return
        if (token != pendingSpeechCue) return
        val mayRetryRetained = directionRecheckEpisode?.let {
            failedAtMs < it.deadlineMs && it.retained != null
        } == true
        releaseInstruction(update, failedAtMs)
        if (mayRetryRetained && failedSpeechCue == token) speechRetryNotBeforeMs = null
    }

    /** Only the actual terminal completion consumes a cue, never an enqueue result. */
    @Synchronized
    fun isInstructionCompletionCurrent(update: RouteNavigatorUpdate, nowMs: Long): Boolean {
        val token = update.speechCueToken ?: return false
        if (token != pendingSpeechCue || token != offeredSpeechCue || token == failedSpeechCue ||
            token == completedSpeechCue || token.routeRevision != routeRevision || token.routeId != activeRouteId ||
            !canDeliverRouteGuidance()
        ) return false
        if (token.isMappedTurn && branchTurnValidUntilMs?.let { nowMs >= it } == true) return false
        if (offeredCompletion?.turnAlignment == true)
            return currentGuidanceContext(nowMs)?.let(::turnAlignmentPlaybackTarget) != null
        if (offeredCompletion?.walkingDirection == true) return currentGuidanceContext(nowMs)
            ?.hasCurrentWalkingDirection(nowMs) == true
        if (offeredCompletion?.parallelSidewalk == true)
            return currentGuidanceContext(nowMs)?.let(::offeredContextStillSupports) == true
        return !token.requiresFacingEvidence || (directionRecheckEpisode?.let { nowMs < it.deadlineMs } != false &&
            routeGeometryRecovery?.let { nowMs < it.deadlineMs } != false)
    }

    /** Only the actual terminal completion consumes a cue, never an enqueue result. */
    @Synchronized
    fun acknowledgeInstruction(update: RouteNavigatorUpdate, spokenAtMs: Long) {
        if (update.instruction == null) return
        val token = update.speechCueToken ?: run {
            lastGuidanceAtMs = spokenAtMs
            return
        }
        if (token != offeredSpeechCue || token == failedSpeechCue || token == completedSpeechCue ||
            token.routeRevision != routeRevision || token.routeId == null || token.routeId != activeRouteId ||
            !canDeliverRouteGuidance()
        ) return
        if (token.isMappedTurn && branchTurnValidUntilMs?.let { spokenAtMs >= it } == true) return
        if (offeredCompletion?.walkingDirection == true &&
            currentGuidanceContext(spokenAtMs)?.hasCurrentWalkingDirection(spokenAtMs) != true
        ) return
        if (offeredCompletion?.parallelSidewalk == true &&
            currentGuidanceContext(spokenAtMs)?.let(::offeredContextStillSupports) != true
        ) return
        // DONE is delivery, never a measurement or an extension of the sensor grace.
        if (token.requiresFacingEvidence && (directionRecheckEpisode?.let { spokenAtMs >= it.deadlineMs } == true ||
                routeGeometryRecovery?.let { spokenAtMs >= it.deadlineMs } == true)
        ) return
        // Only a matching reserved action can enable its captured information. An enqueue,
        // rejected ACK or a late completion from an old action cannot enable another cue.
        if (pendingSpeechCue == token) {
            pendingInformationUtterance = offeredInformationUtterance
            completedInformationActionCue = token.takeIf { pendingInformationUtterance != null }
            informationActivatedAtMs = spokenAtMs.takeIf { pendingInformationUtterance != null }
            reservedInformationCue = null
        }
        val completedCue = offeredCompletion ?: return
        if (pendingSpeechCue == token && offeredGuidanceContext?.instruction?.sidewalkCorner == true &&
            !completedCue.turnAlignment
        ) token.guideIndex?.let { sidewalkTurnDelivery = SidewalkTurnDelivery(it, spokenAtMs) }
        completedSpeechCue = token
        completedSpeechCues += completedCue
        lastDeliveredDirectionCue = completedCue
        if (pendingSpeechCue == token) {
            pendingSpeechCue = null
            recoveredDirectionGracePacket = null
            normalDirectionGracePacket = null
            freshDirectionStartAuthorization = null
            reservedManualGuidance = false
        }
        speechRetryNotBeforeMs = null
        lastGuidanceAtMs = spokenAtMs
        if (!token.directionOnly) includeRouteStartSummary = false
    }

    /** One attempt after action completion; rejected or interrupted information is never retried. */
    @Synchronized
    fun reserveInformation(information: RouteInformationUtterance, nowMs: Long): Boolean {
        if (pendingInformationUtterance != information || reservedInformationCue != null) return false
        if (!isInformationCurrent(information, nowMs)) {
            finishInformation(information)
            return false
        }
        reservedInformationCue = information.cueToken
        return true
    }

    /** Route/location/notice evidence remains required, independently of the action's facing age. */
    @Synchronized
    fun isInformationCurrent(information: RouteInformationUtterance, nowMs: Long): Boolean {
        if (pendingInformationUtterance != information) return false
        val token = information.cueToken
        val action = completedInformationActionCue ?: return false
        val activatedAt = informationActivatedAtMs ?: return false
        if (activatedAt < 0L || nowMs < activatedAt || token.routeRevision != routeRevision || token.routeId != activeRouteId ||
            token.routeRevision != action.routeRevision || token.routeId != action.routeId ||
            token.actionCueRevision != action.cueRevision || token.guideIndex != action.guideIndex ||
            action.directionOnly
        ) return false
        val context = currentGuidanceContext(nowMs) ?: return false
        return !context.directionOnly && context.instruction.guideIndex == token.guideIndex &&
            context.positionEstimateUncertain == token.positionEstimateUncertain
    }

    /** Completion, suppression and cancellation all consume only this optional information. */
    @Synchronized
    fun finishInformation(information: RouteInformationUtterance) {
        if (informationSpeechToCancel == information.cueToken) informationSpeechToCancel = null
        if (pendingInformationUtterance == information) clearInformation()
    }

    private fun clearInformation(cancelSpeech: Boolean = false) {
        if (cancelSpeech && reservedInformationCue != null) informationSpeechToCancel = reservedInformationCue
        pendingInformationUtterance = null
        completedInformationActionCue = null
        informationActivatedAtMs = null
        reservedInformationCue = null
    }

    /** Canonical invalidation alone cannot stop ACTION/INFO that already entered native TTS. */
    private fun RouteNavigatorUpdate.withInformationCancellation(): RouteNavigatorUpdate {
        if (informationSpeechToCancel == null && !expiredContextActionSpeechToCancel) return this
        informationSpeechToCancel = null
        expiredContextActionSpeechToCancel = false
        return copy(cancelStaleNavigationSpeech = true)
    }

    private fun informationCancellationUpdateOrNull(): RouteNavigatorUpdate? {
        if (informationSpeechToCancel == null && !expiredContextActionSpeechToCancel) return null
        val reason = if (expiredContextActionSpeechToCancel) "stale_route_context" else "stale_information_context"
        return RouteNavigatorUpdate(null, false, confirmedDeviationLatched, false,
            reason).withInformationCancellation()
    }

    @Synchronized
    fun acknowledgeCurrentInstruction(spokenAtMs: Long) {
        if (route == null || initialRouteJoinPending || offRouteGuidanceSuspended ||
            (allowDegradedRouteGuidance && !latestGuidanceSourceAllowed) ||
            (!allowDegradedRouteGuidance && positioningEvidenceInterrupted)
        ) return
        lastGuidanceAtMs = spokenAtMs
    }

    private fun canDeliverRouteGuidance(): Boolean =
        (!initialRouteJoinPending || latestGuidanceContext?.departureSidewalk == true) &&
            ((latestGuidanceSourceAllowed && (allowDegradedRouteGuidance || !positioningEvidenceInterrupted)) ||
                latestGuidanceContext?.directionOnly == true ||
                (branchTurnValidUntilMs != null && pendingSpeechCue?.isMappedTurn == true && !positioningEvidenceInterrupted)) &&
            !offRouteGuidanceSuspended && pendingDecision == null

    /** The output owner must call this with fresh sensor evidence immediately before playback. */
    @Synchronized
    fun isInstructionStartContextCurrent(update: RouteNavigatorUpdate, nowMs: Long): Boolean {
        val token = update.speechCueToken ?: return false
        // A retained crossing reference can finish, but cannot begin on a tentative match.
        if (token.isCrosswalkApproach && branchTurnValidUntilMs != null) return false
        return token == pendingSpeechCue && token == offeredSpeechCue &&
            currentGuidanceContext(nowMs)?.let {
                offeredContextStillSupports(it) &&
                    (offeredCompletion?.walkingDirection != true || it.hasCurrentWalkingDirection(nowMs))
            } == true
    }

    /** Live direction/ownership checks also used after START; spoken distance is checked separately. */
    @Synchronized
    fun isInstructionCurrent(
        update: RouteNavigatorUpdate,
        nowMs: Long,
        facingObservation: RouteFacingObservation?,
    ): Boolean {
        val token = update.speechCueToken ?: return false
        if (token != offeredSpeechCue || token == failedSpeechCue || token == completedSpeechCue ||
            token.routeRevision != routeRevision || token.routeId == null || token.routeId != activeRouteId
        ) return false
        if (offeredCompletion?.turnAlignment == true) {
            val context = currentGuidanceContext(nowMs) ?: return false
            return turnAlignmentPlaybackSupported(context, token, facingObservation, nowMs)
        }
        if (
            !(token.hasCurrentFacingEvidence(nowMs) || hasCurrentNormalDirectionGracePacket(token, nowMs) ||
                hasCurrentDirectionGrace(token, nowMs) ||
                hasRecoveredDirectionGracePacket(token, nowMs) || hasFreshDirectionStartAuthorization(token, nowMs))
        ) return false
        val context = currentGuidanceContext(nowMs) ?: return false
        if (offeredCompletion?.walkingDirection == true) return context.hasCurrentWalkingDirection(nowMs) &&
            (if (route?.provider == KAKAO_WALKING_PROVIDER) compassUnavailable(facingObservation, nowMs)
            else !RouteFacingGuidance.isUsableObservation(facingObservation, nowMs))
        if (offeredCompletion?.compasslessTurnExit == true) return supportsCompasslessTurnExit(context)
        if (offeredCompletion?.incomingTurn == true)
            return token.guideIndex?.let { supportsIncomingTurnCompletion(context, it) } == true
        if (context.instruction.parallelSidewalk) return !token.requiresFacingEvidence && offeredContextStillSupports(context)
        // The mapped maneuver makes no claim about the user's facing, but is still an action.
        if (token.isMappedTurn) return !token.requiresFacingEvidence && offeredContextStillSupports(context)
        // This sentence has no relative direction or movement claim. All route, decision,
        // location-age and context checks above still apply; compass rotation cannot falsify it.
        if (context.instruction.destinationNotice) return offeredDestinationNotice
        if (context.instruction.passageConfirmation) {
            return !token.requiresFacingEvidence && offeredFacing == null && !offeredDestinationNotice
        }
        if (context.supportsTurnApproach()) {
            return !token.requiresFacingEvidence && offeredContextStillSupports(context)
        }
        // A missing compass sample does not invalidate a directionless cue. If a real
        // sample is supplied, keep the recovery check below so a usable clock can replace it.
        if (!token.requiresFacingEvidence && facingObservation == null) return true
        if (offeredHeadingCorrection() && !context.supportsStraightHeadingCorrection()) return false
        if (hasFreshDirectionStartAuthorization(token, nowMs)) {
            // A proof is never a cached permission to START against a newer BAD or different cue.
            if (!offeredContextStillSupports(context) || hasHardInvalidatedDirectionClaim(nowMs, facingObservation) ||
                !RouteFacingGuidance.isUsableObservation(facingObservation, nowMs) ||
                requireNotNull(facingObservation).observedAtElapsedRealtimeMs <
                    requireNotNull(freshDirectionStartAuthorization).observation.observedAtElapsedRealtimeMs
            ) return false
            val live = gateFacingSource(RouteFacingGuidance.evaluate(context.alignment.bearingDegrees,
                facingObservation, nowMs, context.alignment.bearingUncertaintyDegrees), facingObservation)
            return live.hasClockReference && offeredFacing?.fullySupportedBy(live) == true
        }
        if (hasCurrentNormalDirectionGracePacket(token, nowMs)) {
            if (hasHardInvalidatedDirectionClaim(nowMs, facingObservation)) return false
            val live = gateFacingSource(RouteFacingGuidance.evaluate(context.alignment.bearingDegrees,
                facingObservation, nowMs, context.alignment.bearingUncertaintyDegrees), facingObservation)
            val cached = normalDirectionGracePacket?.retained?.facingFor(context) ?: return false
            return offeredFacing?.fullySupportedBy(
                if (live.hasClockReference && !live.isWeakerNominalClockFor(offeredFacing)) live else cached) == true
        }
        if (hasRecoveredDirectionGracePacket(token, nowMs)) {
            val live = gateFacingSource(RouteFacingGuidance.evaluate(context.alignment.bearingDegrees,
                facingObservation, nowMs, context.alignment.bearingUncertaintyDegrees), facingObservation)
            return !hasHardInvalidatedDirectionClaim(nowMs, facingObservation) &&
                recoveredDirectionGracePacket?.retained?.matches(context) == true &&
                live.hasClockReference && offeredFacing?.fullySupportedBy(live) == true
        }
        if (token.directionGraceEpisodeId != null) {
            if (hasHardInvalidatedDirectionClaim(nowMs, facingObservation)) return false
            val live = gateFacingSource(RouteFacingGuidance.evaluate(context.alignment.bearingDegrees,
                facingObservation, nowMs, context.alignment.bearingUncertaintyDegrees), facingObservation)
            val cached = directionRecheckEpisode?.retained?.facingFor(context) ?: return false
            return hasCurrentDirectionGrace(token, nowMs) &&
                offeredFacing?.fullySupportedBy(
                    if (live.hasClockReference && !live.isWeakerNominalClockFor(offeredFacing)) live else cached) == true
        }
        val current = stabilizeClockSector(
            gateFacingSource(
                RouteFacingGuidance.evaluate(
                    context.alignment.bearingDegrees, facingObservation, nowMs,
                    context.alignment.bearingUncertaintyDegrees,
                ),
                facingObservation,
            ),
            facingObservation,
        )
        // Keep the measured classification to reject an obsolete recovery context. A direction
        // recheck is no longer current once a precise clock is available. An approximate nominal
        // number also accepts a tiny rounding-boundary change against its original offered angle.
        return offeredFacing?.let {
            val pendingTurn = context.alignment.diagnostic.reason == RouteAlignmentReason.TURN_PASSAGE_PENDING
            it.direction == current.direction && when {
                pendingTurn -> it.clockHour == null || it.clockHour == current.clockHour
                it.clockRange != null -> it.rangeCovers(current)
                else -> (it.clockHour == current.clockHour && current.clockRange == null) ||
                    it.sharesNominalClockBoundaryWith(current)
            }
        } == true
    }

    @Synchronized
    fun approveReroute(): RouteNavigatorUpdate =
        selectDeviationChoice(RouteDeviationChoice.NEW_ROUTE)

    @Synchronized
    fun selectDeviationChoice(choice: RouteDeviationChoice): RouteNavigatorUpdate {
        expirePendingDecision()
        if (route == null) {
            return RouteNavigatorUpdate(null, false, false, false, "reroute_decision_missing")
        }
        if (initialRouteJoinPending) return selectInitialJoinRecovery(choice)
        return when (choice) {
            RouteDeviationChoice.NEW_ROUTE -> {
                if (!confirmedDeviationLatched || pendingDecision != RouteNavigatorUserDecision.REROUTE) {
                    return RouteNavigatorUpdate(null, false, false, false, "reroute_decision_missing")
                }
                updatePendingDecision(null)
                rerouteApprovedForCurrentDeviation = true
                RouteNavigatorUpdate(
                    instruction = "사용자 선택으로 새 경로를 찾습니다.",
                    arrived = false,
                    offRoute = true,
                    shouldReroute = true,
                    reason = "off_route_reroute_approved",
                )
            }
            RouteDeviationChoice.RECHECK_LOCATION -> {
                if (
                    !confirmedDeviationLatched &&
                    deviationSuspectedLatched &&
                    pendingDecision == RouteNavigatorUserDecision.LOCATION_RECHECK
                ) {
                    offRouteSampleCount = 0
                    locationRecheckAuthorized = true
                    // R5: the user's recheck ends an unresolved stationary-jump hold.
                    stationaryJumpAnchor = null
                    updatePendingDecision(null)
                    return RouteNavigatorUpdate(
                        instruction = "현재 위치를 다시 확인합니다. 새 위치가 정상일 때만 방향 안내를 재개합니다.",
                        arrived = false,
                        offRoute = false,
                        shouldReroute = false,
                        reason = "off_route_location_recheck_requested",
                    )
                }
                if (!confirmedDeviationLatched || pendingDecision != RouteNavigatorUserDecision.REROUTE) {
                    return RouteNavigatorUpdate(null, false, false, false, "reroute_decision_missing")
                }
                rerouteApprovedForCurrentDeviation = false
                decisionRevision += 1L
                RouteNavigatorUpdate(
                    instruction = "현재 위치를 다시 확인합니다. 기존 경로는 자동으로 재개하지 않습니다.",
                    arrived = false,
                    offRoute = true,
                    shouldReroute = false,
                    reason = "off_route_location_recheck_requested",
                    pendingUserDecision = RouteNavigatorUserDecision.REROUTE,
                )
            }
            RouteDeviationChoice.END_NAVIGATION -> {
                if (!confirmedDeviationLatched || pendingDecision != RouteNavigatorUserDecision.REROUTE) {
                    return RouteNavigatorUpdate(null, false, false, false, "reroute_decision_missing")
                }
                clear()
                RouteNavigatorUpdate(
                    instruction = "사용자 선택으로 길안내를 종료합니다.",
                    arrived = false,
                    offRoute = true,
                    shouldReroute = false,
                    reason = "off_route_navigation_ended",
                )
            }
        }
    }

    private fun selectInitialJoinRecovery(choice: RouteDeviationChoice): RouteNavigatorUpdate {
        if (pendingDecision != RouteNavigatorUserDecision.REROUTE) {
            return RouteNavigatorUpdate(null, false, false, false, "reroute_decision_missing")
        }
        updatePendingDecision(null)
        return when (choice) {
            RouteDeviationChoice.NEW_ROUTE -> {
                rerouteApprovedForCurrentDeviation = true
                RouteNavigatorUpdate("현재 위치에서 새 보행 경로를 찾습니다.", false, false, true,
                    "initial_join_reroute_approved")
            }
            RouteDeviationChoice.RECHECK_LOCATION -> {
                onPositioningEvidenceInterrupted()
                RouteNavigatorUpdate("현재 위치를 다시 확인합니다. 연결이 확인될 때까지 안전한 곳에서 기다려 주세요.",
                    false, false, false, "initial_join_location_recheck_requested")
            }
            RouteDeviationChoice.END_NAVIGATION -> {
                clear()
                RouteNavigatorUpdate("사용자 선택으로 길안내를 종료합니다.", false, false, false,
                    "off_route_navigation_ended")
            }
        }
    }

    @Synchronized
    fun selectDeviationChoice(
        choice: RouteDeviationChoice,
        expectedToken: RouteNavigatorDecisionToken,
    ): RouteNavigatorUpdate {
        if (pendingDecisionToken() != expectedToken) {
            return RouteNavigatorUpdate(
                null, false, confirmedDeviationLatched, false, "route_decision_stale",
                pendingUserDecision = pendingDecision,
            )
        }
        return selectDeviationChoice(choice)
    }

    @Synchronized
    fun rerouteRequestFailed(): RouteNavigatorUpdate? {
        if (initialRouteJoinPending && rerouteApprovedForCurrentDeviation) {
            rerouteApprovedForCurrentDeviation = false
            return waitingForRouteJoinUpdate(offerRecoveryChoices = true)
        }
        if (route == null || !confirmedDeviationLatched) return null
        rerouteApprovedForCurrentDeviation = false
        updatePendingDecision(RouteNavigatorUserDecision.REROUTE)
        return deviationDecisionRequiredUpdate()
    }

    /** Read-only preflight: explicit requests cannot replace precise consecutive arrival evidence. */
    @Synchronized
    fun canCompleteDetectedArrival(expectedToken: RouteNavigatorDecisionToken): Boolean {
        val openedAt = decisionOpenedAtMs ?: return false
        val now = nowElapsedRealtimeMs()
        val routeId = activeRouteId ?: return false
        return route?.let { !hasUnpassedProtectedGuide(it) } == true && pendingDecision == RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION &&
            expectedToken == RouteNavigatorDecisionToken(routeRevision, decisionRevision, routeId, RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION) &&
            now >= openedAt && now - openedAt < config.decisionTimeoutMs &&
            arrivalSampleCount >= config.arrivalConfirmSamples.coerceAtLeast(1) &&
            arrivalDwellMs() >= config.minimumArrivalDwellMs
    }

    @Synchronized
    fun completeDetectedArrival(
        expectedToken: RouteNavigatorDecisionToken,
        beforeCommit: () -> Boolean = { true },
    ): RouteNavigatorUpdate {
        if (!canCompleteDetectedArrival(expectedToken) || !beforeCommit()) return staleArrivalDecisionUpdate()
        // beforeCommit is memory-only ownership retirement. Do not re-expire the accepted evidence.
        return clearAndCompleteArrival()
    }

    @Synchronized
    fun confirmArrival(): RouteNavigatorUpdate {
        expirePendingDecision()
        if (route?.let(::hasUnpassedProtectedGuide) != false || pendingDecision != RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION) {
            return RouteNavigatorUpdate(null, false, false, false, "arrival_confirmation_missing")
        }
        return clearAndCompleteArrival()
    }

    @Synchronized
    internal fun arrivalAnnouncement(userConfirmed: Boolean = false): String = when {
        route?.provider?.isRelayWalkingRouteProvider == true ->
            "안내 경로의 끝에 도착했습니다. 실제 목적지 입구는 주변에서 확인해 주세요. 안내를 종료합니다."
        userConfirmed -> "도착을 확인했습니다. 안내를 종료합니다."
        else -> "도착했습니다. 안내를 종료합니다"
    }

    private fun WalkingRoute.arrivalTarget(): RoutePoint? =
        if (provider.isRelayWalkingRouteProvider) polyline.lastOrNull() else requestedDestination

    private fun clearAndCompleteArrival(): RouteNavigatorUpdate {
        val announcement = arrivalAnnouncement()
        clear()
        return RouteNavigatorUpdate(
            instruction = announcement,
            arrived = true,
            offRoute = false,
            shouldReroute = false,
            reason = "arrival_confirmed",
        )
    }

    @Synchronized
    fun confirmArrival(expectedToken: RouteNavigatorDecisionToken): RouteNavigatorUpdate {
        if (pendingDecisionToken() != expectedToken) {
            return staleArrivalDecisionUpdate()
        }
        return confirmArrival()
    }

    @Synchronized
    fun rejectArrival(): RouteNavigatorUpdate {
        expirePendingDecision()
        if (route == null || pendingDecision != RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION) {
            return RouteNavigatorUpdate(null, false, false, false, "arrival_confirmation_missing")
        }
        updatePendingDecision(null)
        arrivalSampleCount = 0
        arrivalRecheckArmed = false
        arrivalDepartureSampleCount = 0
        arrivalDepartureSampleAtMs = null
        return RouteNavigatorUpdate(
            instruction = "도착하지 않은 것으로 확인했습니다. 현재 경로를 유지합니다.",
            arrived = false,
            offRoute = false,
            shouldReroute = false,
            reason = "arrival_rejected_route_retained",
        )
    }

    @Synchronized
    fun rejectArrival(expectedToken: RouteNavigatorDecisionToken): RouteNavigatorUpdate {
        if (pendingDecisionToken() != expectedToken) {
            return staleArrivalDecisionUpdate()
        }
        return rejectArrival()
    }

    /** Legacy state query: a spoken arrival request never creates or replaces arrival evidence. */
    @Synchronized
    fun requestArrivalConfirmation(nowMs: Long): RouteNavigatorUpdate {
        expirePendingDecision()
        if (initialRouteJoinPending) return waitingForRouteJoinUpdate(nowMs = nowMs)
        val currentRoute = route
        if (currentRoute == null || allowDegradedRouteGuidance || pendingDecision != null ||
            confirmedDeviationLatched || deviationSuspectedLatched || offRouteGuidanceSuspended
        ) {
            return RouteNavigatorUpdate(
                null, false, confirmedDeviationLatched, false, "arrival_request_unavailable",
                pendingUserDecision = pendingDecision,
            )
        }
        val sample = latestLocationSample?.takeIf {
            !positioningEvidenceInterrupted && latestUpdateNowMs?.let { nowMs >= it } == true &&
                it.hasCurrentCoordinates(nowMs)
        } ?: return RouteNavigatorUpdate(
            instruction = "현재 위치를 확인하고 있습니다. 위치가 확인되면 도착 여부를 자동으로 판단합니다.",
            arrived = false,
            offRoute = false,
            shouldReroute = false,
            reason = "arrival_request_location_unavailable",
        )
        val destination = currentRoute.arrivalTarget() ?: currentRoute.polyline.last()
        val arrivalLabel = if (currentRoute.provider.isRelayWalkingRouteProvider) "안내 종점" else "목적지"
        if (!sample.possiblyNearDestination(destination, config.arrivalRadiusM)) {
            return RouteNavigatorUpdate(
                instruction = "현재 위치가 $arrivalLabel 근처로 확인되지 않았습니다.",
                arrived = false,
                offRoute = false,
                shouldReroute = false,
                reason = "arrival_request_not_near_destination",
            )
        }
        return RouteNavigatorUpdate(
            instruction = "$arrivalLabel 근처입니다. 위치가 확인되면 도착 안내 후 길안내를 자동으로 종료합니다.",
            arrived = false,
            offRoute = false,
            shouldReroute = false,
            reason = "arrival_waiting_for_trusted_evidence",
        )
    }

    @Synchronized
    fun update(
        location: TrustedLocation,
        nowMs: Long,
        requestInFlight: Boolean,
        stepProgressM: Double? = null,
    ): RouteNavigatorUpdate = update(location, nowMs, requestInFlight, stepProgressM, facingObservation = null)

    @Synchronized
    fun update(
        location: TrustedLocation,
        nowMs: Long,
        requestInFlight: Boolean,
        stepProgressM: Double? = null,
        facingObservation: RouteFacingObservation?,
        /** S08-8: why the compass gave no usable observation, for the spoken recovery step. */
        facingUnavailableReason: RouteCompassHeadingReason? = null,
    ): RouteNavigatorUpdate {
        return updateInternal(
            location = location,
            nowMs = nowMs,
            requestInFlight = requestInFlight,
            stepProgressM = stepProgressM,
            filteredPosition = null,
            facingObservation = facingObservation,
            facingUnavailableReason = facingUnavailableReason,
        ).withInformationCancellation()
    }

    @Synchronized
    fun update(
        location: TrustedLocation,
        nowMs: Long,
        requestInFlight: Boolean,
        filteredPosition: FilteredRoutePosition,
        stepProgressM: Double? = null,
        facingObservation: RouteFacingObservation? = null,
        facingUnavailableReason: RouteCompassHeadingReason? = null,
    ): RouteNavigatorUpdate {
        val previousSpeech = pendingSpeechCue
        val update = updateInternal(
            location = location,
            nowMs = nowMs,
            requestInFlight = requestInFlight,
            stepProgressM = stepProgressM,
            filteredPosition = filteredPosition,
            facingObservation = facingObservation,
            facingUnavailableReason = facingUnavailableReason,
        ).withInformationCancellation()
        return if (update.cancelStaleNavigationSpeech && previousSpeech != null) {
            update.copy(revokedSpeechCueToken = previousSpeech)
        } else update
    }

    private fun updateInternal(
        location: TrustedLocation,
        nowMs: Long,
        requestInFlight: Boolean,
        stepProgressM: Double?,
        filteredPosition: FilteredRoutePosition?,
        facingObservation: RouteFacingObservation?,
        facingUnavailableReason: RouteCompassHeadingReason?,
    ): RouteNavigatorUpdate {
        val walkingSpeech = pendingSpeechCue?.takeIf { offeredCompletion?.walkingDirection == true }
        val sidewalkSpeech = pendingSpeechCue?.takeIf { offeredGuidanceContext?.instruction?.parallelSidewalk == true }
        val update = evaluatePositionUpdate(location, nowMs, requestInFlight, stepProgressM, filteredPosition,
            facingObservation, facingUnavailableReason)
        if (walkingSpeech != null && (pendingSpeechCue != walkingSpeech ||
                latestGuidanceContext?.hasCurrentWalkingDirection(nowMs) != true)) {
            if (offeredSpeechCue == walkingSpeech) invalidateSpeechCue()
            return update.copy(cancelStaleNavigationSpeech = true, revokedSpeechCueToken = walkingSpeech)
        }
        if (sidewalkSpeech != null && (pendingSpeechCue != sidewalkSpeech ||
                latestGuidanceContext?.instruction?.parallelSidewalk != true)) {
            if (offeredSpeechCue == sidewalkSpeech) invalidateSpeechCue()
            return update.copy(cancelStaleNavigationSpeech = true, revokedSpeechCueToken = sidewalkSpeech)
        }
        return update
    }

    private fun evaluatePositionUpdate(
        location: TrustedLocation,
        nowMs: Long,
        requestInFlight: Boolean,
        stepProgressM: Double?,
        filteredPosition: FilteredRoutePosition?,
        facingObservation: RouteFacingObservation?,
        facingUnavailableReason: RouteCompassHeadingReason?,
    ): RouteNavigatorUpdate {
        arrivalEvidenceStatus = null
        val currentRoute = route ?: return RouteNavigatorUpdate(null, false, false, false, "route_missing")
        val routeEndpoint = currentRoute.polyline.lastOrNull()
            ?: return RouteNavigatorUpdate(null, false, false, false, "polyline_missing")
        val unsnappedPosition = filteredPosition ?: FilteredRoutePosition(
            point = RoutePoint(location.latitude, location.longitude),
            horizontalAccuracyM = location.accuracyM.toDouble(),
            elapsedRealtimeMs = location.elapsedRealtimeMs,
            uncertaintyKind = location.uncertaintyKind,
            navigationOnly = location.navigationOnly,
        )
        val sample = RouteLocationSample(location, unsnappedPosition)
        val navigationOnlyPosition = location.navigationOnly || unsnappedPosition.navigationOnly
        val latestUpdateTime = latestUpdateNowMs
        val previousSample = latestLocationSample
        val previousGuidanceContext = latestGuidanceContext
        val previousRouteMatch = latestRouteMatch
        val priorRouteProgress = lastAcceptedProgress
        val timeRegressed = latestUpdateTime != null && nowMs < latestUpdateTime
        val currentSample = sample.hasCurrentCoordinates(nowMs)
        if (!timeRegressed && currentSample && sample.hasSameObservationAs(previousSample)) {
            // A repeated observation may retry speech, but must not become a new position,
            // arrival/deviation confirmation, or reason to stop an in-progress sentence.
            return retryGuidance(nowMs, facingObservation, facingUnavailableReason) ?: RouteNavigatorUpdate(
                null, false, confirmedDeviationLatched, false, "location_sample_duplicate",
                pendingUserDecision = pendingDecision,
            )
        }
        latestGuidanceContext = null
        val previousSidewalkEvidence = parallelSidewalkEvidence
        parallelSidewalkEvidence = null
        parallelSidewalkGate = "not_evaluated"
        parallelSidewalkOffsetM = null
        parallelSidewalkRemainingM = null
        branchTurnValidUntilMs = null
        if (!timeRegressed && !currentSample) {
            onPositioningEvidenceInterrupted()
            return RouteNavigatorUpdate(
                null, false, confirmedDeviationLatched, false, "location_sample_invalid_or_stale",
                cancelStaleNavigationSpeech = true,
                pendingUserDecision = pendingDecision,
            )
        }
        val sampleNotNewer = previousSample != null && (
            unsnappedPosition.elapsedRealtimeMs <= previousSample.filteredPosition.elapsedRealtimeMs ||
                location.elapsedRealtimeMs < previousSample.rawLocation.elapsedRealtimeMs ||
                (location.elapsedRealtimeMs == previousSample.rawLocation.elapsedRealtimeMs && !location.hasSameObservationAs(previousSample.rawLocation))
            )
        if (timeRegressed || (latestUpdateTime != null && nowMs == latestUpdateTime) || sampleNotNewer) {
            onPositioningEvidenceInterrupted()
            return RouteNavigatorUpdate(
                instruction = null,
                arrived = false,
                offRoute = confirmedDeviationLatched,
                shouldReroute = false,
                reason = "location_sample_not_newer",
                cancelStaleNavigationSpeech = true,
                pendingUserDecision = pendingDecision,
            )
        }
        latestLocationSample = sample
        nearbyArrivalFixCurrent = !navigationOnlyPosition
        latestUpdateNowMs = nowMs
        val destination = currentRoute.arrivalTarget() ?: routeEndpoint
        val matcherPosition = unsnappedPosition.withMovementHeading(previousFilteredPosition).let {
            if (navigationOnlyPosition && !it.navigationOnly) it.copy(navigationOnly = true) else it
        }
        previousFilteredPosition = unsnappedPosition
        val routeMatch = routeCorridorMatcher.match(
            routeId = activeRouteId ?: currentRoute.localRouteFingerprint(),
            polyline = currentRoute.polyline,
            position = matcherPosition,
            previousProgressM = matchedGeometricProgressM,
            previousProgressAtElapsedRealtimeMs = lastAcceptedProgress?.second,
            // S09-50: the matcher checks age and future time itself, with the same 10 s sample age.
            evaluatedAtElapsedRealtimeMs = nowMs,
            maximumSampleAgeMs = LocationTrustConfig().maxAgeMs,
            pairedRawLocation = location.takeIf {
                currentRoute.provider == KAKAO_WALKING_PROVIDER && config.routeGuideVicinityEnabled &&
                    !initialRouteJoinPending && nowMs - it.elapsedRealtimeMs in 0..WALKING_DIRECTION_FIX_AGE_MS
            },
        )
        latestRouteMatch = routeMatch
        latestRouteMatchInputElapsedRealtimeMs = unsnappedPosition.elapsedRealtimeMs
        latestRouteMatchRouteRevision = routeRevision
        val acceptedMatch = routeMatch.takeIf {
            it.usableForNavigation(config.routeGuideVicinityEnabled)
        }
        if (acceptedMatch == null || navigationOnlyPosition) interruptPassedTurnEvidence()
        latestRouteMatchUsableForGuidance = acceptedMatch != null
        if (acceptedMatch != null) positioningEvidenceInterrupted = false
        if (acceptedMatch == null || navigationOnlyPosition) {
            crosswalkPassage?.witness = null
        }
        val alignment = routeAlignmentSelector.select(
            currentRoute, unsnappedPosition, routeMatch, nowMs, config.offRouteDistanceM,
        )
        val fallbackProjection = if (routeMatch.crossTrackDistanceM == null) {
            projectToRoute(
                location = location,
                route = currentRoute,
                previousDistanceFromStartM = progressDistanceM,
                maximumBacktrackM = config.maximumProgressBacktrackM,
                maximumAdvanceM = config.maximumProgressAdvanceM,
            )
        } else {
            null
        }
        val distanceToRouteM = routeMatch.crossTrackDistanceM
            ?: fallbackProjection?.distanceToRouteM
            ?: distanceToPolylineMeters(location, currentRoute.polyline)
        if (alignment.diagnostic.reason == RouteAlignmentReason.DEPARTURE_CONNECTOR &&
            !confirmedDeviationLatched && !deviationSuspectedLatched) initialRouteJoinPending = true
        if (initialRouteJoinPending) {
            if (requestInFlight || rerouteApprovedForCurrentDeviation) return waitingForRouteJoinUpdate(nowMs = nowMs)
            val newRawAndFilteredObservation = previousSample == null ||
                (location.elapsedRealtimeMs > previousSample.rawLocation.elapsedRealtimeMs &&
                    unsnappedPosition.elapsedRealtimeMs > previousSample.filteredPosition.elapsedRealtimeMs)
            val validFix = !navigationOnlyPosition && newRawAndFilteredObservation &&
                location.accuracyM <= LocationTrustConfig().maxAccuracyM &&
                unsnappedPosition.horizontalAccuracyM <= LocationTrustConfig().maxAccuracyM
            val ambiguous = routeMatch.reason == RouteMatchReason.AMBIGUOUS_CANDIDATES ||
                alignment.diagnostic.reason == RouteAlignmentReason.BRANCH_AMBIGUOUS
            val matchedOnRoute = validFix && !ambiguous && acceptedMatch != null &&
                alignment.diagnostic.reason != RouteAlignmentReason.DEPARTURE_CONNECTOR &&
                !alignment.lateralOffsetBeyondUncertainty &&
                acceptedMatch.crossTrackDistanceM?.let { it <= ROUTE_JOIN_LOCALITY_M } == true &&
                acceptedMatch.segmentIndex?.let { routeGeometry?.segments?.getOrNull(it) }
                    ?.let { projectToSegment(location, it.start, it.end).distanceM <= ROUTE_JOIN_LOCALITY_M } == true
            // Leaving a fork needs two independent fixes on the same leg, not a transient snap.
            if (ambiguous || (!matchedOnRoute && branchRecoveryFixesRemaining > 0)) {
                branchRecoveryFixesRemaining = 2
            } else if (branchRecoveryFixesRemaining == 2 ||
                branchRecoveryFixesRemaining == 1 && sameOrderedStraightSegment(
                    routeGeometry, previousRouteMatch?.segmentIndex, acceptedMatch?.segmentIndex,
                )) {
                branchRecoveryFixesRemaining--
            }
            if (matchedOnRoute && branchRecoveryFixesRemaining == 0) {
                initialRouteJoinPending = false
                updatePendingDecision(null)
            } else {
                if (validFix && !ambiguous && !routeMatch.isBranchPending() &&
                    currentRoute.provider == KAKAO_WALKING_PROVIDER && config.routeGuideVicinityEnabled
                ) departureSidewalkGuidance(sample, previousSidewalkEvidence, nowMs)?.let { context ->
                    // This is advice about existing movement, not a matched route or a connector.
                    updatePendingDecision(null)
                    latestGuidanceContext = context
                    return offerGuidance(currentRoute, context, nowMs, facingObservation)
                }
                return waitingForRouteJoinUpdate(alignment.diagnostic, validFix, nowMs)
            }
        }
        routeGeometryRecoveryUpdate(currentRoute, sample, nowMs, routeMatch, alignment.diagnostic,
            previousGuidanceContext, previousRouteMatch, facingObservation, facingUnavailableReason)?.let { return it }
        val acceptedGeometricProgressM = acceptedMatch?.geometricProgressM
        val testGuidanceProjection = if (allowDegradedRouteGuidance && !initialRouteJoinPending && acceptedMatch == null &&
            alignment.diagnostic.reason != RouteAlignmentReason.DEPARTURE_CONNECTOR &&
            routeMatch.reason !in setOf(
                RouteMatchReason.INVALID_INPUT, RouteMatchReason.INVALID_ROUTE, RouteMatchReason.STALE_SAMPLE,
                RouteMatchReason.EXPIRED_SAMPLE, RouteMatchReason.FUTURE_SAMPLE,
                RouteMatchReason.ORDERED_SIDEWALK,
            )
        ) {
            projectToRoute(
                location = unsnappedPosition.toTrustedLocation(),
                route = currentRoute,
                previousDistanceFromStartM = progressDistanceM,
                maximumBacktrackM = config.maximumProgressAdvanceM,
                maximumAdvanceM = config.maximumProgressAdvanceM,
                continuityDistanceToleranceM = 0.0,
            )
        } else null
        val ambiguousGuidanceEstimate = testGuidanceProjection != null && routeMatch.reason in setOf(
            RouteMatchReason.AMBIGUOUS_CANDIDATES, RouteMatchReason.ACTIVE_BRANCH_RETAINED,
            RouteMatchReason.BRANCH_SWITCH_PENDING,
        )
        latestGuidanceSourceAllowed = acceptedMatch != null || testGuidanceProjection != null
        val previousProgressM = progressDistanceM
        // S07-15 (R7): after a position gap long enough that the time-scaled progress prior exceeds its
        // fixed floor (speed bound x gap + 2 x radius; ~23 s at a 5 m radius), the first accepted sample
        // only realigns: no guide passage or arrival evidence. An interval within the consecutive-sample
        // limit is not a gap even when a large radius alone exceeds the floor. The next continuous sample
        // reachable from it at the speed bound resumes and passes at most one guide point; an
        // unreachable one keeps realigning.
        val gapRealignment = acceptedGeometricProgressM?.let { progressM ->
            val reference = lastAcceptedProgress ?: return@let GapRealignment.NONE
            val gapMs = unsnappedPosition.elapsedRealtimeMs - reference.second
            val reachM = gapMs / 1_000.0 * progressPriorSpeedBoundMps + 2.0 * unsnappedPosition.horizontalAccuracyM
            when {
                reachM > progressPriorFloorM && gapMs > config.maximumOffRouteSampleGapMs ->
                    GapRealignment.HOLD.also { realigningAfterGap = true }
                !realigningAfterGap -> GapRealignment.NONE
                abs(progressM - reference.first) <= reachM -> GapRealignment.RESUME.also { realigningAfterGap = false }
                else -> GapRealignment.HOLD
            }
        } ?: GapRealignment.NONE
        if (acceptedGeometricProgressM != null && !navigationOnlyPosition) {
            lastAcceptedProgress = acceptedGeometricProgressM to unsnappedPosition.elapsedRealtimeMs
            lastAcceptedSegmentIndex = acceptedMatch.segmentIndex
        }
        if (acceptedGeometricProgressM != null) {
            if (!navigationOnlyPosition) matchedGeometricProgressM = acceptedGeometricProgressM
            latestRouteBearingDeg = acceptedMatch.bearingDeg
        }
        val guidanceProgressM = acceptedGeometricProgressM?.let {
            scaleGeometricProgressToRouteSummary(
                route = currentRoute,
                geometry = requireNotNull(routeGeometry),
                geometricProgressM = it,
            )
        } ?: testGuidanceProjection?.distanceFromStartM
        if (guidanceProgressM != null && !navigationOnlyPosition) {
            // Remaining distance describes the current position, not the furthest point ever
            // reached. An accepted match must also drive guide passage; capping only its
            // spoken progress leaves a passed turn active while the matcher has moved on.
            // Keep the advance cap for speech-only projections, which are not accepted matches.
            progressDistanceM = if (acceptedGeometricProgressM != null) {
                guidanceProgressM
            } else {
                progressDistanceM?.let { previousProgress ->
                    guidanceProgressM.coerceAtMost(previousProgress + config.maximumProgressAdvanceM)
                } ?: guidanceProgressM
            }
        }
        val guidanceLocation = unsnappedPosition.toTrustedLocation(
            point = acceptedMatch?.matchedPoint ?: unsnappedPosition.point,
        )
        val remainingToDestinationM = haversineMeters(
            location.latitude,
            location.longitude,
            destination.latitude,
            destination.longitude,
        )
        val remainingRouteM = progressDistanceM?.let { (currentRoute.summary.distanceM - it).coerceAtLeast(0.0) }
        val nearRouteEnd = remainingRouteM != null &&
            remainingRouteM <= maxOf(20.0, config.arrivalRadiusM + location.accuracyM)
        // Keep the measured point inside the arrival radius, but leave a half-accuracy
        // margin instead of requiring the entire reported accuracy radius to fit.
        val arrivalGeometryBlock = when {
            navigationOnlyPosition -> "navigation_only_position"
            !nearRouteEnd -> "route_end_not_near"
            hasUnpassedProtectedGuide(currentRoute) -> "protected_guide_pending"
            location.accuracyM > config.arrivalMaxAccuracyM ||
                unsnappedPosition.horizontalAccuracyM > config.arrivalMaxAccuracyM -> "gps_accuracy_above_limit"
            !isAccuratelyNearArrivalTarget(remainingToDestinationM, location.accuracyM.toDouble()) ->
                "destination_outside_radius"
            !isAccuratelyNearArrivalTarget(
                haversineMeters(unsnappedPosition.point.latitude, unsnappedPosition.point.longitude,
                    destination.latitude, destination.longitude),
                unsnappedPosition.horizontalAccuracyM,
            ) -> "filtered_destination_outside_radius"
            else -> null
        }
        val authoritativeArrivalEvidence = arrivalGeometryBlock == null
        val currentStepProgressM = stepProgressM?.takeIf { it.isFinite() && it >= 0.0 }
        val stepDeltaM = currentStepProgressM?.let { current -> lastStepProgressM?.let { current - it } }
        currentStepProgressM?.let { lastStepProgressM = it }
        val routeProgressDeltaM = previousProgressM?.let { previous -> progressDistanceM?.let { it - previous } }
        // Steps are auxiliary evidence only: they never move the position, but when they show the
        // user did not walk, a large GNSS progress change does not confirm guide passage or
        // arrival. Missing step data keeps GNSS-only behaviour.
        val stationaryJumpThresholdM = maxOf(STATIONARY_GNSS_JUMP_MIN_M, location.accuracyM.toDouble() * 2.0)
        if (stationaryJumpAnchor == null && stepDeltaM != null && routeProgressDeltaM != null && previousProgressM != null &&
            currentStepProgressM != null && stepDeltaM <= STATIONARY_STEP_PROGRESS_M &&
            abs(routeProgressDeltaM) > stationaryJumpThresholdM
        ) {
            stationaryJumpAnchor = StationaryJumpAnchor(previousProgressM, currentStepProgressM - stepDeltaM, location.elapsedRealtimeMs)
        }
        // S07-23: the hold is measured from the progress before the jump, not the previous sample,
        // so a persisting jumped position stays held until the steps explain it or the hold expires.
        // R5 (nav-F4): an expired hold whose steps still show no walking since the jump is
        // unresolved: ordinary progress uses GNSS again, but protected guide passage and arrival
        // stay held and the user is asked to recheck the location.
        var stationaryJumpUnresolved = false
        val stationaryGnssJump = stationaryJumpAnchor?.let { anchor ->
            val walkedM = currentStepProgressM?.let { it - anchor.stepProgressM }?.coerceAtLeast(0.0)
            val claimedM = progressDistanceM?.let { it - anchor.progressM }
            val unexplained = walkedM != null && claimedM != null && abs(claimedM) - walkedM > stationaryJumpThresholdM
            val withinHold = location.elapsedRealtimeMs - anchor.atElapsedRealtimeMs <= STATIONARY_JUMP_HOLD_MS
            stationaryJumpUnresolved = unexplained && !withinHold && walkedM != null && walkedM <= STATIONARY_STEP_PROGRESS_M
            if (!unexplained || (!withinHold && !stationaryJumpUnresolved)) stationaryJumpAnchor = null
            unexplained && withinHold
        } == true
        val recentMovementSpeedMps = previousSample?.let { previous ->
            val intervalS = (unsnappedPosition.elapsedRealtimeMs - previous.filteredPosition.elapsedRealtimeMs) / 1_000.0
            if (intervalS <= 0.0) return@let null
            val gnssSpeed = (haversineMeters(
                previous.filteredPosition.point.latitude, previous.filteredPosition.point.longitude,
                unsnappedPosition.point.latitude, unsnappedPosition.point.longitude,
            ) - hypot(previous.filteredPosition.horizontalAccuracyM, unsnappedPosition.horizontalAccuracyM))
                .coerceAtLeast(0.0) / intervalS
            val stepSpeed = stepDeltaM?.let { it.coerceAtLeast(0.0) / intervalS }
            // A displacement faster than the trusted-location jump limit is not pedestrian travel.
            listOfNotNull(gnssSpeed, stepSpeed).filter { it.isFinite() }.maxOrNull()
                ?.coerceAtMost(LocationTrustConfig().maxJumpSpeedMps.toDouble())
        }
        val stepProgressConsistent = if (stationaryGnssJump || stationaryJumpUnresolved) false else stepProgressM?.let { stepProgress ->
            stepProgress.isFinite() &&
                stepProgress >= 0.0 &&
                progressDistanceM?.let { routeProgress ->
                    abs(stepProgress - routeProgress) <= maxOf(
                        config.maximumProgressAdvanceM,
                        location.accuracyM.toDouble() * 2.0,
                    )
                } != false
        }
        if (!navigationOnlyPosition) observeArrivalDeparture(location, unsnappedPosition, destination)
        else {
            arrivalDepartureSampleCount = 0
            arrivalDepartureSampleAtMs = null
        }
        if (arrivalDepartureSampleCount >= 2) {
            arrivalRecheckArmed = true
            if (pendingDecision == RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION) {
                updatePendingDecision(null)
                arrivalSampleCount = 0
            }
        }
        // A qualified route snap is not enough to consume a guide when the nearby geometry
        // still supports a different branch. Apply the same veto to automatic arrival.
        val guideProgressUnambiguous = !config.routeGuideVicinityEnabled ||
            alignment.diagnostic.reason != RouteAlignmentReason.BRANCH_AMBIGUOUS
        val authoritativeMatch = routeMatch.usableForNavigation()
        val terminalLowSegment = if (usesRelayBranchPolicy && guideProgressUnambiguous &&
            !navigationOnlyPosition && acceptedMatch != null && acceptedMatch.quality == RouteMatchQuality.LOW
        ) terminalArrivalSegment(acceptedMatch) else null
        val verifiedTerminalApproach = arrivalGeometryBlock == null && terminalLowSegment != null &&
            branchRecoveryFixesRemaining == 0 && previousSample != null && previousRouteMatch != null &&
            hasContinuousTerminalApproach(sample, routeMatch, previousSample, previousRouteMatch, terminalLowSegment)
        val offRouteCandidate = distanceToRouteM - unsnappedPosition.horizontalAccuracyM > config.offRouteDistanceM
        val verifiedKakaoTerminalApproach = if (currentRoute.provider == KAKAO_WALKING_PROVIDER &&
            config.routeGuideVicinityEnabled && guideProgressUnambiguous && !offRouteCandidate &&
            !stationaryGnssJump && !stationaryJumpUnresolved && gapRealignment != GapRealignment.HOLD &&
            !confirmedDeviationLatched && !deviationSuspectedLatched && !offRouteGuidanceSuspended &&
            (arrivalGeometryBlock == null || arrivalGeometryBlock == "destination_outside_radius" ||
                arrivalGeometryBlock == "filtered_destination_outside_radius")
        ) observeKakaoTerminalApproach(sample, previousSample, routeMatch, insideArrivalArea = arrivalGeometryBlock == null)
        else {
            kakaoTerminalApproach = null
            false
        }
        val arrivalBlock = when {
            arrivalGeometryBlock != null -> arrivalGeometryBlock
            !authoritativeMatch && !verifiedTerminalApproach && !verifiedKakaoTerminalApproach -> "route_match_unverified"
            offRouteCandidate -> "route_deviation_pending"
            !arrivalRecheckArmed -> "arrival_recheck_not_armed"
            !guideProgressUnambiguous -> "route_branch_ambiguous"
            stationaryGnssJump || stationaryJumpUnresolved -> "stationary_gnss_jump"
            gapRealignment == GapRealignment.HOLD -> "route_realignment_pending"
            else -> null
        }
        arrivalEvidenceStatus = arrivalBlock ?: if (verifiedKakaoTerminalApproach && !authoritativeMatch)
            "collecting_terminal_approach_evidence" else "collecting_arrival_evidence"
        val arrivalEvidence = arrivalBlock == null
        if (offRouteCandidate) interruptPassedTurnEvidence()
        if (!allowDegradedRouteGuidance) {
            if (confirmedDeviationLatched) {
                offRouteGuidanceSuspended = true
                if (rerouteApprovedForCurrentDeviation) {
                    return RouteNavigatorUpdate(
                        instruction = null,
                        arrived = false,
                        offRoute = true,
                        shouldReroute = false,
                        reason = if (requestInFlight) {
                            "off_route_reroute_approved_in_flight"
                        } else {
                            "off_route_reroute_approved_waiting"
                        },
                    )
                }
                updatePendingDecision(RouteNavigatorUserDecision.REROUTE)
                return deviationDecisionRequiredUpdate()
            }
            if (deviationSuspectedLatched) {
                observeArrivalCandidate(false, location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs)
                observeOffRouteCandidate(offRouteCandidate, location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs)
                if ((routeMatch.quality == RouteMatchQuality.LOW &&
                        routeMatch.reason == RouteMatchReason.AMBIGUOUS_CANDIDATES) ||
                    (!offRouteCandidate && routeMatch.reason == RouteMatchReason.CORRIDOR_OUTSIDE)
                ) return routeMatchLocationRecheckUpdate(alignment.diagnostic, routeMatch.reason)
                if (offRouteSampleCount >= config.offRouteConfirmSamples.coerceAtLeast(1)) {
                    confirmedDeviationLatched = true
                    locationRecheckAuthorized = false
                    updatePendingDecision(RouteNavigatorUserDecision.REROUTE)
                    return deviationDecisionRequiredUpdate()
                }
                if (!locationRecheckAuthorized || offRouteCandidate) {
                    locationRecheckAuthorized = false
                    updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
                    return suspectedDeviationUpdate(
                        if (offRouteCandidate) "off_route_pending" else "off_route_location_recheck_required",
                    )
                }
                deviationSuspectedLatched = false
                locationRecheckAuthorized = false
                offRouteGuidanceSuspended = false
                rerouteApprovedForCurrentDeviation = false
                updatePendingDecision(null)
            }
            if (pendingDecision == RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION) {
                return arrivalConfirmationRequiredUpdate(stepProgressConsistent)
            }
            if (stationaryJumpUnresolved && authoritativeArrivalEvidence && authoritativeMatch && arrivalRecheckArmed) {
                return stationaryJumpLocationRecheckUpdate()
            }
            val canCountArrival = arrivalEvidence && pendingDecision == null
            observeArrivalCandidate(canCountArrival, location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs)
            if (canCountArrival && arrivalSampleCount >= config.arrivalConfirmSamples.coerceAtLeast(1) &&
                arrivalDwellMs() >= config.minimumArrivalDwellMs
            ) {
                updatePendingDecision(RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION)
                return arrivalConfirmationRequiredUpdate(stepProgressConsistent)
            }
            observeOffRouteCandidate(offRouteCandidate, location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs)
            val offRoute = offRouteSampleCount >= config.offRouteConfirmSamples.coerceAtLeast(1)
            if (offRouteCandidate) {
                offRouteGuidanceSuspended = true
                deviationSuspectedLatched = true
                if (offRoute) {
                    confirmedDeviationLatched = true
                    updatePendingDecision(RouteNavigatorUserDecision.REROUTE)
                    return deviationDecisionRequiredUpdate()
                }
                updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
                return suspectedDeviationUpdate("off_route_pending")
            }
        } else {
            // Keep diagnostic observations without requiring a decision or claiming arrival.
            observeArrivalCandidate(arrivalEvidence, location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs)
            observeOffRouteCandidate(offRouteCandidate, location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs)
        }
        val diagnosticOffRoute = allowDegradedRouteGuidance &&
            offRouteSampleCount >= config.offRouteConfirmSamples.coerceAtLeast(1)
        val ambiguousSidewalkBearing = alignment.diagnostic.reason == RouteAlignmentReason.BRANCH_AMBIGUOUS
        val sidewalkContext = if (usesRelayBranchPolicy && !sample.navigationOnly && !offRouteCandidate &&
            !stationaryGnssJump && !stationaryJumpUnresolved && !positioningEvidenceInterrupted &&
            gapRealignment != GapRealignment.HOLD && pendingDecision == null && !offRouteGuidanceSuspended &&
            crosswalkPassage?.waitingSinceMs == null
        ) parallelSidewalkGuidance(currentRoute, sample,
            acceptedMatch != null && !alignment.lateralOffsetBeyondUncertainty, priorRouteProgress,
            previousSidewalkEvidence, previousGuidanceContext?.instruction?.text == PARALLEL_SIDEWALK_STRAIGHT,
            routeMatch, ambiguousSidewalkBearing, nowMs)
        else null
        if (sidewalkContext != null && parallelSidewalkGate != "straight_rejoin_hold") {
            if (acceptedMatch == null && routeMatch.isBranchPending()) {
                // A spoken reference does not satisfy the matcher’s branch recovery.
                branchRecoveryFixesRemaining = 2
                resetRewindEvidence()
            }
            latestGuidanceContext = sidewalkContext
            return offerGuidance(currentRoute, sidewalkContext, nowMs, facingObservation)
        }
        // The Kakao continuity anchor preserves order beside the shape, but cannot authorize
        // a bearing, a turn, or passage until the paired observations return to the route.
        if (routeMatch.reason == RouteMatchReason.ORDERED_SIDEWALK) {
            val cancel = pendingSpeechCue != null
            resetRewindEvidence()
            invalidateSpeechCue()
            return RouteNavigatorUpdate(null, false, false, false, "guidance_lateral_hold",
                cancelStaleNavigationSpeech = cancel, routeAlignmentDiagnostic = alignment.diagnostic)
        }

        if (config.routeGuideVicinityEnabled) {
            if (acceptedMatch == null && routeMatch.isBranchPending()) {
                branchRecoveryFixesRemaining = 2
                resetRewindEvidence()
                crosswalkPassage?.takeIf { it.guideIndex == nextGuideIndex && it.waitingSinceMs != null }?.let {
                    return crosswalkWaitUpdate(it, nowMs, alignment.diagnostic)
                }
                val holdUntil = previousGuidanceContext?.let {
                    retainedBranchTurnDeadline(currentRoute, it, sample, nowMs, routeMatch)
                }
                if (holdUntil != null) {
                    branchTurnValidUntilMs = holdUntil
                    latestGuidanceContext = previousGuidanceContext
                    return RouteNavigatorUpdate(null, false, false, false, "mapped_turn_branch_hold",
                        speechCueToken = pendingSpeechCue, routeAlignmentDiagnostic = alignment.diagnostic)
                }
                val cancel = pendingSpeechCue != null
                resetDirectionRecheckGrace()
                resetClockSector()
                invalidateSpeechCue()
                return RouteNavigatorUpdate(null, false, false, false, "guidance_branch_stabilizing",
                    cancelStaleNavigationSpeech = cancel, routeAlignmentDiagnostic = alignment.diagnostic)
            }
            if (branchRecoveryFixesRemaining > 0) {
                if (acceptedMatch != null && !navigationOnlyPosition) branchRecoveryFixesRemaining--
                else branchRecoveryFixesRemaining = 2
            }
        }
        // Don't let a missing bearing produce an old clock or evade the passage timeout.
        if (!latestGuidanceSourceAllowed &&
            (pendingDecision == null || pendingDecision == RouteNavigatorUserDecision.LOCATION_RECHECK)
        ) {
            crosswalkPassage?.takeIf { it.guideIndex == nextGuideIndex && it.waitingSinceMs != null }?.let {
                return crosswalkWaitUpdate(it, nowMs, alignment.diagnostic)
            }
        }

        if (!latestGuidanceSourceAllowed) {
            resetRewindEvidence()
            interruptPassedTurnEvidence()
            if (!allowDegradedRouteGuidance &&
                ((routeMatch.quality == RouteMatchQuality.LOW &&
                    routeMatch.reason == RouteMatchReason.AMBIGUOUS_CANDIDATES) ||
                    routeMatch.reason == RouteMatchReason.CORRIDOR_OUTSIDE)
            ) return routeMatchLocationRecheckUpdate(alignment.diagnostic, routeMatch.reason)
            if (alignment.bearingDegrees != null) {
                // A geometric direction reference is not accepted position/progress evidence.
                // This runs after deviation/arrival decisions and never advances guide points.
                val cancelProgressSpeech = pendingSpeechCue?.directionOnly == false
                if (offeredSpeechCue?.directionOnly == false) invalidateSpeechCue()
                val context = RouteGuidanceContext(
                    routeRevision, location, guidanceLocation, RouteInstruction("", null), alignment,
                    positionEstimateUncertain = true, offRoute = false, stepProgressConsistent = null,
                    directionOnly = true, recentMovementSpeedMps = recentMovementSpeedMps,
                )
                latestGuidanceContext = context
                return offerGuidance(currentRoute, context, nowMs, facingObservation,
                    cancelPassedSpeech = cancelProgressSpeech, facingUnavailableReason = facingUnavailableReason)
            }
            invalidateSpeechCue()
            return RouteNavigatorUpdate(
                instruction = null,
                arrived = false,
                offRoute = false,
                shouldReroute = false,
                reason = "route_match_untrusted",
                cancelStaleNavigationSpeech = true,
                routeAlignmentDiagnostic = alignment.diagnostic,
            )
        }

        val freshPairedObservation = location.elapsedRealtimeMs == unsnappedPosition.elapsedRealtimeMs &&
            (previousSample == null || location.elapsedRealtimeMs > previousSample.rawLocation.elapsedRealtimeMs)
        if (!guideProgressUnambiguous) crosswalkPassage?.witness = null
        val crosswalkBeforeAdvance = crosswalkPassage
        val guideRestored = guideProgressUnambiguous && !navigationOnlyPosition && !stationaryGnssJump &&
            gapRealignment != GapRealignment.HOLD && restorePassedGuides(
            currentRoute, guidanceLocation, progressDistanceM,
            minOf(location.elapsedRealtimeMs, unsnappedPosition.elapsedRealtimeMs),
        )
        val guideAdvanced = (guideProgressUnambiguous && !navigationOnlyPosition && !stationaryGnssJump &&
            gapRealignment != GapRealignment.HOLD && (!config.routeGuideVicinityEnabled || freshPairedObservation) &&
            advancePassedGuides(
            currentRoute, guidanceLocation, location, progressDistanceM, acceptedMatch != null,
            testGuidanceProjection != null, holdProtectedGuides = stationaryJumpUnresolved,
            maximumGuidesPassed = if (config.routeGuideVicinityEnabled || gapRealignment == GapRealignment.RESUME) 1 else Int.MAX_VALUE,
        )) || guideRestored
        if (stationaryJumpUnresolved && !allowDegradedRouteGuidance &&
            protectedGuidePassageClaimed(currentRoute, guidanceLocation)
        ) return stationaryJumpLocationRecheckUpdate()
        val crosswalkPassed = crosswalkBeforeAdvance != null && nextGuideIndex > crosswalkBeforeAdvance.guideIndex
        if (crosswalkPassed && crosswalkBeforeAdvance?.recheckPublished == true &&
            pendingDecision == RouteNavigatorUserDecision.LOCATION_RECHECK && !deviationSuspectedLatched) {
            updatePendingDecision(null)
        }
        val guideInstruction = instructionForCurrentGuide(currentRoute, guidanceLocation,
            speechProgressM = if (navigationOnlyPosition) guidanceProgressM else progressDistanceM,
            allowPassageConfirmation = !navigationOnlyPosition).let { instruction ->
            val possibleApproach = !navigationOnlyPosition && mayOfferDestinationApproach(currentRoute, instruction) &&
                !allowDegradedRouteGuidance && nearRouteEnd &&
                (authoritativeMatch || terminalLowSegment != null && arrivalGeometryBlock == null) &&
                !hasUnpassedProtectedGuide(currentRoute) &&
                !stationaryGnssJump && !stationaryJumpUnresolved && gapRealignment != GapRealignment.HOLD &&
                haversineMeters(routeEndpoint.latitude, routeEndpoint.longitude,
                    destination.latitude, destination.longitude) <= config.arrivalRadiusM &&
                sample.possiblyNearDestination(destination, config.arrivalRadiusM)
            if (possibleApproach) instruction.copy(
                text = if (currentRoute.provider.isRelayWalkingRouteProvider)
                    "안내 종점 부근입니다. 실제 목적지 입구는 주변에서 확인해 주세요."
                else "경로 종점 부근입니다. " + unconfirmedDestinationAccessWarning() + POSSIBLE_DESTINATION_APPROACH,
                destinationApproach = true,
                passageConfirmation = false,
            )
            else instruction
        }
        crosswalkPassage?.takeIf { it.guideIndex == nextGuideIndex && it.waitingSinceMs != null }?.let { state ->
            // Slight projection overshoot can start passage waiting before the crossing cue plays.
            // This exception permits the cue, never passage.
            val cueStillDue = currentRoute.provider == KAKAO_WALKING_PROVIDER &&
                compassUnavailable(facingObservation, nowMs) && guideInstruction.crosswalkTurnAction &&
                completedSpeechCues.none { it.guideIndex == nextGuideIndex && it.incomingTurn }
            val cuePending = pendingSpeechCue?.guideIndex == nextGuideIndex && offeredCompletion?.incomingTurn == true
            if (!cueStillDue && !cuePending) return crosswalkWaitUpdate(state, nowMs, alignment.diagnostic)
        }
        val confirmationGuideIndex = guideInstruction.guideIndex?.takeIf { guideInstruction.passageConfirmation }
        val enteredPassageConfirmation = confirmationGuideIndex != null &&
            confirmationGuideIndex != passageConfirmationGuideIndex
        val leftPassageConfirmation = passageConfirmationGuideIndex != null && confirmationGuideIndex == null
        val passageConfirmationChanged = enteredPassageConfirmation || leftPassageConfirmation
        passageConfirmationGuideIndex = confirmationGuideIndex
        val cancelPassedSpeech = (guideAdvanced && pendingSpeechCue?.directionOnly == false) ||
            enteredPassageConfirmation || (leftPassageConfirmation && pendingSpeechCue?.directionOnly == false)
        // S08-18: turn speech and its compared bearing share the vertex phase of the guide that is
        // still unpassed after this fix (so a guide passed or restored now is already reflected).
        // A direction reference without turn speech above keeps the unheld selection.
        val selectedGuidanceAlignment = routeAlignmentSelector.select(
            currentRoute, unsnappedPosition, routeMatch, nowMs, config.offRouteDistanceM,
            pendingRouteGuide(currentRoute, guidanceLocation),
        )
        // S08-18-F2: past the selector's near-vertex zone the outgoing leg is compared again, but
        // never beside the unpassed guide's turn sentence (only beside its passage confirmation).
        val guidanceAlignment = if (selectedGuidanceAlignment.beyondPendingTurnVertex &&
            !guideInstruction.passageConfirmation
        ) {
            RouteAlignmentSelection(
                RouteAlignmentDiagnostic(RouteAlignmentReason.TURN_PASSAGE_PENDING),
                beyondPendingTurnVertex = true,
                lateralOffsetBeyondUncertainty = selectedGuidanceAlignment.lateralOffsetBeyondUncertainty,
            )
        } else selectedGuidanceAlignment
        val context = RouteGuidanceContext(
            routeRevision = routeRevision,
            rawLocation = location,
            guidanceLocation = guidanceLocation,
            instruction = guideInstruction,
            alignment = guidanceAlignment,
            positionEstimateUncertain = ambiguousGuidanceEstimate,
            offRoute = diagnosticOffRoute,
            stepProgressConsistent = stepProgressConsistent,
            recentMovementSpeedMps = recentMovementSpeedMps,
        )
        val walkingEvidence = if (usesRelayBranchPolicy && !guideAdvanced && !passageConfirmationChanged &&
            !stationaryGnssJump && !stationaryJumpUnresolved && gapRealignment == GapRealignment.NONE &&
            freshPairedObservation && !navigationOnlyPosition && !offRouteCandidate && pendingDecision == null &&
            branchRecoveryFixesRemaining == 0 && acceptedMatch != null
        ) observeWalkingDirection(currentRoute, context, sample, acceptedMatch, previousGuidanceContext, nowMs) else null
        // A tentative return to ordinary matching need not change the spoken lane. Still run the
        // accepted fix through progression above; a new maneuver or passage always takes over.
        val retainedStraight = sidewalkContext?.takeIf {
            !guideAdvanced && !passageConfirmationChanged && !guideInstruction.turnApproach &&
                !guideInstruction.passageConfirmation && !guideInstruction.destinationNotice &&
                !guideInstruction.destinationApproach && it.instruction.guideIndex == guideInstruction.guideIndex
        }
        val currentContext = retainedStraight
            ?: if (walkingEvidence == null) context else context.copy(walkingEvidence = walkingEvidence)
        latestGuidanceContext = currentContext
        val update = offerGuidance(currentRoute, currentContext, nowMs, facingObservation, guideAdvanced, cancelPassedSpeech,
            passageConfirmationChanged = passageConfirmationChanged, facingUnavailableReason = facingUnavailableReason)
        return if (crosswalkPassed) update.copy(reason = "crosswalk_passed") else update
    }

    /** Retries delivery from existing evidence without observing another position or advancing it. */
    @Synchronized
    fun retryGuidance(
        nowMs: Long,
        facingObservation: RouteFacingObservation? = null,
        facingUnavailableReason: RouteCompassHeadingReason? = null,
    ): RouteNavigatorUpdate? = retryGuidanceFromCurrentEvidence(nowMs, facingObservation, facingUnavailableReason)

    /** The caller binds the first bad receipt to the current route/context before delivering it. */
    @Synchronized
    fun retryGuidance(
        nowMs: Long,
        facingObservation: RouteFacingObservation?,
        facingUnavailableReason: RouteCompassHeadingReason?,
        firstBadAtMs: Long,
    ): RouteNavigatorUpdate? = retryGuidanceFromCurrentEvidence(
        nowMs, facingObservation, facingUnavailableReason, firstBadAtMs,
    )

    private fun retryGuidanceFromCurrentEvidence(
        nowMs: Long,
        facingObservation: RouteFacingObservation?,
        facingUnavailableReason: RouteCompassHeadingReason?,
        firstBadAtMs: Long? = null,
    ): RouteNavigatorUpdate? {
        val currentRoute = route ?: return informationCancellationUpdateOrNull()
        val context = currentGuidanceContext(nowMs) ?: return informationCancellationUpdateOrNull()
        if (branchTurnValidUntilMs != null) return informationCancellationUpdateOrNull()
        return offerGuidance(currentRoute, context, nowMs, facingObservation,
            facingUnavailableReason = facingUnavailableReason, firstBadAtMs = firstBadAtMs)
            .withInformationCancellation()
    }

    /** A user request bypasses only completed-cue cadence, never evidence or speech ownership. */
    @Synchronized
    fun currentGuidance(
        nowMs: Long,
        facingObservation: RouteFacingObservation? = null,
        facingUnavailableReason: RouteCompassHeadingReason? = null,
    ): RouteNavigatorUpdate? {
        val currentRoute = route ?: return informationCancellationUpdateOrNull()
        val context = currentGuidanceContext(nowMs) ?: return informationCancellationUpdateOrNull()
        if (branchTurnValidUntilMs != null) {
            manualGuidancePending = true
            return informationCancellationUpdateOrNull()
        }
        return offerGuidance(currentRoute, context, nowMs, facingObservation, forceRepeat = true,
            facingUnavailableReason = facingUnavailableReason).withInformationCancellation()
    }

    private fun currentGuidanceContext(nowMs: Long): RouteGuidanceContext? {
        val currentRoute = route ?: return null
        val context = latestGuidanceContext ?: return null
        if (routeGeometryRecovery != null && !hasCurrentRouteGeometryGrace(nowMs)) {
            if (pendingSpeechCue != null) expiredContextActionSpeechToCancel = true
            latestGuidanceContext = null
            resetDirectionRecheckGrace()
            invalidateSpeechCue()
            return null
        }
        if (!isGuidanceContextCurrent(currentRoute, context, nowMs)) {
            // Invalidate first, then return an actuator cancellation through the next update.
            // An obsolete near-branch ACTION must not finish silently without a Navigator ACK.
            if (pendingSpeechCue != null) expiredContextActionSpeechToCancel = true
            latestGuidanceContext = null
            resetClockSector()
            // Drop speech grants, while the same source's unresolved BAD keeps its first
            // receipt and deadline. A new qualified direction or a real owner reset ends it.
            if (context.routeRevision != routeRevision || nowMs < 0L || latestUpdateNowMs?.let { nowMs < it } == true) {
                resetDirectionRecheckGrace()
            } else {
                clearDirectionSpeechAuthorizations()
            }
            invalidateSpeechCue()
            return null
        }
        return context
    }

    private fun isGuidanceContextCurrent(
        currentRoute: WalkingRoute,
        context: RouteGuidanceContext,
        nowMs: Long,
    ): Boolean {
        val currentGuideIndex = currentRoute.guidePoints.getOrNull(nextGuideIndex)?.let { nextGuideIndex }
        return context.routeRevision == routeRevision &&
            (context.directionOnly || context.instruction.guideIndex == currentGuideIndex) &&
            canDeliverRouteGuidance() && latestUpdateNowMs?.let { nowMs < it } != true &&
            context.rawLocation.hasCurrentCoordinates(nowMs) && context.guidanceLocation.hasCurrentCoordinates(nowMs) &&
            (!context.instruction.parallelSidewalk || nowMs - context.rawLocation.elapsedRealtimeMs <= WALKING_DIRECTION_FIX_AGE_MS) &&
            (branchTurnValidUntilMs?.let { nowMs < it } ?: !context.mayHaveReachedTheNextBranch(nowMs))
    }

    /**
     * The location age limit alone does not keep the stored route bearing current: movement since
     * the fix (measured recent speed, or a walking pace when none was measured) may already have
     * reached the next branch, which can be nearer than it seems by the reported accuracy.
     */
    private fun RouteGuidanceContext.mayHaveReachedTheNextBranch(nowMs: Long): Boolean {
        if (directionOnly || instruction.guideIndex == null || instruction.passageConfirmation) return false
        val branchDistanceM = instruction.distanceM?.toDouble() ?: return false
        val ageMs = nowMs - minOf(rawLocation.elapsedRealtimeMs, guidanceLocation.elapsedRealtimeMs)
        if (ageMs <= 0L) return false
        val possibleTravelM = (recentMovementSpeedMps ?: ASSUMED_CONTEXT_WALKING_SPEED_MPS) * ageMs / 1_000.0
        val allowanceM = maxOf(
            branchDistanceM - maxOf(rawLocation.accuracyM, guidanceLocation.accuracyM).toDouble(),
            branchDistanceM / 2.0,
            MINIMUM_CONTEXT_TRAVEL_ALLOWANCE_M,
        )
        return possibleTravelM > allowanceM
    }

    private fun offerGuidance(
        currentRoute: WalkingRoute,
        context: RouteGuidanceContext,
        nowMs: Long,
        facingObservation: RouteFacingObservation?,
        guideAdvanced: Boolean = false,
        cancelPassedSpeech: Boolean = false,
        forceRepeat: Boolean = false,
        passageConfirmationChanged: Boolean = false,
        facingUnavailableReason: RouteCompassHeadingReason? = null,
        firstBadAtMs: Long? = null,
    ): RouteNavigatorUpdate {
        val guideInstruction = context.instruction
        val sidewalk = guideInstruction.parallelSidewalk
        val hadPendingDirection = pendingSpeechCue != null
        if (guideAdvanced || passageConfirmationChanged) resetClockSector()
        val playing = pendingSpeechCue
        if (playing != null && isGuidanceContextCurrent(currentRoute, context, nowMs) &&
            (offeredCompletion?.turnAlignment == true && turnAlignmentPlaybackSupported(context, playing, facingObservation, nowMs) ||
                offeredCompletion?.incomingTurn == true &&
                    playing.guideIndex?.let { supportsIncomingTurnCompletion(context, it) } == true)
        ) {
            if (forceRepeat) manualGuidancePending = true
            return RouteNavigatorUpdate(null, false, false, false, "guidance_in_flight",
                routeAlignmentDiagnostic = context.alignment.diagnostic)
        }
        if ((guideAdvanced && playing?.directionOnly != true) || passageConfirmationChanged) invalidateSpeechCue()
        val turnApproach = context.supportsTurnApproach()
        val isMappedTurn = turnApproach && guideInstruction.mappedTurn
        val turnAlignment = (isMappedTurn || guideInstruction.sidewalkCorner) &&
            updateTurnAlignment(context, facingObservation, nowMs)
        if (!isMappedTurn && !guideInstruction.sidewalkCorner) turnAlignmentObservation = null
        val directKakao = currentRoute.provider == KAKAO_WALKING_PROVIDER
        val withoutCompass = directKakao && compassUnavailable(facingObservation, nowMs)
        val incomingTurnText = if (isMappedTurn && !turnAlignment &&
            (withoutCompass || (playing != null && offeredCompletion?.incomingTurn == true))
        ) verifiedIncomingTurnText(context) else null
        if (!turnAlignment && directKakao && (withoutCompass || turnApproach || guideInstruction.passageConfirmation) &&
            completedSpeechCues.any { it.guideIndex == guideInstruction.guideIndex && it.incomingTurn }
        ) return RouteNavigatorUpdate(null, false, context.offRoute, false, "compassless_turn_wait",
            guideIndex = guideInstruction.guideIndex, routeAlignmentDiagnostic = context.alignment.diagnostic)
        if (withoutCompass && isMappedTurn && incomingTurnText == null &&
            (!guideInstruction.directionalCrosswalkApproach || guideInstruction.crosswalkTurnAction)
        ) {
            val cancel = cancelPassedSpeech || pendingSpeechCue != null
            invalidateSpeechCue()
            return RouteNavigatorUpdate(null, false, context.offRoute, false, "compassless_turn_unverified",
                guideIndex = guideInstruction.guideIndex, cancelStaleNavigationSpeech = cancel,
                routeAlignmentDiagnostic = context.alignment.diagnostic)
        }
        val compasslessTurnExit = directKakao &&
            (withoutCompass || (playing != null && offeredCompletion?.compasslessTurnExit == true)) &&
            supportsCompasslessTurnExit(context)
        val speaksMappedManeuver = isMappedTurn && !turnAlignment
        if (guideInstruction.directionalCrosswalkApproach && !turnApproach) {
            val cancel = cancelPassedSpeech || pendingSpeechCue != null
            invalidateSpeechCue()
            return RouteNavigatorUpdate(null, false, context.offRoute, false, "crosswalk_approach_unverified",
                cancelStaleNavigationSpeech = cancel, routeAlignmentDiagnostic = context.alignment.diagnostic)
        }
        if (branchRecoveryFixesRemaining > 0 && !turnApproach && !guideInstruction.destinationNotice && !sidewalk) {
            val cancel = cancelPassedSpeech || pendingSpeechCue != null
            if (offeredSpeechCue != null) invalidateSpeechCue()
            if (forceRepeat) manualGuidancePending = true
            return RouteNavigatorUpdate(null, false, context.offRoute, false, "guidance_branch_stabilizing",
                cancelStaleNavigationSpeech = cancel, routeAlignmentDiagnostic = context.alignment.diagnostic)
        }
        val previousTurnAction = offeredGuidanceContext?.instruction?.crosswalkTurnAction
        val enteringTurnApproach = turnApproach && (offeredGuidanceContext?.instruction?.turnApproach != true ||
            offeredSpeechCue?.isMappedTurn != speaksMappedManeuver || previousTurnAction != guideInstruction.crosswalkTurnAction)
        val hardDirectionChange = !turnApproach && hasHardInvalidatedDirectionClaim(nowMs, facingObservation)
        if (hardDirectionChange) {
            resetDirectionRecheckGrace()
            invalidateSpeechCue()
        }
        // Position/order selects the target. Current compass renders it, including stationary
        // manual requests and retries; it must never choose the route branch.
        val rawFacing = RouteFacingGuidance.evaluate(
            context.alignment.bearingDegrees, facingObservation, nowMs,
            context.alignment.bearingUncertaintyDegrees,
        )
        val measuredFacing = gateFacingSource(rawFacing, facingObservation)
        val freshFacing = stabilizeClockSector(measuredFacing, facingObservation)
        val alignmentDiagnostic = context.alignment.diagnostic
        // S08-18-F1: the held bearing only waits for passage; the turn itself is still due.
        val nearPendingTurn = !context.directionOnly && !guideInstruction.passageConfirmation &&
            (turnApproach || alignmentDiagnostic.reason == RouteAlignmentReason.TURN_PASSAGE_PENDING)
        // S08-20: a position beside the leg cannot authorize a movement command.
        val besideRoute = !context.directionOnly && !guideInstruction.passageConfirmation &&
            context.alignment.lateralOffsetBeyondUncertainty
        // A lateral offset does not identify a walkway onto the route. Withhold the command
        // and retire its existing speech grant without replacing it with lateral narration.
        val terminalWithoutBearing = usesRelayBranchPolicy && !context.directionOnly && !sidewalk &&
            alignmentDiagnostic.reason == RouteAlignmentReason.NEAR_ROUTE_END &&
            mayOfferDestinationApproach(currentRoute, guideInstruction) && !hasUnpassedProtectedGuide(currentRoute)
        if (!guideInstruction.destinationNotice && (besideRoute || terminalWithoutBearing)) {
            val cancelSpeech = cancelPassedSpeech || hadPendingDirection
            invalidateSpeechCue()
            return RouteNavigatorUpdate(null, false, context.offRoute, false,
                if (besideRoute) "guidance_lateral_hold" else "guidance_terminal_bearing_unavailable",
                guideIndex = guideInstruction.guideIndex,
                cancelStaleNavigationSpeech = cancelSpeech, routeAlignmentDiagnostic = alignmentDiagnostic)
        }
        if (guideInstruction.turnApproach && !turnApproach) {
            val cancelSpeech = pendingSpeechCue != null
            invalidateSpeechCue()
            return RouteNavigatorUpdate(null, false, context.offRoute, false, "route_match_untrusted",
                cancelStaleNavigationSpeech = cancelSpeech, routeAlignmentDiagnostic = alignmentDiagnostic)
        }
        val relativeDirectionEligible = !guideInstruction.passageConfirmation &&
            !guideInstruction.destinationNotice && !nearPendingTurn && !sidewalk && !compasslessTurnExit
        val geometryOnlyGap = usesRelayBranchPolicy && alignmentDiagnostic.reason == RouteAlignmentReason.NO_ROUTE_BEARING &&
            RouteFacingGuidance.isUsableObservation(facingObservation, nowMs) && facingObservation?.magneticFieldSuspect != true
        val grace = if (isMappedTurn || compasslessTurnExit) {
            // These route-relative actions do not depend on the phone's facing.
            if (enteringTurnApproach) resetDirectionRecheckGrace()
            DirectionContinuity()
        } else if (geometryOnlyGap) {
            // A sound compass cannot resolve missing route geometry. Avoid a compass wait or an invented clock direction.
            resetDirectionRecheckGrace()
            DirectionContinuity()
        } else observeDirectionContinuity(context, nowMs, facingObservation, freshFacing,
            relativeDirectionEligible, firstBadAtMs, facingUnavailableReason)
        val facing = grace.retainedFacing ?: if (grace.withholdFreshReference)
            freshFacing.copy(direction = RouteFacingDirection.UNKNOWN) else freshFacing
        val compassAvailable = grace.retained != null || RouteFacingGuidance.isUsableObservation(facingObservation, nowMs)
        // Use travel relative to the accepted route, never a synthetic device-facing observation.
        val walkingDirection = relativeDirectionEligible && (!compassAvailable || withoutCompass) &&
            facingUnavailableReason != null && facingUnavailableReason != RouteCompassHeadingReason.VALID &&
            context.hasCurrentWalkingDirection(nowMs)
        if (usesRelayBranchPolicy) {
            lastFieldDirectionGateAtMs = nowMs
            lastFieldDirectionGate = when {
                !relativeDirectionEligible -> "not_required"
                grace.retainedFacing != null -> "retained"
                walkingDirection -> "walking_direction"
                facingObservation == null -> "no_observation"
                !compassAvailable -> "unusable_observation"
                context.alignment.bearingDegrees == null -> "no_route_bearing"
                !rawFacing.hasClockReference -> "clock_not_supported"
                !measuredFacing.hasClockReference -> "source_confirmation"
                !freshFacing.hasClockReference -> "sector_confirmation"
                grace.withholdFreshReference -> "recovery_sample_not_confirmed"
                else -> "confirmed"
            }
        }
        val facingClockHour = facing.clockHour.takeUnless {
            guideInstruction.passageConfirmation || guideInstruction.destinationNotice || turnApproach
        }
        val facingClockRange = facing.clockRange.takeUnless {
            guideInstruction.passageConfirmation || guideInstruction.destinationNotice || nearPendingTurn
        }
        val hasFacingReference = facingClockHour != null || facingClockRange != null
        // Observe the episode even while a previous utterance is playing or its delivery is in
        // backoff. Neither repeated checks nor speech retries may restart this waiting period.
        val waitingForDirectionRecheck = grace.waiting && !hasFacingReference && !walkingDirection
        // A usable RV can retain a detected magnetic anomaly while withholding numeric clocks.
        val magneticRecovery = if (grace.retained == null && compassAvailable && facingObservation?.magneticFieldSuspect == true)
            RouteCompassHeadingReason.MAGNETIC_FIELD_ANOMALY.spokenRecovery() else ""
        // S08-8: without a usable observation the compass cause selects one recovery step.
        val unavailableRecovery = if (compassAvailable) "" else facingUnavailableReason?.spokenRecovery().orEmpty()
        val headingCorrection = if (relativeDirectionEligible && magneticRecovery.isEmpty() &&
            facing.direction == RouteFacingDirection.FRONT
        ) {
            when (facingClockHour) {
                11 -> LEFT_HEADING_CORRECTION
                1 -> RIGHT_HEADING_CORRECTION
                else -> null
            }?.takeIf { context.supportsStraightHeadingCorrection() }
        } else null
        val facingMessage = when {
            sidewalk -> guideInstruction.text
            compasslessTurnExit -> COMPASSLESS_CONTINUE_TEXT
            guideInstruction.passageConfirmation || guideInstruction.destinationNotice -> ""
            isMappedTurn -> ""
            turnApproach -> NEAR_PENDING_TURN_PREFIX
            walkingDirection -> if (directKakao) COMPASSLESS_CONTINUE_TEXT else WALKING_DIRECTION_TEXT
            magneticRecovery.isNotEmpty() -> magneticRecovery
            context.directionOnly -> directionReferenceInstruction(
                facing, compassAvailable, alignmentDiagnostic.reason, unavailableRecovery,
            )
            nearPendingTurn -> NEAR_PENDING_TURN_PREFIX
            headingCorrection != null -> headingCorrection
            else -> facingInstruction(
                facing.direction, compassAvailable,
                context.alignment.bearingDegrees != null,
                facingClockHour, alignmentDiagnostic.reason, unavailableRecovery,
            )
        }
        // This reference never speaks a distance. Moving within the same crossing's radius
        // must not reissue it just because an unspoken distance moved to a different band.
        val distanceBand = when {
            guideInstruction.sidewalkCorner -> 1
            sidewalk && guideInstruction.text != PARALLEL_SIDEWALK_STRAIGHT -> 0
            else -> routeGuidanceDistanceBand(guideInstruction.distanceM.takeUnless { guideInstruction.directionalCrosswalkApproach })
        }
        val spokenFacingDirection = when {
            guideInstruction.passageConfirmation || guideInstruction.destinationNotice || turnApproach || compasslessTurnExit -> null
            magneticRecovery.isNotEmpty() -> RouteFacingDirection.UNKNOWN
            !nearPendingTurn && !hasFacingReference -> RouteFacingDirection.UNKNOWN
            else -> facing.direction
        }
        val cueKey = CompletedRouteSpeechCue(guideInstruction.guideIndex, distanceBand, context.directionOnly,
            spokenFacingDirection,
            facingClockHour, guideInstruction.destinationNotice,
            recoveryExplanation = !turnApproach && magneticRecovery.isNotEmpty() &&
                !guideInstruction.passageConfirmation && !guideInstruction.destinationNotice,
            clockRange = facingClockRange, isMappedTurn = isMappedTurn,
            crosswalkTurnAction = guideInstruction.crosswalkTurnAction, turnAlignment = turnAlignment,
            walkingDirection = walkingDirection, parallelSidewalk = sidewalk,
            incomingTurn = incomingTurnText != null, compasslessTurnExit = compasslessTurnExit)
        // Fresh, usable turns must not restart an already playing sentence on the same guide.
        // The playback-start guard still rejects a queued cue with a changed direction.
        // Losing a supported direction revokes it immediately. A neighbouring supported range
        // is ordinary measurement drift, not loss; START still checks exact/range coverage.
        // A clock sector change that is only awaiting its second fresh observation is not a
        // precision loss (S08-5): the measured facing still supports a clock number. Neither is a
        // small turn that only nears a sector edge while the sensor precision still supports one.
        // S08-23: a fresh turn that reverses the offered command's meaning (ahead <-> behind,
        // left <-> right) is handled like lost evidence; adjacent changes still finish speaking.
        // nav-F2: the reversal is also judged by angle, not only by the opposite coarse sector.
        // A recovery sentence did not deliver the now-supported direction. Cancel a queued one,
        // and do not make the first recovered direction wait for a completed explanation's cadence.
        val staleRecoveryExplanation = !nearPendingTurn && !guideInstruction.passageConfirmation &&
            !guideInstruction.destinationNotice && offeredFacing?.hasClockReference == false && hasFacingReference &&
            !(usesRelayBranchPolicy && pendingSpeechCue?.requiresFacingEvidence == false &&
                offeredGuidanceContext?.alignment?.diagnostic?.reason == RouteAlignmentReason.NO_ROUTE_BEARING)
        val straightPathEnded = pendingSpeechCue != null && offeredHeadingCorrection() &&
            headingCorrection == null && !context.supportsStraightHeadingCorrection()
        val facingEvidenceLost = hardDirectionChange || grace.revoked || grace.problemTransition ||
            staleRecoveryExplanation || straightPathEnded ||
            (!turnApproach && !guideInstruction.passageConfirmation && !guideInstruction.destinationNotice &&
                grace.retained == null && offeredFacing?.losesEvidenceTo(measuredFacing, facing) == true)
        val cancelWalkingTransition = pendingSpeechCue != null &&
            offeredCompletion?.walkingDirection?.let { it != walkingDirection } == true
        if ((grace.problemTransition && !walkingDirection) || cancelWalkingTransition) invalidateSpeechCue()
        if (pendingSpeechCue?.let {
                it.routeRevision == context.routeRevision &&
                    (it.directionOnly || it.guideIndex == guideInstruction.guideIndex) &&
                    it.isMappedTurn == speaksMappedManeuver && offeredCompletion?.turnAlignment == turnAlignment
            } == true && !facingEvidenceLost && offeredDestinationNotice == guideInstruction.destinationNotice &&
            offeredCompletion?.compasslessTurnExit == compasslessTurnExit &&
            offeredGuidanceContext?.instruction?.turnApproach == guideInstruction.turnApproach &&
            offeredGuidanceContext?.instruction?.parallelSidewalk == sidewalk &&
            (!sidewalk || offeredFacingMessage == facingMessage) &&
            previousTurnAction == guideInstruction.crosswalkTurnAction
        ) {
            if (forceRepeat) manualGuidancePending = true
            return RouteNavigatorUpdate(null, false, context.offRoute, false, "guidance_in_flight", routeAlignmentDiagnostic = alignmentDiagnostic)
        }
        val previousCue = offeredSpeechCue
        if (previousCue?.guideIndex == guideInstruction.guideIndex &&
            speechRetryNotBeforeMs?.let { nowMs < it } == true &&
            !grace.problemTransition && !enteringTurnApproach
        ) {
            return RouteNavigatorUpdate(null, false, context.offRoute, false, "guidance_retry_wait",
                cancelStaleNavigationSpeech = facingEvidenceLost,
                routeAlignmentDiagnostic = alignmentDiagnostic)
        }
        val sameCue = previousCue != null && previousCue.guideIndex == guideInstruction.guideIndex &&
            previousCue.distanceBand == distanceBand && previousCue.directionOnly == context.directionOnly &&
            offeredDestinationNotice == guideInstruction.destinationNotice &&
            previousCue.isMappedTurn == speaksMappedManeuver && offeredCompletion?.turnAlignment == turnAlignment &&
            previousTurnAction == guideInstruction.crosswalkTurnAction &&
            offeredCompletion?.incomingTurn == cueKey.incomingTurn &&
            offeredCompletion?.compasslessTurnExit == compasslessTurnExit &&
            offeredFacingMessage == facingMessage &&
            offeredPositionEstimateUncertain == context.positionEstimateUncertain
        val requestedRepeat = forceRepeat ||
            (manualGuidancePending && previousCue?.guideIndex == guideInstruction.guideIndex)
        val cancelChangedSpeech = !sameCue && pendingSpeechCue != null
        val fullGuidanceAfterReference = previousCue?.directionOnly == true && !context.directionOnly
        if (!sameCue) invalidateSpeechCue(preserveInformation = pendingInformationUtterance?.cueToken?.let {
            it.routeRevision == context.routeRevision && it.guideIndex == guideInstruction.guideIndex &&
                !context.directionOnly && it.positionEstimateUncertain == context.positionEstimateUncertain
        } == true)
        manualGuidancePending = requestedRepeat
        val cancelStaleSpeech = cancelPassedSpeech || cancelChangedSpeech || cancelWalkingTransition ||
            (hadPendingDirection && (hardDirectionChange || grace.revoked || grace.problemTransition))
        fun noInstruction(reason: String) = RouteNavigatorUpdate(
            null, false, context.offRoute, false, reason,
            cancelStaleNavigationSpeech = cancelStaleSpeech,
            routeAlignmentDiagnostic = alignmentDiagnostic,
        )
        if (pendingSpeechCue != null) return noInstruction("guidance_in_flight")
        // Old relative speech was invalidated above before we suppress a replacement explanation.
        if (waitingForDirectionRecheck) return noInstruction("guidance_facing_recheck_wait")
        val lastGuidance = lastGuidanceAtMs
        val delivered = lastDeliveredDirectionCue
        if (usesRelayBranchPolicy && lastGuidance != null && !manualGuidancePending && !guideAdvanced &&
            !passageConfirmationChanged && nowMs - lastGuidance in 0 until config.periodicFacingGuidanceIntervalMs &&
            delivered?.guideIndex == cueKey.guideIndex &&
            (delivered?.sidewalkStraight == true && cueKey.clockHour == 12 && relativeDirectionEligible ||
                delivered?.clockHour == 12 && !delivered.directionOnly && cueKey.sidewalkStraight)
        ) return noInstruction("guidance_equivalent_straight_recent")
        // A first recovery sample can invalidate the offered explanation before its second
        // sample confirms a clock. The actual completed explanation still delivered no direction.
        val recoveredDirectionAfterCompletedExplanation = relativeDirectionEligible && (hasFacingReference || walkingDirection) &&
            pendingSpeechCue == null && lastDeliveredDirectionCue?.let {
                it.guideIndex == guideInstruction.guideIndex && it.directionOnly == context.directionOnly &&
                    !it.destinationNotice &&
                    !it.walkingDirection && it.facingDirection == RouteFacingDirection.UNKNOWN &&
                    it.clockHour == null && it.clockRange == null
            } == true
        // A supported clock direction needs faster feedback than recovery/overview notices.
        // Keep explicit shorter caller intervals and all evidence/START guards above and below.
        val facingGuidance = relativeDirectionEligible && hasFacingReference && magneticRecovery.isEmpty()
        val minimumIntervalMs = if (facingGuidance)
            minOf(config.guidanceIntervalMs, config.facingGuidanceIntervalMs) else config.guidanceIntervalMs
        val periodicIntervalMs = if (facingGuidance)
            minOf(config.periodicGuidanceIntervalMs, config.periodicFacingGuidanceIntervalMs) else config.periodicGuidanceIntervalMs
        val directionChangedSinceDelivery = facingGuidance && lastGuidance != null &&
            nowMs - lastGuidance >= minimumIntervalMs && lastDeliveredDirectionCue?.let {
                it.guideIndex == cueKey.guideIndex && it.directionOnly == cueKey.directionOnly &&
                    !it.destinationNotice &&
                    (it.clockHour != null || it.clockRange != null) &&
                    (it.facingDirection != cueKey.facingDirection ||
                        it.clockHour != null && cueKey.clockHour != null && it.clockHour != cueKey.clockHour)
            } == true
        // The cadence begins after delivery finishes, and never replaces an in-flight sentence.
        val periodicGuidanceDue = !isMappedTurn && !compasslessTurnExit && !guideInstruction.sidewalkCorner &&
            lastGuidance != null &&
            nowMs - lastGuidance >= periodicIntervalMs
        if (lastGuidance != null && nowMs - lastGuidance < minimumIntervalMs &&
            !periodicGuidanceDue && !manualGuidancePending && !guideAdvanced && !passageConfirmationChanged &&
            !fullGuidanceAfterReference && !staleRecoveryExplanation && !enteringTurnApproach &&
            !recoveredDirectionAfterCompletedExplanation &&
            !grace.problemTransition && !compasslessTurnExit &&
            !(distanceBand in 0..1 && !sameCue)
        ) return noInstruction("guidance_rate_limited")
        val alreadyCompleted = completedSpeechCues.any { it.covers(cueKey) }
        if (alreadyCompleted && !periodicGuidanceDue && !manualGuidancePending &&
            (isMappedTurn || compasslessTurnExit || guideInstruction.sidewalkCorner || (!grace.problemTransition &&
                !recoveredDirectionAfterCompletedExplanation && !directionChangedSinceDelivery))
        ) {
            return noInstruction("guidance_already_completed")
        }
        if (speechRetryNotBeforeMs?.let { nowMs < it } == true) {
            return noInstruction("guidance_retry_wait")
        }
        // Only a newly offered action may preempt optional INFO; the in-flight ACTION and cadence
        // returns above retain their existing behavior. Main applies this cancellation before submit.
        clearInformation(cancelSpeech = true)
        // An overview, arrival/passage notice or route-relative near-turn cue makes no claim
        // about the current camera facing. Only a spoken relative direction owns a facing lease.
        val requiresFacingEvidence = turnAlignment || (!guideInstruction.passageConfirmation &&
            !guideInstruction.destinationNotice && !nearPendingTurn && !compasslessTurnExit && hasFacingReference)
        val directionObservation = grace.retained?.observation ?: facingObservation?.takeIf {
            requiresFacingEvidence && RouteFacingGuidance.isUsableObservation(it, nowMs)
        }
        val token = offeredSpeechCue?.takeUnless {
            it == failedSpeechCue || it == completedSpeechCue ||
                !(it.hasCurrentFacingEvidence(nowMs) || hasCurrentDirectionGrace(it, nowMs)) ||
                it.directionGraceEpisodeId != grace.retained?.let { directionRecheckEpisode?.id }
        } ?: RouteSpeechCueToken(
            routeRevision = routeRevision,
            cueRevision = ++cueRevision,
            guideIndex = guideInstruction.guideIndex,
            distanceBand = distanceBand,
            directionOnly = context.directionOnly,
            routeId = activeRouteId,
            requiresFacingEvidence = requiresFacingEvidence,
            facingObservedAtElapsedRealtimeMs = directionObservation?.observedAtElapsedRealtimeMs,
            facingValidUntilElapsedRealtimeMs =
                grace.retained?.normalValidUntilMs ?:
                    RouteFacingGuidance.observationValidUntilElapsedRealtimeMs(directionObservation, nowMs),
            directionGraceEpisodeId = grace.retained?.let { directionRecheckEpisode?.id },
            directionGraceStartedAtElapsedRealtimeMs = grace.retained?.let { directionRecheckEpisode?.startedAtMs },
            directionGraceDeadlineElapsedRealtimeMs = grace.retained?.let { directionRecheckEpisode?.deadlineMs },
            isMappedTurn = speaksMappedManeuver,
            isCrosswalkApproach = speaksMappedManeuver && guideInstruction.directionalCrosswalkApproach,
            isVerifiedTurnApproach = turnApproach,
        ).also { offeredSpeechCue = it }
        offeredFacingMessage = facingMessage
        offeredFacing = facing.takeUnless { isMappedTurn || guideInstruction.passageConfirmation ||
            guideInstruction.destinationNotice || sidewalk }
            ?.let { if (nearPendingTurn) it.copy(boundedClockRange = null) else it }
        // A completed request to recheck did not deliver a direction action. Retain the raw
        // measured facing separately for the in-flight reversal/precision and playback guards.
        offeredCompletion = cueKey
        offeredDestinationNotice = guideInstruction.destinationNotice
        offeredGuidanceContext = context
        offeredPositionEstimateUncertain = context.positionEstimateUncertain
        // S08-30: deliver the short direction/action separately. Capture non-relative explanation
        // now, but enable its own route/context validator only after this action actually completes.
        val routeStart = includeRouteStartSummary && !context.directionOnly
        val startCue = if (routeStart && !isMappedTurn) "길안내를 시작합니다. " else ""
        val summary = if (routeStart) " 전체 경로는 약 ${currentRoute.summary.distanceM}m입니다." else ""
        val guidanceText = if (incomingTurnText != null) {
            incomingTurnText
        } else if (compasslessTurnExit) {
            COMPASSLESS_CONTINUE_TEXT
        } else if (turnAlignment) {
            if (guideInstruction.sidewalkCorner) {
                "방향이 맞았습니다. 보행로가 이어지면 12시 방향으로 가세요."
            } else {
                val guide = currentRoute.guidePoints[requireNotNull(guideInstruction.guideIndex)]
                if (CrosswalkReferencePolicy.isCrosswalkGuide(guide)) {
                    "방향이 맞았습니다. 횡단보도는 12시 방향입니다. 횡단보도 위치와 신호, 주변을 직접 확인하고 안전할 때 이용하세요."
                } else "방향이 맞았습니다. 12시 방향으로 가세요."
            }
        } else if (guideInstruction.passageConfirmation || guideInstruction.destinationNotice) {
            guideInstruction.text
        } else {
            facingMessage + when {
                turnApproach -> guideInstruction.actionText ?: guideInstruction.text
                walkingDirection -> ""
                magneticRecovery.isNotEmpty() -> ""
                context.directionOnly -> ""
                nearPendingTurn -> guideInstruction.text
                !hasFacingReference -> nextGuideOverview(currentRoute, context) +
                    "방향이 확인되면 안내를 이어갑니다."
                else -> clockGuidanceContinuation(guideInstruction, facing.direction, headingCorrection != null)
            }
        }
        offeredInformationUtterance = summary.trim().takeIf(String::isNotEmpty)?.let {
            RouteInformationUtterance(it, RouteInformationCueToken(
                routeRevision = token.routeRevision,
                routeId = requireNotNull(token.routeId),
                actionCueRevision = token.cueRevision,
                guideIndex = token.guideIndex,
                positionEstimateUncertain = context.positionEstimateUncertain,
            ))
        }
        return RouteNavigatorUpdate(
            instruction = startCue + guidanceText,
            arrived = false,
            offRoute = context.offRoute,
            shouldReroute = false,
            reason = when {
                incomingTurnText != null -> "compassless_turn"
                compasslessTurnExit -> "compassless_turn_exit"
                turnAlignment -> "turn_outgoing_aligned"
                walkingDirection -> WALKING_DIRECTION_GUIDANCE
                sidewalk -> "route_guidance_parallel_sidewalk"
                else -> "route_guidance"
            },
            guideIndex = guideInstruction.guideIndex,
            stepProgressConsistent = context.stepProgressConsistent,
            cancelStaleNavigationSpeech = cancelStaleSpeech,
            speechCueToken = token,
            routeAlignmentDiagnostic = alignmentDiagnostic,
            directionOnly = context.directionOnly,
            facingDiagnostic = RouteFacingSpeechDiagnostic(
                relativeAngleDegrees = measuredFacing.signedDifferenceDegrees?.roundToInt(),
                expression = when {
                    guideInstruction.passageConfirmation || guideInstruction.destinationNotice ||
                        nearPendingTurn || compasslessTurnExit -> RouteFacingExpression.NOT_SPOKEN
                    headingCorrection != null -> RouteFacingExpression.COARSE
                    (if (context.directionOnly) facing.clockHour else facingClockHour) != null -> RouteFacingExpression.CLOCK
                    facingClockRange != null -> RouteFacingExpression.CLOCK_RANGE
                    else -> RouteFacingExpression.UNKNOWN
                },
                clockReferenceKind = facing.clockReferenceKind.takeIf {
                    !guideInstruction.passageConfirmation && !guideInstruction.destinationNotice &&
                        !nearPendingTurn && !compasslessTurnExit
                },
            ),
            infoUtterance = offeredInformationUtterance,
        )
    }

    private fun offeredHeadingCorrection(): Boolean =
        offeredFacingMessage == LEFT_HEADING_CORRECTION || offeredFacingMessage == RIGHT_HEADING_CORRECTION

    private fun RouteGuidanceContext.supportsStraightHeadingCorrection(aheadMarginM: Double = ROUTE_GUIDE_VICINITY_M): Boolean {
        if (directionOnly || offRoute || positionEstimateUncertain ||
            alignment.diagnostic.reason != RouteAlignmentReason.CURRENT_SEGMENT ||
            alignment.lateralOffsetBeyondUncertainty || alignment.beyondPendingTurnVertex ||
            instruction.turnApproach || instruction.passageConfirmation || instruction.destinationNotice ||
            (instruction.distanceM ?: Int.MAX_VALUE).toDouble() <= aheadMarginM
        ) return false
        val match = currentAcceptedRouteMatchFor(guidanceLocation.elapsedRealtimeMs) ?: return false
        val index = match.segmentIndex ?: return false
        if (index != alignment.diagnostic.segmentIndex) return false
        val geometry = routeGeometry ?: return false
        val aheadM = (match.geometricProgressM ?: return false) + aheadMarginM
        // A provider's polyline split is not a turn, but the next 10 m must stay on the same straight leg.
        var last = index
        while (true) {
            val segment = geometry.segments.getOrNull(last) ?: return false
            if (segment.cumulativeM + segment.lengthM >= aheadM) break
            last++
        }
        return sameOrderedStraightSegment(geometry, index, last)
    }

    private fun RouteGuidanceContext.hasCurrentWalkingDirection(nowMs: Long): Boolean {
        val evidence = walkingEvidence ?: return false
        val confirmedAtMs = evidence.confirmedAtMs ?: return false
        return evidence.latest.atMs == latestRouteMatchInputElapsedRealtimeMs && routeGeometryRecovery == null &&
            branchTurnValidUntilMs == null && canDeliverRouteGuidance() &&
            nowMs - evidence.latest.atMs in 0..WALKING_DIRECTION_FIX_AGE_MS &&
            nowMs - confirmedAtMs in 0..WALKING_DIRECTION_LEG_WINDOW_MS
    }

    /** Speech-only projection: never feeds route matching, guide passage, or arrival. */
    private fun departureSidewalkGuidance(
        sample: RouteLocationSample, previous: RouteWalkingEvidence?, nowMs: Long,
    ): RouteGuidanceContext? {
        fun hold(reason: String): RouteGuidanceContext? {
            parallelSidewalkGate = reason
            return null
        }
        val raw = sample.rawLocation
        val filtered = sample.filteredPosition
        val atMs = raw.elapsedRealtimeMs
        if (filtered.elapsedRealtimeMs != atMs || nowMs - atMs !in 0..WALKING_DIRECTION_FIX_AGE_MS ||
            maxOf(raw.accuracyM.toDouble(), filtered.horizontalAccuracyM) > 8.0
        ) return hold("initial_join_position_quality")
        val geometry = routeGeometry ?: return hold("initial_join_missing_geometry")
        val leg = geometry.segments.firstOrNull { it.lengthM > 0.01 } ?: return hold("initial_join_missing_geometry")
        val filteredFix = filtered.toTrustedLocation()
        val rawProjection = projectToSegment(raw, leg.start, leg.end)
        val filteredProjection = projectToSegment(filteredFix, leg.start, leg.end)
        val stationM = filteredProjection.fraction * leg.lengthM
        val offsetM = maxOf(rawProjection.distanceM, filteredProjection.distanceM)
        parallelSidewalkOffsetM = offsetM
        if (offsetM > minOf(KAKAO_DEPARTURE_SIDEWALK_MAX_OFFSET_M, config.offRouteDistanceM))
            return hold("initial_join_offset")
        val toleranceM = hypot(raw.accuracyM.toDouble(), filtered.horizontalAccuracyM).coerceIn(3.0, 8.0)
        if (haversineMeters(raw.latitude, raw.longitude, filteredFix.latitude, filteredFix.longitude) > toleranceM)
            return hold("initial_join_fix_disagreement")
        if (leg.lengthM - stationM <= PARALLEL_SIDEWALK_APPROACH_M + toleranceM)
            return hold("initial_join_near_vertex")
        if (geometry.segments.any { other ->
                other.index != leg.index && other.lengthM > 0.01 &&
                    projectToSegment(filteredFix, other.start, other.end).distanceM <=
                        filteredProjection.distanceM + toleranceM &&
                    !sameOrderedStraightSegment(geometry, leg.index, other.index)
            }) return hold("initial_join_competing_leg")

        val fix = RouteWalkingFix(sample, leg.index, stationM)
        val prior = previous?.takeIf { it.latest.segmentIndex == leg.index &&
            atMs - it.latest.atMs in 1..WALKING_DIRECTION_FIX_AGE_MS }
        if (prior != null && stationM < prior.latest.progressM - 1.0)
            return hold("initial_join_reverse_motion")
        val horizon = prior?.takeIf { atMs - it.anchor.atMs <= PARALLEL_SIDEWALK_MOTION_WINDOW_MS }
        val progressed = horizon != null && stationM - horizon.anchor.progressM > 2.0 &&
            followsParallelSidewalk(horizon.anchor.sample, sample, leg.bearingDeg.toDouble())
        val evidence = when {
            progressed -> RouteWalkingEvidence(fix, fix, confirmedAtMs = atMs)
            horizon != null -> horizon.copy(latest = fix)
            else -> RouteWalkingEvidence(fix, fix)
        }
        parallelSidewalkEvidence = evidence
        if (evidence.confirmedAtMs?.let { atMs - it <= WALKING_DIRECTION_LEG_WINDOW_MS } != true)
            return hold("initial_join_waiting_for_aligned_movement")
        parallelSidewalkGate = "initial_join_parallel"
        return RouteGuidanceContext(routeRevision, raw, filteredFix,
            RouteInstruction(PARALLEL_SIDEWALK_STRAIGHT, null, parallelSidewalk = true),
            RouteAlignmentSelection(RouteAlignmentDiagnostic(RouteAlignmentReason.DEPARTURE_CONNECTOR, leg.index)),
            positionEstimateUncertain = true, offRoute = false, stepProgressConsistent = null,
            directionOnly = true, departureSidewalk = true)
    }

    private fun parallelSidewalkGuidance(
        route: WalkingRoute, sample: RouteLocationSample, onAcceptedRoute: Boolean, acceptedProgress: Pair<Double, Long>?,
        previous: RouteWalkingEvidence?, retainSidewalkStraight: Boolean,
        match: RouteCorridorMatchResult, ambiguousBearing: Boolean, nowMs: Long,
    ): RouteGuidanceContext? {
        fun hold(reason: String): RouteGuidanceContext? {
            parallelSidewalkGate = reason
            return null
        }
        val geometry = routeGeometry ?: return hold("missing_geometry")
        val raw = sample.rawLocation
        val filtered = sample.filteredPosition
        val atMs = raw.elapsedRealtimeMs
        if (atMs != filtered.elapsedRealtimeMs || nowMs - atMs !in 0..WALKING_DIRECTION_FIX_AGE_MS ||
            maxOf(raw.accuracyM.toDouble(), filtered.horizontalAccuracyM) > 8.0) return hold("position_quality")
        val filteredFix = filtered.toTrustedLocation()
        fun sidewalkContext(text: String, guideIndex: Int?, segmentIndex: Int, corner: Boolean = false) =
            RouteGuidanceContext(routeRevision, raw, filteredFix,
                RouteInstruction(text, guideIndex, parallelSidewalk = true, sidewalkCorner = corner),
                RouteAlignmentSelection(RouteAlignmentDiagnostic(RouteAlignmentReason.CURRENT_SEGMENT, segmentIndex)),
                positionEstimateUncertain = true, offRoute = false, stepProgressConsistent = null, directionOnly = true)

        val guide = route.guidePoints.getOrNull(nextGuideIndex)
        val corner = ordinaryTurnAlignments.getOrNull(nextGuideIndex)
        val hour = guide?.ordinaryTurnClockHour()
        val cornerOutgoing = corner?.let { turn ->
            geometry.segments.binarySearch { it.cumulativeM.compareTo(turn.progressM) }
        } ?: -1
        val cornerInbound = geometry.segments.getOrNull(cornerOutgoing - 1)
        fun cornerAction(segmentIndex: Int): RouteGuidanceContext? {
            if (corner == null || cornerInbound == null || hour == null) return null
            // Compare paired positions along the incoming axis, not their lateral snap to it.
            // A point past the corner must not get clamped back onto the turn vertex.
            fun atCorner(latitude: Double, longitude: Double): Boolean {
                val radius = haversineMeters(corner.point.latitude, corner.point.longitude, latitude, longitude)
                val bearing = bearingDegrees(corner.point.latitude, corner.point.longitude, latitude, longitude).toDouble()
                return radius <= PARALLEL_SIDEWALK_MAX_OFFSET_M &&
                    abs(radius * cos(Math.toRadians(bearing - cornerInbound.bearingDeg))) <=
                    MINIMUM_GUIDE_PASSAGE_MARGIN_M
            }
            if (!atCorner(raw.latitude, raw.longitude) ||
                !atCorner(filtered.point.latitude, filtered.point.longitude)
            ) return null
            // Conditional instruction only. Do not assert a connection, a crossing, or passage.
            return sidewalkContext(
                "보행로가 이어지는 곳에서 ${hour}시 방향으로 꺾으세요. 차도로 들어가지 마세요.",
                nextGuideIndex, segmentIndex, corner = true,
            )
        }
        // The walker can turn in place: keep the same qualified corner with fresh paired
        // positions even when forward-motion evidence no longer accumulates.
        val cornerCuePlaying = pendingSpeechCue?.guideIndex == nextGuideIndex &&
            offeredGuidanceContext?.instruction?.sidewalkCorner == true
        if (route.provider == KAKAO_WALKING_PROVIDER && guide != null && cornerInbound != null &&
            !CrosswalkReferencePolicy.isCrosswalkGuide(guide) && !ambiguousBearing &&
            (cornerCuePlaying || recentSidewalkTurn(nextGuideIndex, nowMs) != null) &&
            (!onAcceptedRoute || !turnHasOutgoingEvidence(guide, guideProgressDistancesM.getOrNull(nextGuideIndex)))
        ) {
            val nearbyLegs = (cornerOutgoing - 2).coerceAtLeast(0)..cornerOutgoing
            val segment = match.segmentIndex ?: cornerInbound.index.takeIf { match.reason == RouteMatchReason.CORRIDOR_OUTSIDE }
            if (segment != null && segment in nearbyLegs &&
                match.competingSegmentIndex?.let { it !in nearbyLegs } != true &&
                match.reason != RouteMatchReason.AMBIGUOUS_CANDIDATES
            ) cornerAction(segment)?.let { action ->
                parallelSidewalkEvidence = previous
                parallelSidewalkGate = "sidewalk_turn_alignment"
                parallelSidewalkOffsetM = match.crossTrackDistanceM
                parallelSidewalkRemainingM = 0.0
                return action
            }
        }
        val orderedSidewalk = match.takeIf { it.reason == RouteMatchReason.ORDERED_SIDEWALK }
        fun orderedCornerReference(): RouteGuidanceContext? {
            if (orderedSidewalk == null || guide == null || corner == null || hour == null ||
                CrosswalkReferencePolicy.isCrosswalkGuide(guide)
            ) return null
            val station = orderedSidewalk.geometricProgressM ?: return null
            val segment = orderedSidewalk.segmentIndex ?: return null
            if (abs(corner.progressM - station) > MINIMUM_GUIDE_PASSAGE_MARGIN_M ||
                !sample.rawTurnRadiusDistanceM(corner.point).insideRawTurnRadius()
            ) return null
            val action = cornerAction(segment) ?: return null
            parallelSidewalkGate = "ordered_sidewalk_turn"
            parallelSidewalkOffsetM = orderedSidewalk.crossTrackDistanceM
            parallelSidewalkRemainingM = corner.progressM - station
            return action
        }
        fun holdOrOrdered(reason: String) = orderedCornerReference() ?: hold(reason)
        val reference = previous?.takeIf { atMs - it.latest.atMs in 1..WALKING_DIRECTION_FIX_AGE_MS }
        val referenceM = reference?.latest?.progressM ?: acceptedProgress?.first ?: return holdOrOrdered("no_ordered_anchor")
        val referenceAtMs = reference?.latest?.atMs ?: acceptedProgress?.second ?: return holdOrOrdered("no_ordered_anchor")
        val elapsed = atMs - referenceAtMs
        if (elapsed !in 1..PARALLEL_SIDEWALK_MOTION_WINDOW_MS) return holdOrOrdered("anchor_expired")
        // A nearby incoming/outgoing split can alternate as the matcher winner. Keep the
        // pending mapped corner tied to its inbound leg for speech only; never accept the snap.
        val pinnedInbound = corner?.takeIf {
            route.provider == KAKAO_WALKING_PROVIDER && guide != null && hour != null &&
                !CrosswalkReferencePolicy.isCrosswalkGuide(guide) &&
                it.progressM - referenceM in -2.0..PARALLEL_SIDEWALK_APPROACH_M &&
                sample.rawTurnRadiusDistanceM(it.point).insideRawTurnRadius() &&
                sample.turnRadiusDistanceM(it.point) <= PARALLEL_SIDEWALK_MAX_OFFSET_M
        }?.let {
            val outgoing = cornerOutgoing
            val nearbyLegs = (outgoing - 2).coerceAtLeast(0)..outgoing
            val knownAdjacent = match.segmentIndex?.let { index -> index in nearbyLegs } == true &&
                (match.competingSegmentIndex?.let { index -> index in nearbyLegs }
                    ?: (match.reason != RouteMatchReason.AMBIGUOUS_CANDIDATES))
            if (!knownAdjacent || onAcceptedRoute &&
                (match.segmentIndex != outgoing || turnHasOutgoingEvidence(
                    requireNotNull(guide), guideProgressDistancesM.getOrNull(nextGuideIndex)))
            ) null else cornerInbound
        }
        if (ambiguousBearing && pinnedInbound == null) return holdOrOrdered("sidewalk_bearing_ambiguous")
        val reachM = elapsed / 1_000.0 * progressPriorSpeedBoundMps + filtered.horizontalAccuracyM
        val minStation = (referenceM - 2.0).coerceAtLeast(0.0)
        val maxStation = referenceM + reachM
        val segments = geometry.segments
        // The speech lane projects onto the ordered geometry, not the matcher’s current winner.
        // Search only the distance reachable on foot from this lane’s last observation (or its verified seed).
        val start = segments.binarySearch { it.cumulativeM.compareTo(minStation) }
        var index = (if (start >= 0) start - 1 else -start - 2).coerceAtLeast(0)
        var bestOffset = Double.POSITIVE_INFINITY
        var bestIndex = -1
        var bestStation = 0.0
        while (index < segments.size) {
            val leg = segments[index++]
            if (leg.cumulativeM > maxStation || pinnedInbound != null && leg.index > pinnedInbound.index) break
            if (leg.lengthM <= 0.01 || pinnedInbound != null &&
                abs((leg.bearingDeg - pinnedInbound.bearingDeg + 540.0) % 360.0 - 180.0) >
                    PARALLEL_SIDEWALK_MAX_BEARING_ERROR_DEG
            ) continue
            val projection = projectToSegment(filteredFix, leg.start, leg.end)
            val station = leg.cumulativeM + projection.fraction * leg.lengthM
            if (projection.distanceM >= bestOffset || projection.distanceM > PARALLEL_SIDEWALK_MAX_OFFSET_M ||
                station !in minStation..maxStation) continue
            val rawProjection = projectToSegment(raw, leg.start, leg.end)
            if (rawProjection.distanceM > PARALLEL_SIDEWALK_MAX_OFFSET_M ||
                pinnedInbound != null && abs(rawProjection.fraction - projection.fraction) * leg.lengthM >
                    hypot(raw.accuracyM.toDouble(), filtered.horizontalAccuracyM).coerceIn(3.0, 8.0)
            ) continue
            bestOffset = projection.distanceM
            bestIndex = leg.index
            bestStation = station
        }
        if (bestIndex < 0) return holdOrOrdered("outside_ordered_sidewalk_window")
        parallelSidewalkOffsetM = bestOffset
        val fix = RouteWalkingFix(sample, bestIndex, bestStation)
        val leg = geometry.segments[fix.segmentIndex]
        val prior = reference?.takeIf { fix.segmentIndex >= it.anchor.segmentIndex &&
            (it.anchor.segmentIndex..fix.segmentIndex).all { index ->
                val between = geometry.segments[index]
                between.lengthM <= 0.01 || abs((between.bearingDeg - leg.bearingDeg + 540.0) % 360.0 - 180.0) <=
                    PARALLEL_SIDEWALK_MAX_BEARING_ERROR_DEG
            }
        }
        val horizon = prior?.takeIf { atMs - it.anchor.atMs <= PARALLEL_SIDEWALK_MOTION_WINDOW_MS }
        if (prior != null && fix.progressM < prior.latest.progressM - 1.0) {
            val before = prior.latest.sample.rawLocation
            val rawDisplacement = haversineMeters(before.latitude, before.longitude, raw.latitude, raw.longitude)
            val rawCourse = bearingDegrees(before.latitude, before.longitude, raw.latitude, raw.longitude)
            if (rawDisplacement >= 1.5 && abs((rawCourse - leg.bearingDeg + 540.0) % 360.0 - 180.0) > 120.0) {
                return hold("reverse_motion")
            }
        }
        val anchor = horizon?.anchor
        val progressed = anchor != null && fix.progressM - anchor.progressM > 2.0 &&
            followsParallelSidewalk(anchor.sample, sample, leg.bearingDeg.toDouble())
        val acceptedHere = onAcceptedRoute && bestOffset <= 8.0
        val acceptedSince = if (acceptedHere) reference?.acceptedSinceMs ?: atMs else null
        val evidence = when {
            progressed -> RouteWalkingEvidence(fix, fix, confirmedAtMs = atMs, acceptedSinceMs = acceptedSince)
            horizon != null -> horizon.copy(latest = fix, acceptedSinceMs = acceptedSince)
            else -> RouteWalkingEvidence(fix, fix, acceptedSinceMs = acceptedSince)
        }
        parallelSidewalkEvidence = evidence
        // Refresh the paired incoming evidence even while the matcher still supplies its
        // own corner reference, so the next ambiguous fix can inherit real motion.
        orderedCornerReference()?.let { return it }
        val finishingStraight = pendingSpeechCue != null && offeredCompletion?.sidewalkStraight == true
        if (acceptedSince != null && (!retainSidewalkStraight ||
                atMs - acceptedSince >= PARALLEL_SIDEWALK_REJOIN_STABLE_MS && !finishingStraight)
        ) return hold("accepted_route")
        val pendingCorner = pinnedInbound != null && pendingSpeechCue?.guideIndex == nextGuideIndex &&
            offeredGuidanceContext?.instruction?.sidewalkCorner == true
        val motionWindow = if (pendingCorner) PARALLEL_SIDEWALK_MOTION_WINDOW_MS else WALKING_DIRECTION_LEG_WINDOW_MS
        if (evidence.confirmedAtMs?.let { atMs - it <= motionWindow } != true)
            return hold("waiting_for_aligned_movement")
        if (pinnedInbound != null && hour != null &&
            corner.progressM - bestStation <= PARALLEL_SIDEWALK_CORNER_REFERENCE_M
        ) {
            cornerAction(fix.segmentIndex)?.let { action ->
                parallelSidewalkRemainingM = corner.progressM - bestStation
                parallelSidewalkGate = "sidewalk_turn_at_corner"
                return action
            }
        }
        if (ambiguousBearing) return hold("sidewalk_bearing_ambiguous")

        val guideProgressM = guideProgressDistancesM.getOrNull(nextGuideIndex)
            ?: route.summary.distanceM.toDouble().takeIf { guide == null } ?: return hold("guide_progress_missing")
        val remainingM = guideProgressM - scaleGeometricProgressToRouteSummary(route, geometry, fix.progressM)
        parallelSidewalkRemainingM = remainingM
        if (remainingM < -3.0) return hold("unverified_guide_passage")
        val near = remainingM <= PARALLEL_SIDEWALK_APPROACH_M
        if (near && acceptedHere) return hold("accepted_route")
        val text = if (near) {
            val protected = guide?.takeIf(::isProtectedGuide) ?: return hold("no_safe_preview")
            if (route.provider == KAKAO_WALKING_PROVIDER && corner != null && hour != null &&
                !CrosswalkReferencePolicy.isCrosswalkGuide(protected)
            ) "곧 경로 기준 ${hour}시 방향 회전입니다."
            else {
                val overview = protected.maneuverOverview(null) ?: return hold("no_safe_preview")
                if (CrosswalkReferencePolicy.isCrosswalkGuide(protected)) overview
                else "$overview 실제 보행로와 건널 수 있는 곳을 확인하세요."
            }
        } else PARALLEL_SIDEWALK_STRAIGHT
        parallelSidewalkGate = when {
            near -> "turn_preview"
            acceptedHere -> "straight_rejoin_hold"
            else -> "straight"
        }
        return sidewalkContext(text, nextGuideIndex.takeIf { guide != null }, fix.segmentIndex)
    }

    private fun followsParallelSidewalk(
        before: RouteLocationSample, after: RouteLocationSample, routeBearing: Double,
    ): Boolean {
        val intervalS = (after.rawLocation.elapsedRealtimeMs - before.rawLocation.elapsedRealtimeMs) / 1_000.0
        if (intervalS <= 0.0) return false
        fun follows(previous: TrustedLocation, current: TrustedLocation): Boolean {
            val distance = haversineMeters(previous.latitude, previous.longitude, current.latitude, current.longitude)
            if (distance / intervalS !in 0.35..3.5 ||
                distance <= maxOf(3.0, hypot(previous.accuracyM.toDouble(), current.accuracyM.toDouble()))
            ) return false
            val course = bearingDegrees(previous.latitude, previous.longitude, current.latitude, current.longitude)
            return abs((course - routeBearing + 540.0) % 360.0 - 180.0) <= PARALLEL_SIDEWALK_MAX_BEARING_ERROR_DEG
        }
        return follows(before.rawLocation, after.rawLocation) &&
            follows(before.filteredPosition.toTrustedLocation(), after.filteredPosition.toTrustedLocation())
    }

    private fun observeWalkingDirection(
        currentRoute: WalkingRoute, context: RouteGuidanceContext, sample: RouteLocationSample,
        match: RouteCorridorMatchResult, previousContext: RouteGuidanceContext?, nowMs: Long,
    ): RouteWalkingEvidence? {
        val atMs = sample.rawLocation.elapsedRealtimeMs
        val radiusM = maxOf(sample.rawLocation.accuracyM.toDouble(), sample.filteredPosition.horizontalAccuracyM)
        if (nowMs - atMs !in 0..WALKING_DIRECTION_FIX_AGE_MS || !radiusM.isFinite() ||
            !context.supportsStraightHeadingCorrection(ROUTE_GUIDE_VICINITY_M + radiusM) ||
            context.alignment.bearingUncertaintyDegrees > 1.0 || match.isBranchPending() ||
            (match.crossTrackDistanceM ?: Double.POSITIVE_INFINITY) >
                sample.filteredPosition.horizontalAccuracyM.coerceIn(1.0, WALKING_DIRECTION_MAX_OFFSET_M)
        ) return null
        // Crossing guides can be straight in the shape. Check both sides of the current guide boundary.
        for (index in nextGuideIndex - 1..nextGuideIndex) {
            val guide = currentRoute.guidePoints.getOrNull(index) ?: continue
            if (isProtectedGuide(guide) && (sample.rawTurnRadiusDistanceM(guide.point) <= RAW_TURN_VICINITY_M + radiusM ||
                    sample.turnRadiusDistanceM(guide.point) <= ROUTE_GUIDE_VICINITY_M + radiusM)) return null
        }
        val segmentIndex = match.segmentIndex ?: return null
        val geometry = routeGeometry ?: return null
        val segment = geometry.segments.getOrNull(segmentIndex) ?: return null
        val rawOffsetM = projectToSegment(sample.rawLocation, segment.start, segment.end).distanceM
        if (rawOffsetM > sample.rawLocation.accuracyM.toDouble().coerceIn(1.0, WALKING_DIRECTION_MAX_OFFSET_M)) return null
        val progressM = match.geometricProgressM ?: return null
        val behindM = (progressM - ROUTE_GUIDE_VICINITY_M - radiusM).coerceAtLeast(0.0)
        var firstStraightIndex = segmentIndex
        while (firstStraightIndex > 0 && geometry.segments[firstStraightIndex].cumulativeM > behindM) firstStraightIndex--
        if (!sameOrderedStraightSegment(geometry, firstStraightIndex, segmentIndex)) return null
        val current = RouteWalkingFix(sample, segmentIndex, progressM)
        val previous = previousContext?.walkingEvidence
        val seed = RouteWalkingEvidence(current, current)
        if (previous == null || atMs - previous.latest.atMs !in 1..WALKING_DIRECTION_FIX_AGE_MS ||
            !sameOrderedStraightSegment(geometry, previous.latest.segmentIndex, segmentIndex) ||
            !current.follows(previous.latest, segment.bearingDeg.toDouble(), qualifiedLeg = false) ||
            atMs - previous.anchor.atMs > WALKING_DIRECTION_LEG_WINDOW_MS
        ) return seed
        // Confirmation needs two non-overlapping, independently moving legs. Frequent fixes may
        // extend an unfinished leg, but replayed or stopped/reversed fixes cannot keep it alive.
        if (!current.follows(previous.anchor, segment.bearingDeg.toDouble(), qualifiedLeg = true)) {
            return previous.copy(latest = current)
        }
        val confirmedAtMs = atMs.takeIf { previous.hasQualifiedLeg }
        return RouteWalkingEvidence(current, current, hasQualifiedLeg = true, confirmedAtMs = confirmedAtMs)
    }

    private fun compassUnavailable(observation: RouteFacingObservation?, nowMs: Long): Boolean =
        !RouteFacingGuidance.isUsableObservation(observation, nowMs) || observation?.magneticFieldSuspect == true

    private fun verifiedIncomingTurnText(context: RouteGuidanceContext): String? {
        if (branchRecoveryFixesRemaining > 0 || branchTurnValidUntilMs != null || routeGeometryRecovery != null ||
            !context.supportsTurnApproach()
        ) return null
        val index = context.instruction.guideIndex ?: return null
        val guide = route?.guidePoints?.getOrNull(index) ?: return null
        val sample = latestLocationSample ?: return null
        val match = currentAcceptedRouteMatchFor(sample.filteredPosition.elapsedRealtimeMs) ?: return null
        if (match.isBranchPending()) return null
        if (context.instruction.directionalCrosswalkApproach) {
            val hour = guide.directionalCrosswalkHour() ?: return null
            if (!context.instruction.crosswalkTurnAction) return null
            return "${INCOMING_TURN_PREFIX}${hour}시 방향에 횡단보도가 있습니다. 주변을 직접 확인해 주세요."
        }
        val corner = ordinaryTurnAlignments.getOrNull(index) ?: return null
        if (!match.isWithinTurnVicinity(sample, corner)) return null
        return guide.maneuverInstruction()?.let { INCOMING_TURN_PREFIX + it }
    }

    /** START still needs verified approach. Keep ownership through DONE if the fresh fix
     * merely moves the same maneuver from approach to passage while its sentence is playing. */
    private fun supportsIncomingTurnCompletion(context: RouteGuidanceContext, index: Int): Boolean {
        if (nextGuideIndex !in index..(index + 1) || context.directionOnly || context.offRoute ||
            context.positionEstimateUncertain || context.alignment.lateralOffsetBeyondUncertainty ||
            branchRecoveryFixesRemaining > 0 || branchTurnValidUntilMs != null || routeGeometryRecovery != null
        ) return false
        val sample = latestLocationSample ?: return false
        val match = currentAcceptedRouteMatchFor(context.guidanceLocation.elapsedRealtimeMs) ?: return false
        val corner = directionalCrosswalkTurns.getOrNull(index) ?: ordinaryTurnAlignments.getOrNull(index) ?: return false
        val progress = match.geometricProgressM ?: return false
        return !match.isBranchPending() && sample.rawTurnRadiusDistanceM(corner.point).insideRawTurnRadius() &&
            progress - corner.progressM in -TURN_COMMAND_PROGRESS_WINDOW_M..TURN_ALIGNMENT_FINISH_PROGRESS_M
    }

    private fun supportsCompasslessTurnExit(context: RouteGuidanceContext): Boolean {
        if (context.directionOnly || context.offRoute || context.positionEstimateUncertain ||
            context.alignment.lateralOffsetBeyondUncertainty || context.instruction.turnApproach ||
            context.instruction.passageConfirmation || context.instruction.destinationNotice ||
            branchRecoveryFixesRemaining > 0 || branchTurnValidUntilMs != null || routeGeometryRecovery != null
        ) return false
        val index = nextGuideIndex - 1
        val station = guideProgressDistancesM.getOrNull(index) ?: return false
        if (lastPassedImportantTurnGuideProgressM != station ||
            completedSpeechCues.none { it.guideIndex == index && it.incomingTurn }
        ) return false
        val corner = directionalCrosswalkTurns.getOrNull(index) ?: ordinaryTurnAlignments.getOrNull(index) ?: return false
        val match = currentAcceptedRouteMatchFor(context.guidanceLocation.elapsedRealtimeMs) ?: return false
        if (match.isBranchPending()) return false
        val progress = match.geometricProgressM ?: return false
        val leg = match.segmentIndex?.let { routeGeometry?.segments?.getOrNull(it) } ?: return false
        val raw = projectToSegment(context.rawLocation, corner.point, leg.end)
        return progress - corner.progressM in
            context.guidanceLocation.accuracyM.toDouble()..TURN_ALIGNMENT_FINISH_PROGRESS_M &&
            leg.cumulativeM + leg.lengthM > corner.progressM &&
            abs((leg.bearingDeg - corner.outgoingBearingDegrees + 540.0) % 360.0 - 180.0) <=
                TURN_ALIGNMENT_MAX_BEARING_ERROR_DEG &&
            raw.distanceM <= maxOf(1.0, context.rawLocation.accuracyM.toDouble()) &&
            raw.fraction * (leg.cumulativeM + leg.lengthM - corner.progressM) > context.rawLocation.accuracyM
    }

    private fun RouteGuidanceContext.hasTurnApproachContext(): Boolean =
        instruction.turnApproach && !directionOnly && !offRoute &&
            !positionEstimateUncertain && !alignment.lateralOffsetBeyondUncertainty &&
            alignment.diagnostic.reason != RouteAlignmentReason.BRANCH_AMBIGUOUS &&
            alignment.diagnostic.reason != RouteAlignmentReason.BRANCH_CHANGE_PENDING

    private fun RouteGuidanceContext.supportsTurnApproach(): Boolean =
        hasTurnApproachContext() &&
            currentAcceptedRouteMatchFor(guidanceLocation.elapsedRealtimeMs)?.crossTrackDistanceM?.let {
                it <= maxOf(8.0, guidanceLocation.accuracyM.toDouble())
            } == true

    private fun recentSidewalkTurn(guideIndex: Int, nowMs: Long): SidewalkTurnDelivery? =
        sidewalkTurnDelivery?.takeIf {
            it.guideIndex == guideIndex && nowMs - it.spokenAtMs in 0L..PARALLEL_SIDEWALK_MOTION_WINDOW_MS
        }

    private fun sidewalkTurnAlignmentTarget(context: RouteGuidanceContext, guideIndex: Int): RouteDirectionalTurn? =
        ordinaryTurnAlignments.getOrNull(guideIndex).takeIf {
            context.instruction.sidewalkCorner && context.instruction.guideIndex == guideIndex &&
                nextGuideIndex == guideIndex && !context.offRoute
        }

    private fun turnAlignmentTarget(context: RouteGuidanceContext): RouteDirectionalTurn? {
        if (branchTurnValidUntilMs != null || !context.instruction.mappedTurn || !context.supportsTurnApproach()) return null
        val guideIndex = context.instruction.guideIndex ?: return null
        if (context.instruction.directionalCrosswalkApproach && !context.instruction.crosswalkTurnAction) return null
        val corner = directionalCrosswalkTurns.getOrNull(guideIndex)
            ?: ordinaryTurnAlignments.getOrNull(guideIndex) ?: return null
        val sample = latestLocationSample ?: return null
        val match = currentAcceptedRouteMatchFor(sample.filteredPosition.elapsedRealtimeMs) ?: return null
        // The shared turn radius tolerates GPS drift. Ordinary straight-ahead commands still
        // require close route progress. The earlier crosswalk cue only identifies the crossing
        // and asks the user to verify it; it does not confirm passage or authorize crossing.
        val aheadMarginM = if (context.instruction.crosswalkTurnAction) CROSSWALK_ALIGNMENT_AHEAD_MARGIN_M
            else TURN_ALIGNMENT_AHEAD_MARGIN_M
        return corner.takeIf {
            !sample.navigationOnly && sample.turnRadiusDistanceM(corner.point).insideTurnRadius() &&
                sample.rawTurnRadiusDistanceM(corner.point).insideRawTurnRadius() &&
                match.geometricProgressM?.let { it >= corner.progressM - aheadMarginM } == true
        }
    }

    /** Ordinary guide/passage transitions must not replace a still-valid outgoing command. */
    private fun turnAlignmentPlaybackTarget(context: RouteGuidanceContext): RouteDirectionalTurn? {
        val guideIndex = offeredSpeechCue?.guideIndex ?: return null
        val previous = offeredGuidanceContext ?: return null
        if (context.routeRevision != previous.routeRevision) return null
        if (previous.instruction.sidewalkCorner) return sidewalkTurnAlignmentTarget(context, guideIndex)
        if (context.directionOnly || context.offRoute ||
            context.positionEstimateUncertain || context.alignment.lateralOffsetBeyondUncertainty ||
            branchRecoveryFixesRemaining > 0 || branchTurnValidUntilMs != null
        ) return null
        if (nextGuideIndex == guideIndex &&
            context.instruction.crosswalkTurnAction == previous.instruction.crosswalkTurnAction
        ) turnAlignmentTarget(context)?.let { return it }
        if (nextGuideIndex !in guideIndex..(guideIndex + 1) ||
            (nextGuideIndex != guideIndex && context.instruction.turnApproach)
        ) return null
        val corner = directionalCrosswalkTurns.getOrNull(guideIndex)
            ?: ordinaryTurnAlignments.getOrNull(guideIndex) ?: return null
        val match = currentAcceptedRouteMatchFor(context.guidanceLocation.elapsedRealtimeMs) ?: return null
        val progress = match.geometricProgressM ?: return null
        val leg = match.segmentIndex?.let { routeGeometry?.segments?.getOrNull(it) } ?: return null
        if (progress < corner.progressM || progress - corner.progressM > TURN_ALIGNMENT_FINISH_PROGRESS_M ||
            leg.cumulativeM + leg.lengthM <= corner.progressM ||
            abs((leg.bearingDeg - corner.outgoingBearingDegrees + 540.0) % 360.0 - 180.0) >
                TURN_ALIGNMENT_MAX_BEARING_ERROR_DEG ||
            (match.crossTrackDistanceM ?: Double.POSITIVE_INFINITY) > maxOf(8.0, context.guidanceLocation.accuracyM.toDouble()) ||
            projectToSegment(context.rawLocation, leg.start, leg.end).distanceM >
                maxOf(8.0, context.rawLocation.accuracyM.toDouble())
        ) return null
        return corner
    }

    private fun turnAlignmentPlaybackSupported(
        context: RouteGuidanceContext, token: RouteSpeechCueToken, facing: RouteFacingObservation?, nowMs: Long,
    ): Boolean = facing != null &&
        (if (offeredGuidanceContext?.instruction?.sidewalkCorner == true)
            token.guideIndex?.let { recentSidewalkTurn(it, nowMs) }?.let { observationAfterTurn ->
                facing.observedAtElapsedRealtimeMs >= observationAfterTurn.spokenAtMs
            } == true else true) &&
        facing.observedAtElapsedRealtimeMs >= (token.facingObservedAtElapsedRealtimeMs ?: Long.MAX_VALUE) &&
        turnAlignmentPlaybackTarget(context)?.let { outgoingHeadingAligned(it, facing, nowMs) } == true

    private fun outgoingHeadingAligned(target: RouteDirectionalTurn, observation: RouteFacingObservation?, nowMs: Long): Boolean {
        if (observation == null || observation.magneticFieldSuspect ||
            observation.angularRateDegreesPerSecond?.let { it > TURN_ALIGNMENT_MAX_ROTATION_DEG_PER_SEC } == true
        ) return false
        val facing = RouteFacingGuidance.evaluateRaw(target.outgoingBearingDegrees, observation, nowMs)
        return facing.direction == RouteFacingDirection.FRONT &&
            facing.signedDifferenceDegrees?.let { abs(it) <= TURN_ALIGNMENT_MAX_BEARING_ERROR_DEG } == true
    }

    private fun updateTurnAlignment(context: RouteGuidanceContext, facing: RouteFacingObservation?, nowMs: Long): Boolean {
        val guideIndex = context.instruction.guideIndex
        val sidewalk = context.instruction.sidewalkCorner
        val deliveredSidewalk = if (sidewalk && guideIndex != null) recentSidewalkTurn(guideIndex, nowMs) else null
        val target = if (sidewalk) guideIndex?.let { sidewalkTurnAlignmentTarget(context, it) }
            else turnAlignmentTarget(context)
        val turnAlreadySpoken = if (sidewalk) deliveredSidewalk != null && facing != null &&
            facing.observedAtElapsedRealtimeMs >= deliveredSidewalk.spokenAtMs
        else completedSpeechCues.any {
            it.guideIndex == guideIndex && it.isMappedTurn && !it.turnAlignment &&
                it.crosswalkTurnAction == context.instruction.crosswalkTurnAction
        }
        if (guideIndex == null || target == null || facing == null || !turnAlreadySpoken ||
            pendingSpeechCue?.isMappedTurn == true || !outgoingHeadingAligned(target, facing, nowMs)
        ) {
            turnAlignmentObservation = null
            return false
        }
        val atMs = facing.observedAtElapsedRealtimeMs
        val prior = turnAlignmentObservation
        if (prior == null || prior.guideIndex != guideIndex || atMs < prior.latestAtMs ||
            atMs - prior.latestAtMs > TURN_ALIGNMENT_MAX_SAMPLE_GAP_MS
        ) {
            turnAlignmentObservation = TurnAlignmentObservation(guideIndex, atMs, atMs)
            return false
        }
        if (atMs > prior.latestAtMs) turnAlignmentObservation = prior.copy(latestAtMs = atMs)
        return atMs - prior.firstAtMs >= TURN_ALIGNMENT_SETTLE_MS
    }

    private fun offeredContextStillSupports(current: RouteGuidanceContext): Boolean {
        val previous = offeredGuidanceContext ?: return false
        if (previous.instruction.parallelSidewalk || current.instruction.parallelSidewalk) {
            return previous.routeRevision == current.routeRevision &&
                previous.instruction == current.instruction
        }
        if (offeredCompletion?.turnAlignment == true) return turnAlignmentPlaybackTarget(current) != null
        if (offeredCompletion?.compasslessTurnExit == true) return supportsCompasslessTurnExit(current)
        if (offeredCompletion?.incomingTurn == true && verifiedIncomingTurnText(current) == null) return false
        if (offeredSpeechCue?.isMappedTurn == true) {
            // No distance or bearing is spoken. Fresh accepted fixes can move across the
            // same vertex without replacing the maneuver before its passage is proven.
            return previous.routeRevision == current.routeRevision &&
                previous.instruction.guideIndex == current.instruction.guideIndex &&
                previous.instruction.crosswalkTurnAction == current.instruction.crosswalkTurnAction &&
                current.instruction.mappedTurn && (current.supportsTurnApproach() ||
                    (branchTurnValidUntilMs != null && pendingSpeechCue == offeredSpeechCue && current.hasTurnApproachContext()))
        }
        return previous.routeRevision == current.routeRevision &&
            previous.instruction.guideIndex == current.instruction.guideIndex &&
            previous.directionOnly == current.directionOnly &&
            sameOrderedStraightSegment(routeGeometry, previous.alignment.diagnostic.segmentIndex,
                current.alignment.diagnostic.segmentIndex) &&
            previous.alignment.diagnostic.reason == current.alignment.diagnostic.reason &&
            previous.alignment.lateralOffsetBeyondUncertainty == current.alignment.lateralOffsetBeyondUncertainty &&
            previous.alignment.beyondPendingTurnVertex == current.alignment.beyondPendingTurnVertex &&
            previous.instruction.passageConfirmation == current.instruction.passageConfirmation &&
            previous.instruction.turnApproach == current.instruction.turnApproach &&
            previous.instruction.destinationNotice == current.instruction.destinationNotice &&
            previous.positionEstimateUncertain == current.positionEstimateUncertain && previous.offRoute == current.offRoute &&
            (offeredCompletion?.walkingDirection == true || distanceStillSupported(previous, current))
    }

    private fun distanceStillSupported(previous: RouteGuidanceContext, current: RouteGuidanceContext): Boolean {
        if (previous.instruction.distanceM == null || current.instruction.distanceM == null)
            return previous.instruction.distanceM == current.instruction.distanceM
        val previousDistance = previous.instruction.distanceM ?: return false
        val currentDistance = current.instruction.distanceM ?: return false
        fun positionAllowance(context: RouteGuidanceContext): Double =
            maxOf(context.rawLocation.accuracyM.toDouble(), context.guidanceLocation.accuracyM.toDouble()) +
                haversineMeters(context.rawLocation.latitude, context.rawLocation.longitude,
                    context.guidanceLocation.latitude, context.guidanceLocation.longitude)
        // Both displayed distances were rounded to metres. This is the same positional
        // allowance used for the nearest-point bearing, not a newly claimed GPS accuracy.
        val allowance = positionAllowance(previous) + positionAllowance(current) + 1.0
        return allowance.isFinite() && allowance >= 0.0 &&
            abs(previousDistance.toDouble() - currentDistance) <= allowance
    }

    private fun observeDirectionContinuity(
        context: RouteGuidanceContext,
        nowMs: Long,
        observation: RouteFacingObservation?,
        facing: RouteFacingGuidanceResult,
        eligible: Boolean,
        firstBadAtMs: Long?,
        unavailableReason: RouteCompassHeadingReason?,
    ): DirectionContinuity {
        val timeRegressed = nowMs < 0L || lastDirectionCheckedAtMs?.let { nowMs < it } == true
        val targetChanged = lastGoodDirection?.matches(context) == false
        val revoked = timeRegressed || targetChanged
        if (revoked) {
            resetDirectionRecheckGrace()
            invalidateSpeechCue()
        }
        lastDirectionCheckedAtMs = nowMs
        latestDirectionUnavailableReason = unavailableReason
        val previous = lastGoodDirection
        val episode = directionRecheckEpisode
        val newRecoverySample = observation != null &&
            observation.observedAtElapsedRealtimeMs > (previous?.observation?.observedAtElapsedRealtimeMs ?: -1L) &&
            observation.observedAtElapsedRealtimeMs > (episode?.latestRejectedObservedAtMs ?: -1L)
        // An overlapping nominal clock that does not fully support the same spoken command
        // remains weaker evidence. Full same-clock support can recover without promoting precision.
        val weakerRetainedNominalClock = episode?.retained != null &&
            pendingSpeechCue?.requiresFacingEvidence == true && facing.isWeakerNominalClockFor(offeredFacing)
        val confirmed = !weakerRetainedNominalClock && facing.hasClockReference && RouteFacingGuidance.isUsableObservation(observation, nowMs) &&
            (episode == null || newRecoverySample)
        if (confirmed && !timeRegressed) {
            val queued = offeredSpeechCue?.takeIf { it == pendingSpeechCue }
            if (episode?.retained != null && queued != null &&
                (hasCurrentDirectionGrace(queued, nowMs) || hasCurrentNormalDirectionGracePacket(queued, nowMs)) &&
                episode.retained.matches(context) && offeredFacing?.fullySupportedBy(facing) == true
            ) {
                recoveredDirectionGracePacket = RecoveredDirectionGracePacket(queued, episode.retained,
                    episode.id, episode.startedAtMs, episode.deadlineMs, nowMs)
            } else if (recoveredDirectionGracePacket?.let {
                    it.token == queued && it.retained.matches(context) &&
                        offeredFacing?.fullySupportedBy(facing) == true
                } != true
            ) recoveredDirectionGracePacket = null
            normalDirectionGracePacket = null
            firstDirectionFaultReceiptMs = null
            if (eligible && (previous == null || newRecoverySample)) {
                lastGoodDirection = RetainedRouteDirection(context.routeRevision, context.instruction.guideIndex,
                    context.directionOnly, context.alignment.bearingDegrees,
                    context.alignment.diagnostic.segmentIndex, routeGeometry, context.alignment.diagnostic.reason, nowMs,
                    requireNotNull(observation), facing,
                    requireNotNull(RouteFacingGuidance.observationValidUntilElapsedRealtimeMs(observation, nowMs)))
            }
            directionRecheckEpisode = null
            return DirectionContinuity(revoked = revoked)
        }
        recoveredDirectionGracePacket = null
        val freshProofAtFault = freshDirectionStartAuthorization
        freshDirectionStartAuthorization = null
        if (config.directionRecheckGraceMs <= 0L || nowMs < 0L) {
            directionRecheckEpisode = null
            return DirectionContinuity(waiting = nowMs < 0L && eligible, revoked = revoked)
        }
        // Only the original normal lease can authorize retention. A late sample-gap discovery
        // starts at lease+1, not at discovery, so an old observation cannot be revived.
        val firstReceipt = listOfNotNull(firstBadAtMs, firstDirectionFaultReceiptMs).filter {
            !timeRegressed && it in 0L..nowMs &&
                (previous == null || it >= previous.observation.observedAtElapsedRealtimeMs)
        }.minOrNull()
        val onset = previous?.let {
            if (firstReceipt != null && firstReceipt <= it.normalValidUntilMs) firstReceipt
            else minOf(nowMs, it.normalValidUntilMs + 1L)
        } ?: firstReceipt ?: nowMs
        val current = episode?.takeIf { it.routeRevision == context.routeRevision }?.let { it.copy(
            startedAtMs = minOf(it.startedAtMs, firstReceipt ?: it.startedAtMs),
            deadlineMs = if (firstReceipt != null && firstReceipt < it.startedAtMs)
                if (firstReceipt > Long.MAX_VALUE - config.directionRecheckGraceMs) Long.MAX_VALUE
                else firstReceipt + config.directionRecheckGraceMs else it.deadlineMs,
            lastCheckedAtMs = nowMs,
            latestRejectedObservedAtMs = maxOf(it.latestRejectedObservedAtMs,
                observation?.observedAtElapsedRealtimeMs ?: -1L),
        ) } ?: if (eligible) DirectionRecheckEpisode(
            id = ++directionEpisodeSequence, routeRevision = context.routeRevision,
            startedAtMs = onset,
            deadlineMs = if (onset > Long.MAX_VALUE - config.directionRecheckGraceMs)
                Long.MAX_VALUE else onset + config.directionRecheckGraceMs,
            lastCheckedAtMs = nowMs,
            retained = previous?.takeIf { !revoked && it.matches(context) },
            latestRejectedObservedAtMs = observation?.observedAtElapsedRealtimeMs ?: -1L,
        ) else null
        val problemTransition = current != null && nowMs >= current.deadlineMs && !current.problemPublished
        val cachedFacing = current?.retained?.facingFor(context)
        directionRecheckEpisode = current?.copy(problemPublished = current.problemPublished || problemTransition,
            retentionUsable = cachedFacing != null)
        val geometryUnsupported = eligible && current?.retained != null && cachedFacing == null
        normalDirectionGracePacket = pendingSpeechCue?.takeIf { token ->
            token.requiresFacingEvidence && token.directionGraceEpisodeId == null && current?.retained != null &&
                token.routeRevision == current.routeRevision && nowMs < current.deadlineMs &&
                (current.startedAtMs <= (token.facingValidUntilElapsedRealtimeMs ?: -1L) ||
                    normalDirectionGracePacket?.let { it.token == token && it.episodeId == current.id } == true ||
                    freshProofAtFault?.let { it.token == token && it.authorizedAtMs <= current.startedAtMs &&
                        current.startedAtMs <= it.validUntilMs } == true) &&
                cachedFacing != null && offeredFacing?.fullySupportedBy(cachedFacing) == true
        }?.let { NormalDirectionGracePacket(it, requireNotNull(current).id, requireNotNull(current.retained)) }
        val geometryClaimRetired = geometryUnsupported && offeredSpeechCue?.requiresFacingEvidence == true
        if (geometryClaimRetired) invalidateSpeechCue()
        return DirectionContinuity(
            retained = current?.retained?.takeIf { eligible && nowMs < current.deadlineMs && cachedFacing != null },
            retainedFacing = cachedFacing?.takeIf { eligible && current != null && nowMs < current.deadlineMs },
            waiting = eligible && current != null && nowMs < current.deadlineMs,
            problemTransition = problemTransition,
            revoked = revoked || geometryClaimRetired,
            withholdFreshReference = current != null && facing.hasClockReference,
        )
    }

    private fun hasCurrentDirectionGrace(token: RouteSpeechCueToken, nowMs: Long): Boolean {
        val episode = directionRecheckEpisode ?: return false
        val retained = episode.retained ?: return false
        return token.requiresFacingEvidence && token.directionGraceEpisodeId == episode.id &&
            token.directionGraceStartedAtElapsedRealtimeMs == episode.startedAtMs &&
            token.directionGraceDeadlineElapsedRealtimeMs == episode.deadlineMs &&
            token.facingObservedAtElapsedRealtimeMs == retained.observation.observedAtElapsedRealtimeMs &&
            token.facingValidUntilElapsedRealtimeMs == retained.normalValidUntilMs &&
            token.routeRevision == episode.routeRevision && nowMs >= episode.startedAtMs &&
            nowMs >= episode.lastCheckedAtMs && nowMs < episode.deadlineMs
    }

    private fun hasRecoveredDirectionGracePacket(token: RouteSpeechCueToken, nowMs: Long): Boolean {
        val packet = recoveredDirectionGracePacket ?: return false
        return token == packet.token && token == pendingSpeechCue &&
            directionRecheckEpisode == null && token.routeRevision == routeRevision &&
            nowMs >= packet.recoveredAtMs && nowMs >= (lastDirectionCheckedAtMs ?: packet.recoveredAtMs) &&
            nowMs < packet.deadlineMs
    }

    private fun hasCurrentNormalDirectionGracePacket(token: RouteSpeechCueToken, nowMs: Long): Boolean {
        val grant = normalDirectionGracePacket ?: return false
        val episode = directionRecheckEpisode ?: return false
        return token == grant.token && token == pendingSpeechCue && token.directionGraceEpisodeId == null &&
            grant.episodeId == episode.id && token.routeRevision == episode.routeRevision &&
            nowMs >= episode.lastCheckedAtMs &&
            nowMs >= episode.startedAtMs && nowMs < episode.deadlineMs
    }

    private fun hasFreshDirectionStartAuthorization(token: RouteSpeechCueToken, nowMs: Long): Boolean {
        val proof = freshDirectionStartAuthorization ?: return false
        return token == proof.token && token == pendingSpeechCue && token.routeRevision == routeRevision &&
            token.routeId == activeRouteId && token.directionGraceEpisodeId == null && directionRecheckEpisode == null &&
            nowMs >= proof.authorizedAtMs && nowMs >= (lastDirectionCheckedAtMs ?: proof.authorizedAtMs) &&
            nowMs <= proof.validUntilMs
    }

    private fun resetDirectionRecheckGrace() {
        directionRecheckEpisode = null
        clearDirectionSpeechAuthorizations()
        firstDirectionFaultReceiptMs = null
        lastDirectionCheckedAtMs = null
        latestDirectionUnavailableReason = null
    }

    private fun clearDirectionSpeechAuthorizations() {
        lastGoodDirection = null
        recoveredDirectionGracePacket = null
        normalDirectionGracePacket = null
        freshDirectionStartAuthorization = null
    }

    /**
     * S08-27: with an unknown facing only the route overview of the next guide is spoken, never an
     * action to execute now. It needs a known route bearing (the route side is resolved) and is not
     * given for passage checks. The final segment retains its non-directional distance notice.
     * S08-20 uses it beside the route as well. nav-F3: a crossing marker is an overview with its
     * reference notice too, so the notice is not lost in these states.
     */
    private fun nextGuideOverview(currentRoute: WalkingRoute, context: RouteGuidanceContext): String {
        val instruction = context.instruction
        if (context.directionOnly || instruction.passageConfirmation ||
            (context.alignment.bearingDegrees == null && !context.alignment.lateralOffsetBeyondUncertainty)
        ) return ""
        // On the final segment there is no maneuver to describe, but accepted route progress
        // still supports remaining-distance information without knowing the camera facing.
        if (instruction.guideIndex == null) return "${instruction.text} "
        val guide = currentRoute.guidePoints.getOrNull(instruction.guideIndex) ?: return ""
        return guide.maneuverOverview(instruction.distanceM)?.let { "$it " } ?: ""
    }

    private fun arrivalConfirmationRequiredUpdate(stepProgressConsistent: Boolean?): RouteNavigatorUpdate {
        return RouteNavigatorUpdate(
            instruction = arrivalAnnouncement(),
            arrived = false,
            offRoute = false,
            shouldReroute = false,
            reason = "arrival_confirmation_required",
            cancelStaleNavigationSpeech = true,
            pendingUserDecision = RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION,
            stepProgressConsistent = stepProgressConsistent,
        )
    }

    /** Bind voice input to this route even when there is no open recovery decision. */
    @Synchronized
    internal fun routeCommandToken(): RouteNavigatorDecisionToken? = pendingDecisionToken()
        ?: activeRouteId?.let {
            RouteNavigatorDecisionToken(routeRevision, -1L - decisionRevision, it, RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION)
        }

    @Synchronized
    internal fun canConfirmNearbyArrival(token: RouteNavigatorDecisionToken, nowMs: Long): Boolean =
        token == routeCommandToken() && nearbyArrivalConfirmationAvailable(nowMs)

    /** Proximity can offer a manual end; it does not authorize automatic arrival or travel off route. */
    @Synchronized
    internal fun initialJoinRecoveryMessage(nowMs: Long): String {
        return if (initialRouteJoinPending && nearbyArrivalConfirmationAvailable(nowMs))
            NEAR_DESTINATION_UNVERIFIED_JOIN_MESSAGE else UNVERIFIED_ROUTE_JOIN_MESSAGE
    }

    @Synchronized
    internal fun nearbyArrivalConfirmationAvailable(nowMs: Long): Boolean {
        val updatedAt = latestUpdateNowMs ?: return false
        if (route == null || !nearbyArrivalFixCurrent || nowMs < updatedAt) return false
        val destination = route?.arrivalTarget() ?: return false
        val sample = latestLocationSample ?: return false
        if (sample.navigationOnly || !sample.hasCurrentCoordinates(nowMs)) return false
        val raw = sample.rawLocation
        val filtered = sample.filteredPosition
        fun near(latitude: Double, longitude: Double, accuracyM: Double): Boolean =
            isAccuratelyNearArrivalTarget(
                haversineMeters(latitude, longitude, destination.latitude, destination.longitude), accuracyM,
            )
        return near(raw.latitude, raw.longitude, raw.accuracyM.toDouble()) &&
            near(filtered.point.latitude, filtered.point.longitude, filtered.horizontalAccuracyM)
    }

    private fun isAccuratelyNearArrivalTarget(distanceM: Double, accuracyM: Double): Boolean =
        accuracyM <= config.arrivalMaxAccuracyM && distanceM + accuracyM * 0.5 <= config.arrivalRadiusM

    /**
     * Adjacent pieces of the same final approach may briefly swap matcher ownership. Count
     * arrival dwell only after paired fixes progress into the unchanged endpoint radius.
     */
    private fun observeKakaoTerminalApproach(
        sample: RouteLocationSample, previous: RouteLocationSample?, match: RouteCorridorMatchResult,
        insideArrivalArea: Boolean,
    ): Boolean {
        fun reset(): Boolean {
            kakaoTerminalApproach = null
            return false
        }
        val segments = routeGeometry?.segments ?: return reset()
        val last = segments.lastOrNull { it.lengthM > 0.01 } ?: return reset()
        val adjacent = segments.getOrNull(last.index - 1)?.takeIf {
            it.lengthM > 0.01 &&
                abs((last.bearingDeg - it.bearingDeg + 540.0) % 360.0 - 180.0) <= 45.0
        }
        val terminalIndices = (adjacent?.index ?: last.index)..last.index
        val segmentIndex = match.segmentIndex ?: return reset()
        if (segmentIndex !in terminalIndices ||
            match.competingSegmentIndex?.let { it !in terminalIndices } == true ||
            !(match.reason == RouteMatchReason.MATCHED || match.reason == RouteMatchReason.LOW_CONFIDENCE ||
                match.isBranchPending() && match.competingSegmentIndex != null)
        ) return reset()
        val raw = sample.rawLocation
        val filtered = sample.filteredPosition
        if (haversineMeters(raw.latitude, raw.longitude, filtered.point.latitude, filtered.point.longitude) >
            raw.accuracyM + filtered.horizontalAccuracyM
        ) return reset()
        fun terminalProgress(fix: TrustedLocation): Double? {
            var segment = last
            var projection = projectToSegment(fix, last.start, last.end)
            if (adjacent != null) {
                val prior = projectToSegment(fix, adjacent.start, adjacent.end)
                if (prior.distanceM < projection.distanceM) {
                    segment = adjacent
                    projection = prior
                }
            }
            return (segment.cumulativeM + segment.lengthM * projection.fraction)
                .takeIf { projection.distanceM <= config.arrivalRadiusM }
        }
        val rawM = terminalProgress(raw) ?: return reset()
        val filteredM = terminalProgress(filtered.toTrustedLocation()) ?: return reset()
        val consecutive = previous != null && !previous.navigationOnly &&
            raw.elapsedRealtimeMs - previous.rawLocation.elapsedRealtimeMs in 1L..config.maximumArrivalSampleGapMs &&
            filtered.elapsedRealtimeMs - previous.filteredPosition.elapsedRealtimeMs in 1L..config.maximumArrivalSampleGapMs
        val anchor = kakaoTerminalApproach?.takeIf { consecutive }
        if (!insideArrivalArea) {
            if (anchor == null || anchor.verified ||
                raw.elapsedRealtimeMs - anchor.atMs > PARALLEL_SIDEWALK_MOTION_WINDOW_MS
            ) kakaoTerminalApproach = TerminalApproachEvidence(rawM, filteredM, raw.elapsedRealtimeMs)
            return false
        }
        if (anchor == null) return reset()
        if (anchor.verified) return true
        val elapsed = raw.elapsedRealtimeMs - anchor.atMs
        val maximumAdvanceM = elapsed / 1_000.0 * progressPriorSpeedBoundMps +
            minOf(raw.accuracyM.toDouble(), filtered.horizontalAccuracyM) * 2.0
        if (elapsed !in 1L..PARALLEL_SIDEWALK_MOTION_WINDOW_MS ||
            rawM - anchor.rawM !in 1.5..maximumAdvanceM ||
            filteredM - anchor.filteredM !in 1.5..maximumAdvanceM
        ) return false
        kakaoTerminalApproach = anchor.copy(verified = true)
        return true
    }

    private fun terminalArrivalSegment(match: RouteCorridorMatchResult): RouteGeometrySegment? {
        val geometry = routeGeometry ?: return null
        val segment = geometry.segments.lastOrNull { it.lengthM > 0.0 } ?: return null
        val progressM = match.geometricProgressM ?: return null
        return segment.takeIf { match.segmentIndex == it.index && geometry.totalM - progressM <= config.arrivalRadiusM }
    }

    /** LOW describes one terminal leg, not an arrival on its own. Enter the endpoint area with
     * measured progress from that leg, or continue an already-qualified unbroken arrival dwell. */
    private fun hasContinuousTerminalApproach(
        sample: RouteLocationSample,
        match: RouteCorridorMatchResult,
        previous: RouteLocationSample,
        previousMatch: RouteCorridorMatchResult,
        segment: RouteGeometrySegment,
    ): Boolean {
        val raw = sample.rawLocation
        val filtered = sample.filteredPosition
        val previousRaw = previous.rawLocation
        val previousFiltered = previous.filteredPosition
        if (previous.navigationOnly || previousMatch.segmentIndex != segment.index ||
            !previousMatch.usableForNavigation(admitUnambiguousLow = true) || previousMatch.isBranchPending() ||
            previousRaw.accuracyM > config.arrivalMaxAccuracyM ||
            previousFiltered.horizontalAccuracyM > config.arrivalMaxAccuracyM ||
            raw.elapsedRealtimeMs - previousRaw.elapsedRealtimeMs !in 1L..config.maximumArrivalSampleGapMs ||
            filtered.elapsedRealtimeMs - previousFiltered.elapsedRealtimeMs !in 1L..config.maximumArrivalSampleGapMs ||
            haversineMeters(raw.latitude, raw.longitude, filtered.point.latitude, filtered.point.longitude) >
                raw.accuracyM + filtered.horizontalAccuracyM
        ) return false
        if (arrivalSampleCount > 0 && lastArrivalRawSampleAtMs == previousRaw.elapsedRealtimeMs &&
            lastArrivalFilteredSampleAtMs == previousFiltered.elapsedRealtimeMs
        ) return true
        val previousProgress = previousMatch.geometricProgressM ?: return false
        val progress = match.geometricProgressM ?: return false
        val previousProjection = projectToSegment(previousRaw, segment.start, segment.end)
        val projection = projectToSegment(raw, segment.start, segment.end)
        if (previousProjection.distanceM > config.arrivalRadiusM ||
            (previousMatch.crossTrackDistanceM ?: Double.POSITIVE_INFINITY) > config.arrivalRadiusM
        ) return false
        val rawAdvanceM = (projection.fraction - previousProjection.fraction) * segment.lengthM
        val filteredAdvanceM = progress - previousProgress
        val elapsedMs = minOf(raw.elapsedRealtimeMs - previousRaw.elapsedRealtimeMs,
            filtered.elapsedRealtimeMs - previousFiltered.elapsedRealtimeMs)
        val reachableM = elapsedMs / 1_000.0 * progressPriorSpeedBoundMps +
            minOf(raw.accuracyM.toDouble() + previousRaw.accuracyM,
                filtered.horizontalAccuracyM + previousFiltered.horizontalAccuracyM)
        // Initial fixes near the destination do not count, even if snapped to the last leg.
        return rawAdvanceM in 0.75..reachableM && filteredAdvanceM in 0.75..reachableM &&
            !isAccuratelyNearArrivalTarget(
                haversineMeters(previousRaw.latitude, previousRaw.longitude, segment.end.latitude, segment.end.longitude),
                previousRaw.accuracyM.toDouble(),
            )
    }

    /** Only distances, uncertainty and state: no coordinates, destination labels or route IDs. */
    @Synchronized
    internal fun arrivalDiagnosticLine(navigationReason: String, nowMs: Long): String {
        val sample = latestLocationSample?.takeIf { latestUpdateNowMs == nowMs && it.hasCurrentCoordinates(nowMs) }
        val raw = sample?.rawLocation
        val destination = route?.let { it.arrivalTarget() ?: it.polyline.lastOrNull() }
        val remaining = if (sample == null || initialRouteJoinPending) null else progressDistanceM?.let { walked ->
            route?.summary?.distanceM?.let { (it - walked).coerceAtLeast(0.0) }
        }
        val destinationDistance = if (raw != null && destination != null)
            haversineMeters(raw.latitude, raw.longitude, destination.latitude, destination.longitude) else null
        val reason = when {
            navigationReason == "arrival_confirmation_required" -> "arrival_evidence_ready"
            sample == null -> navigationReason
            initialRouteJoinPending -> "initial_route_join_pending"
            confirmedDeviationLatched || deviationSuspectedLatched || offRouteGuidanceSuspended -> "route_deviation_pending"
            allowDegradedRouteGuidance -> "non_authoritative_guidance"
            else -> arrivalEvidenceStatus ?: navigationReason
        }
        fun meters(value: Double?): String =
            if (value == null || !value.isFinite()) "unknown" else ((value * 10).roundToInt() / 10.0).toString()
        return "destination_distance_m=${meters(destinationDistance)} remaining_route_m=${meters(remaining)} " +
            "gps_accuracy_m=${meters(raw?.accuracyM?.toDouble())} " +
            "filtered_accuracy_m=${meters(sample?.filteredPosition?.horizontalAccuracyM)} " +
            "arrival_samples=$arrivalSampleCount arrival_dwell_ms=${arrivalDwellMs()} " +
            "reason=$reason navigation=$navigationReason"
    }

    /** Field-only reason codes and ordinal evidence; no bearings, coordinates, names or speech. */
    @Synchronized
    internal fun guidanceFieldLine(update: RouteNavigatorUpdate, nowMs: Long, fixEvaluation: Boolean): String {
        val match = latestRouteMatch
        val turnGate = if (fixEvaluation) routeTurnDecision(update, nowMs)?.get("reason") else null
        val episode = directionRecheckEpisode
        val directionMode = when {
            episode == null -> "none"
            episode.lastCheckedAtMs >= episode.deadlineMs -> "problem"
            episode.retentionUsable -> "retained"
            else -> "waiting"
        }
        val directionGate = lastFieldDirectionGate.takeIf { lastFieldDirectionGateAtMs == nowMs }
        return "trigger=${if (fixEvaluation) "fix" else "retry"} mode=${update.reason} " +
            "match=${match?.reason} quality=${match?.quality} segment=${match?.segmentIndex} " +
            "candidate_segment=${match?.competingSegmentIndex} branch_samples=${routeCorridorMatcher.pendingBranchConfirmations()} " +
            "branch_recovery_remaining=$branchRecoveryFixesRemaining alignment=${update.routeAlignmentDiagnostic?.reason} " +
            "turn_gate=$turnGate direction_mode=$directionMode direction_gate=$directionGate " +
            "sidewalk_gate=$parallelSidewalkGate sidewalk_offset_m=${parallelSidewalkOffsetM?.roundToInt()} " +
            "sidewalk_guide_remaining_m=${parallelSidewalkRemainingM?.roundToInt()} " +
            "requires_facing=${update.speechCueToken?.requiresFacingEvidence} cancel=${update.cancelStaleNavigationSpeech}"
    }

    private fun waitingForRouteJoinUpdate(
        alignment: RouteAlignmentDiagnostic? = null,
        offerRecoveryChoices: Boolean = false,
        nowMs: Long = nowElapsedRealtimeMs(),
    ): RouteNavigatorUpdate {
        latestGuidanceContext = null
        latestRouteMatchUsableForGuidance = false
        latestGuidanceSourceAllowed = false
        resetRewindEvidence()
        interruptPassedTurnEvidence()
        invalidateSpeechCue()
        expirePendingDecision()
        if (offerRecoveryChoices && !rerouteApprovedForCurrentDeviation) updatePendingDecision(RouteNavigatorUserDecision.REROUTE)
        val hasChoices = pendingDecision == RouteNavigatorUserDecision.REROUTE
        return RouteNavigatorUpdate(
            instruction = if (hasChoices) initialJoinRecoveryMessage(nowMs) else null,
            arrived = false,
            offRoute = false,
            shouldReroute = false,
            reason = if (hasChoices) "route_join_unverified" else "waiting_for_route_join",
            cancelStaleNavigationSpeech = true,
            pendingUserDecision = pendingDecision,
            routeAlignmentDiagnostic = alignment?.copy(bearingDegreesTrueNorth = null),
        )
    }

    private fun deviationDecisionRequiredUpdate(): RouteNavigatorUpdate {
        return RouteNavigatorUpdate(
            instruction = "경로를 벗어나 방향 안내를 멈췄습니다. " +
                "새 경로 요청, 위치 다시 확인, 길안내 종료 중에서 선택해 주세요.",
            arrived = false,
            offRoute = true,
            shouldReroute = false,
            reason = "off_route_user_decision_required",
            pendingUserDecision = RouteNavigatorUserDecision.REROUTE,
            cancelStaleNavigationSpeech = true,
        )
    }

    /**
     * R5 (nav-F4): an unresolved stationary GNSS jump claims a protected passage or arrival. It
     * uses the existing location-recheck decision; the user's recheck ends the jump hold.
     */
    private fun stationaryJumpLocationRecheckUpdate(): RouteNavigatorUpdate {
        offRouteGuidanceSuspended = true
        deviationSuspectedLatched = true
        locationRecheckAuthorized = false
        updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
        return suspectedDeviationUpdate(
            reason = "stationary_jump_location_recheck_required",
            instruction = "걸음 변화 없이 위치만 크게 바뀌어 안내 지점 통과와 도착을 확정하지 않았습니다. " +
                "위치 다시 확인이라고 말씀해 주세요.",
        )
    }

    /** The next unpassed guide is protected, not a departure guide, and GNSS progress is past it. */
    private fun protectedGuidePassageClaimed(route: WalkingRoute, location: TrustedLocation): Boolean {
        val guide = route.guidePoints.getOrNull(nextGuideIndex) ?: return false
        val guideProgressM = guideProgressDistancesM.getOrNull(nextGuideIndex) ?: return false
        val progressM = progressDistanceM ?: return false
        return isProtectedGuide(guide) && !isDepartureGuide(guide, guideProgressM) &&
            progressM >= guideProgressM + guidePassageMarginM(location)
    }

    private fun suspectedDeviationUpdate(
        reason: String,
        instruction: String =
            "경로 이탈이 의심되어 오래된 방향 안내를 중지했습니다. 위치 다시 확인이라고 말씀해 주세요.",
    ): RouteNavigatorUpdate {
        return RouteNavigatorUpdate(
            instruction = instruction,
            arrived = false,
            offRoute = false,
            shouldReroute = false,
            reason = reason,
            pendingUserDecision = RouteNavigatorUserDecision.LOCATION_RECHECK,
            cancelStaleNavigationSpeech = true,
        )
    }

    /** Only current installed-route geometry may retain speech; this never accepts a position. */
    @Synchronized
    fun hasCurrentRouteGeometryGrace(nowMs: Long): Boolean {
        val episode = routeGeometryRecovery ?: return false
        val context = episode.retained ?: return false
        return episode.routeRevision == routeRevision && nowMs >= episode.startedAtMs && nowMs < episode.deadlineMs &&
            !confirmedDeviationLatched && context.rawLocation.hasCurrentCoordinates(nowMs) &&
            context.guidanceLocation.hasCurrentCoordinates(nowMs) && !context.mayHaveReachedTheNextBranch(nowMs) &&
            context.instruction.guideIndex == route?.guidePoints?.getOrNull(nextGuideIndex)?.let { nextGuideIndex }
    }

    /** Read the clock only when this presentation actually has retained geometry to evaluate. */
    @Synchronized
    fun hasCurrentRouteGeometryGrace(elapsedRealtimeMs: () -> Long): Boolean =
        routeGeometryRecovery?.retained != null && hasCurrentRouteGeometryGrace(elapsedRealtimeMs())

    private fun beginAutomaticPositionRecovery() {
        if (route == null || initialRouteJoinPending || confirmedDeviationLatched ||
            (deviationSuspectedLatched && routeGeometryRecovery == null)) return
        val now = nowElapsedRealtimeMs()
        // Position authority is gone: no extra retention period or old numeric playback is granted.
        routeGeometryRecovery = RouteGeometryRecoveryEpisode(routeRevision, now, now, null,
            latestLocationSample?.rawLocation?.elapsedRealtimeMs ?: -1L,
            latestLocationSample?.filteredPosition?.elapsedRealtimeMs ?: -1L, problemPublished = true)
    }

    private fun routeGeometryRecoveryUpdate(
        currentRoute: WalkingRoute, sample: RouteLocationSample, nowMs: Long,
        match: RouteCorridorMatchResult, diagnostic: RouteAlignmentDiagnostic,
        previousContext: RouteGuidanceContext?, previousMatch: RouteCorridorMatchResult?,
        facing: RouteFacingObservation?, unavailable: RouteCompassHeadingReason?,
    ): RouteNavigatorUpdate? {
        if (allowDegradedRouteGuidance || confirmedDeviationLatched ||
            pendingDecision in setOf(RouteNavigatorUserDecision.REROUTE, RouteNavigatorUserDecision.ARRIVAL_CONFIRMATION)) return null
        val ambiguous = (match.quality == RouteMatchQuality.LOW && match.reason == RouteMatchReason.AMBIGUOUS_CANDIDATES) ||
            (config.routeGuideVicinityEnabled && currentRoute.guidePoints.getOrNull(nextGuideIndex)?.directionalCrosswalkHour() != null &&
                diagnostic.reason == RouteAlignmentReason.BRANCH_AMBIGUOUS)
        if (ambiguous) crosswalkPassage?.witness = null
        if (match.reason == RouteMatchReason.CORRIDOR_OUTSIDE ||
            (match.crossTrackDistanceM?.minus(sample.filteredPosition.horizontalAccuracyM) ?: 0.0) > config.offRouteDistanceM) {
            routeGeometryRecovery = null
            return null
        }
        var episode = routeGeometryRecovery
        if (episode == null) {
            if (!ambiguous || deviationSuspectedLatched) return null
            val retained = previousContext?.takeIf {
                previousMatch?.usableForNavigation(config.routeGuideVicinityEnabled) == true &&
                    it.routeRevision == routeRevision && nowMs >= it.rawLocation.elapsedRealtimeMs &&
                    nowMs - it.rawLocation.elapsedRealtimeMs <= 3000L && !it.instruction.destinationNotice &&
                    !it.instruction.passageConfirmation && !it.instruction.turnApproach
            }
            episode = RouteGeometryRecoveryEpisode(routeRevision, nowMs,
                if (nowMs > Long.MAX_VALUE - 9000L) Long.MAX_VALUE else nowMs + 9000L,
                retained, sample.rawLocation.elapsedRealtimeMs, sample.filteredPosition.elapsedRealtimeMs)
        }
        if (episode.routeRevision != routeRevision) { routeGeometryRecovery = null; return null }
        if (ambiguous) episode = episode.copy(lastBadRawAtMs = sample.rawLocation.elapsedRealtimeMs,
            lastBadFilteredAtMs = sample.filteredPosition.elapsedRealtimeMs, firstRecovery = null)
        else if (!sample.rawLocation.navigationOnly && !sample.filteredPosition.navigationOnly &&
            match.usableForNavigation(config.routeGuideVicinityEnabled) &&
            sample.rawLocation.accuracyM <= LocationTrustConfig().maxAccuracyM &&
            sample.filteredPosition.horizontalAccuracyM <= LocationTrustConfig().maxAccuracyM &&
            sample.rawLocation.elapsedRealtimeMs > episode.lastBadRawAtMs &&
            sample.filteredPosition.elapsedRealtimeMs > episode.lastBadFilteredAtMs
        ) {
            val first = episode.firstRecovery
            val reachable = first?.let {
                val elapsed = minOf(sample.rawLocation.elapsedRealtimeMs - it.sample.rawLocation.elapsedRealtimeMs,
                    sample.filteredPosition.elapsedRealtimeMs - it.sample.filteredPosition.elapsedRealtimeMs)
                val reach = elapsed / 1000.0 * progressPriorSpeedBoundMps +
                    sample.filteredPosition.horizontalAccuracyM + it.sample.filteredPosition.horizontalAccuracyM
                // The distance along this installed route, not its arbitrary vertex spacing,
                // bounds recovery. A nearby parallel return leg has a different path distance.
                elapsed > 0L && match.segmentIndex != null && it.match.segmentIndex != null &&
                    routeGeometry?.segments?.getOrNull(match.segmentIndex) != null &&
                    routeGeometry?.segments?.getOrNull(it.match.segmentIndex) != null &&
                    match.geometricProgressM != null && it.match.geometricProgressM != null &&
                    abs(match.geometricProgressM - it.match.geometricProgressM) <= reach &&
                    haversineMeters(sample.rawLocation.latitude, sample.rawLocation.longitude,
                        it.sample.rawLocation.latitude, it.sample.rawLocation.longitude) <= reach
            } == true
            if (reachable) {
                routeGeometryRecovery = null
                deviationSuspectedLatched = false; offRouteGuidanceSuspended = false
                locationRecheckAuthorized = false; rerouteApprovedForCurrentDeviation = false
                updatePendingDecision(null)
                return null
            }
            val changedBranch = episode.retained?.alignment?.diagnostic?.segmentIndex?.let {
                match.segmentIndex != null && !sameOrderedStraightSegment(routeGeometry, it, match.segmentIndex)
            } == true
            if (changedBranch) invalidateSpeechCue()
            episode = episode.copy(firstRecovery = RouteGeometryRecoverySample(sample, match),
                retained = episode.retained.takeUnless { changedBranch })
        } else episode = episode.copy(firstRecovery = null)
        routeGeometryRecovery = episode
        // The current matcher observation remains diagnostic only until recovery is confirmed.
        latestRouteMatchUsableForGuidance = false
        resetRewindEvidence(); interruptPassedTurnEvidence(); arrivalSampleCount = 0; lastArrivalRawSampleAtMs = null; lastArrivalFilteredSampleAtMs = null; firstArrivalRawSampleAtMs = null; firstArrivalFilteredSampleAtMs = null
        val cancelMappedTurn = pendingSpeechCue?.isMappedTurn == true
        if (offeredSpeechCue?.isMappedTurn == true) invalidateSpeechCue()
        if (hasCurrentRouteGeometryGrace(nowMs)) {
            latestGuidanceContext = episode.retained
            latestGuidanceSourceAllowed = true
            return offerGuidance(currentRoute, requireNotNull(episode.retained), nowMs, facing,
                facingUnavailableReason = unavailable)
        }
        latestGuidanceContext = null
        latestGuidanceSourceAllowed = false
        val expired = nowMs >= episode.deadlineMs
        val publishProblem = expired && !episode.problemPublished
        if (expired) {
            offRouteGuidanceSuspended = true; deviationSuspectedLatched = true; locationRecheckAuthorized = false
            updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
            if (publishProblem) invalidateSpeechCue()
            routeGeometryRecovery = episode.copy(problemPublished = true)
        }
        return RouteNavigatorUpdate(
            instruction = if (publishProblem) "가까운 경로를 다시 확인하고 있습니다. 확인되면 길 안내를 자동으로 이어갑니다." else null,
            arrived = false, offRoute = false, shouldReroute = false,
            reason = if (expired) "route_geometry_recheck_required" else "route_geometry_recheck_wait",
            pendingUserDecision = pendingDecision, cancelStaleNavigationSpeech = publishProblem || cancelMappedTurn,
            routeAlignmentDiagnostic = diagnostic,
        )
    }

    /** S07-25/26: an unresolved/outside position match needs a recheck, not confirmed deviation. */
    private fun routeMatchLocationRecheckUpdate(
        alignment: RouteAlignmentDiagnostic,
        matchReason: RouteMatchReason,
    ): RouteNavigatorUpdate {
        val alreadyPending = pendingDecision == RouteNavigatorUserDecision.LOCATION_RECHECK
        offRouteGuidanceSuspended = true
        deviationSuspectedLatched = true
        locationRecheckAuthorized = false
        resetRewindEvidence()
        interruptPassedTurnEvidence()
        invalidateSpeechCue()
        updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
        val update = suspectedDeviationUpdate(
            reason = "route_match_untrusted",
            instruction = (if (matchReason == RouteMatchReason.CORRIDOR_OUTSIDE) {
                "현재 위치가 경로에 있는지 확인하기 어려워 방향 안내를 중지했습니다. "
            } else {
                "현재 위치에서 가까운 경로를 구분하기 어려워 방향 안내를 중지했습니다. "
            }) + "위치 다시 확인이라고 말씀해 주세요.",
        )
        return update.copy(
            instruction = update.instruction.takeUnless { alreadyPending },
            routeAlignmentDiagnostic = alignment,
        )
    }

    /**
     * Consecutive deviation evidence uses measurement times, like arrival evidence: processing
     * time can compress or stretch the gap, and a reprojected old raw fix is not a new observation.
     */
    private fun observeOffRouteCandidate(candidate: Boolean, rawAtMs: Long, filteredAtMs: Long) {
        if (!candidate) {
            offRouteSampleCount = 0
            lastOffRouteCandidateAtMs = null
            lastOffRouteCandidateFilteredAtMs = null
            return
        }
        val previousRawAtMs = lastOffRouteCandidateAtMs
        val previousFilteredAtMs = lastOffRouteCandidateFilteredAtMs
        if (offRouteSampleCount > 0 && previousRawAtMs != null && previousFilteredAtMs != null) {
            if (rawAtMs <= previousRawAtMs || filteredAtMs <= previousFilteredAtMs) return
            val gapLimitMs = config.maximumOffRouteSampleGapMs.coerceAtLeast(0L)
            val isConsecutive = rawAtMs - previousRawAtMs <= gapLimitMs &&
                filteredAtMs - previousFilteredAtMs <= gapLimitMs
            offRouteSampleCount = if (isConsecutive) offRouteSampleCount + 1 else 1
        } else {
            offRouteSampleCount = 1
        }
        lastOffRouteCandidateAtMs = rawAtMs
        lastOffRouteCandidateFilteredAtMs = filteredAtMs
    }

    private fun updatePendingDecision(decision: RouteNavigatorUserDecision?) {
        if (pendingDecision == decision) return
        resetDirectionRecheckGrace()
        pendingDecision = decision
        decisionOpenedAtMs = if (decision == null) null else nowElapsedRealtimeMs()
        if (decision != null) {
            latestGuidanceContext = null
            invalidateSpeechCue()
        }
        decisionRevision += 1L
    }

    private fun expirePendingDecision() {
        val openedAt = decisionOpenedAtMs ?: return
        val now = nowElapsedRealtimeMs()
        if (now >= openedAt && now - openedAt < config.decisionTimeoutMs) return
        updatePendingDecision(null)
        arrivalSampleCount = 0
        lastArrivalRawSampleAtMs = null
        lastArrivalFilteredSampleAtMs = null
    }

    private fun observeArrivalCandidate(candidate: Boolean, rawAtMs: Long, filteredAtMs: Long) {
        if (!candidate) {
            arrivalSampleCount = 0
            lastArrivalRawSampleAtMs = null
            lastArrivalFilteredSampleAtMs = null
            return
        }
        val previousRawAt = lastArrivalRawSampleAtMs
        val previousFilteredAt = lastArrivalFilteredSampleAtMs
        if (arrivalSampleCount > 0 && previousRawAt != null && previousFilteredAt != null) {
            if (rawAtMs <= previousRawAt || filteredAtMs <= previousFilteredAt) return
            val consecutive = rawAtMs - previousRawAt <= config.maximumArrivalSampleGapMs &&
                filteredAtMs - previousFilteredAt <= config.maximumArrivalSampleGapMs
            arrivalSampleCount = if (consecutive) arrivalSampleCount + 1 else 1
        } else {
            arrivalSampleCount = 1
        }
        if (arrivalSampleCount == 1) {
            firstArrivalRawSampleAtMs = rawAtMs
            firstArrivalFilteredSampleAtMs = filteredAtMs
        }
        lastArrivalRawSampleAtMs = rawAtMs
        lastArrivalFilteredSampleAtMs = filteredAtMs
    }

    /** S07-32: how long (measurement time) the current consecutive arrival evidence has lasted. */
    private fun arrivalDwellMs(): Long {
        val raw = lastArrivalRawSampleAtMs?.let { last -> firstArrivalRawSampleAtMs?.let { last - it } } ?: return 0L
        val filtered = lastArrivalFilteredSampleAtMs?.let { last -> firstArrivalFilteredSampleAtMs?.let { last - it } } ?: return 0L
        return minOf(raw, filtered)
    }

    private fun staleArrivalDecisionUpdate(): RouteNavigatorUpdate = RouteNavigatorUpdate(
        instruction = null,
        arrived = false,
        offRoute = confirmedDeviationLatched,
        shouldReroute = false,
        reason = "arrival_confirmation_stale",
        pendingUserDecision = pendingDecision,
    )

    private fun invalidateSpeechCue(preserveInformation: Boolean = false) {
        recoveredDirectionGracePacket = null
        normalDirectionGracePacket = null
        freshDirectionStartAuthorization = null
        offeredSpeechCue = null
        offeredInformationUtterance = null
        if (!preserveInformation) clearInformation(cancelSpeech = true)
        offeredFacingMessage = null
        offeredFacing = null
        offeredCompletion = null
        offeredDestinationNotice = false
        offeredGuidanceContext = null
        offeredPositionEstimateUncertain = null
        pendingSpeechCue = null
        failedSpeechCue = null
        completedSpeechCue = null
        speechRetryNotBeforeMs = null
        manualGuidancePending = false
        reservedManualGuidance = false
    }

    private fun stabilizeClockSector(
        facing: RouteFacingGuidanceResult,
        observation: RouteFacingObservation?,
    ): RouteFacingGuidanceResult = facingContinuityGate.stabilizeClockSector(facing, observation)

    private fun resetClockSector() = facingContinuityGate.resetClockSector()

    private fun gateFacingSource(
        facing: RouteFacingGuidanceResult,
        observation: RouteFacingObservation?,
    ): RouteFacingGuidanceResult = facingContinuityGate.gateFacingSource(facing, observation)

    private fun facingSourceChanged(observation: RouteFacingObservation): Boolean =
        facingContinuityGate.facingSourceChanged(observation)

    private fun hasConfirmedFacingDirection(facing: RouteFacingGuidanceResult): Boolean =
        facingContinuityGate.hasConfirmedFacingDirection(facing)

    private fun resetFacingSourceGate() {
        // Retire the navigator's retained speech claims before clearing source confirmation.
        resetDirectionRecheckGrace()
        facingContinuityGate.resetFacingSourceGate()
    }

    private fun directionReferenceInstruction(
        facing: RouteFacingGuidanceResult,
        compassAvailable: Boolean,
        reason: RouteAlignmentReason,
        unavailableRecovery: String = "",
    ): String {
        val subject = when (reason) {
            RouteAlignmentReason.DEPARTURE_SEGMENT -> "출발 경로는"
            else -> "경로 진행 방향은"
        }
        return directionDescription(subject, facing.clockHour, compassAvailable, unavailableRecovery) +
            "현재 경로 위치를 확인 중이며, 남은 거리와 회전 지점은 아직 안내할 수 없습니다."
    }

    /** Where the route lies relative to the phone's rear camera, as a description without an action. */
    private fun directionDescription(
        subject: String,
        clockHour: Int?,
        compassAvailable: Boolean,
        unavailableRecovery: String = "",
    ): String {
        return clockHour?.let { "약 ${it}시 방향" }
            ?.let { "$subject 바라보고 있는 방향 기준 ${it}입니다. " }
            // A measured but ambiguous direction is not the same as a missing camera direction.
            ?: if (compassAvailable) {
                "나침반 방향은 측정되지만 $subject 시계 방향을 확정하기 어렵습니다. 방향을 다시 확인해 주세요. "
            } else {
                "사용자 방향을 확인할 수 없어 다음 방향 안내를 보류합니다. $unavailableRecovery"
            }
    }

    private fun facingInstruction(
        direction: RouteFacingDirection,
        compassAvailable: Boolean,
        routeBearingAvailable: Boolean,
        clockHour: Int?,
        alignmentReason: RouteAlignmentReason,
        unavailableRecovery: String = "",
    ): String {
        val clock = clockHour?.let { "약 ${it}시 방향" }
        if (clock != null) {
            val subject = when (alignmentReason) {
                RouteAlignmentReason.DEPARTURE_SEGMENT -> "출발 경로는 "
                else -> ""
            }
            // Distance is appended only to the final sentence, not the facing-message cue key.
            return "바라보고 있는 방향 기준 $subject$clock"
        }
        return when {
            !routeBearingAvailable -> "현재 위치에서 경로의 진행 방향을 정확히 구분하기 어렵습니다. "
            !compassAvailable -> "사용자 방향을 확인할 수 없어 다음 방향 안내를 보류합니다. $unavailableRecovery"
            direction == RouteFacingDirection.UNKNOWN -> "나침반 방향은 측정되지만 시계 방향을 확정하기 어렵습니다. "
            else -> "시계 방향을 확정하기 어렵습니다. "
        }
    }

    /** The clock describes the current camera frame; the distance and next turn use the route. */
    private fun clockGuidanceContinuation(
        instruction: RouteInstruction,
        direction: RouteFacingDirection,
        afterHeadingCorrection: Boolean,
    ): String {
        val separator = when {
            afterHeadingCorrection -> " "
            instruction.guideIndex != null && instruction.distanceM != null -> ", "
            else -> "입니다. "
        }
        val distance = when {
            instruction.guideIndex == null -> "${instruction.text} "
            instruction.distanceM != null -> "다음 안내 지점까지 경로를 따라 약 ${instruction.distanceM}미터입니다. "
            else -> "다음 안내 지점까지 거리를 확인 중입니다. "
        }
        val action = if (direction == RouteFacingDirection.FRONT) {
            instruction.actionText.orEmpty()
        } else {
            "안내한 방향으로 몸을 돌려주세요."
        }
        return separator + distance + action
    }

    private fun resetRewindEvidence() {
        rewindGuideIndex = null
        rewindSampleCount = 0
        rewindSampleAtMs = null
    }

    private fun resetPassedTurnEvidence() {
        crosswalkPassage = null
        lastPassedImportantTurnProgressM = null
        lastPassedImportantTurnGuideProgressM = null
        lastPassedImportantTurnRawAtMs = null
        lastPassedImportantTurnFilteredAtMs = null
        speechOnlyImportantTurnPassed = false
        interruptPassedTurnEvidence()
    }

    private fun interruptPassedTurnEvidence() {
        passedImportantTurnEvidenceStage = 0
        passedImportantTurnEvidenceRawAtMs = null
        passedImportantTurnEvidenceFilteredAtMs = null
        passedImportantTurnBeyondUpperBoundM = null
    }

    private fun observeArrivalDeparture(raw: TrustedLocation, filtered: FilteredRoutePosition, destination: RoutePoint) {
        val rawDistanceM = haversineMeters(raw.latitude, raw.longitude, destination.latitude, destination.longitude)
        val filteredDistanceM = haversineMeters(
            filtered.point.latitude, filtered.point.longitude, destination.latitude, destination.longitude,
        )
        // Leaving the destination area does not require a successful match to the old route.
        // Both original and filtered observations must independently support that departure.
        // S07-35: departure is proven by distance minus the reported radius, so any trusted-location
        // radius (not only the tighter arrival bound) may withdraw a question it no longer fits.
        val trustedAccuracyM = LocationTrustConfig().maxAccuracyM
        val outside = raw.accuracyM <= trustedAccuracyM &&
            filtered.horizontalAccuracyM <= trustedAccuracyM &&
            rawDistanceM - raw.accuracyM > config.arrivalRadiusM + 5.0 &&
            filteredDistanceM - filtered.horizontalAccuracyM > config.arrivalRadiusM + 5.0
        if (!outside) {
            arrivalDepartureSampleCount = 0
            arrivalDepartureSampleAtMs = null
            return
        }
        val sourceAtMs = minOf(raw.elapsedRealtimeMs, filtered.elapsedRealtimeMs)
        val previousAtMs = arrivalDepartureSampleAtMs
        if (previousAtMs != null && sourceAtMs <= previousAtMs) return
        arrivalDepartureSampleCount = if (previousAtMs != null &&
            sourceAtMs - previousAtMs <= config.maximumOffRouteSampleGapMs
        ) arrivalDepartureSampleCount + 1 else 1
        arrivalDepartureSampleAtMs = sourceAtMs
    }

    /** A single displaced fix may change distance, but cannot restore a previously passed turn. */
    private fun restorePassedGuides(route: WalkingRoute, location: TrustedLocation, progressM: Double?, nowMs: Long): Boolean {
        if (progressM == null || location.accuracyM > LocationTrustConfig().maxAccuracyM || nextGuideIndex == 0) {
            resetRewindEvidence()
            return false
        }
        val marginM = maxOf(config.maximumProgressBacktrackM, location.accuracyM.toDouble() * 2.0, 5.0)
        val candidate = (0 until nextGuideIndex).firstOrNull { index ->
            val guide = route.guidePoints[index]
            val guideProgress = guideProgressDistancesM.getOrNull(index)
            guideProgress != null && !isDepartureGuide(guide, guideProgress) && progressM < guideProgress - marginM
        }
        if (candidate == null) {
            resetRewindEvidence()
            return false
        }
        val previousAtMs = rewindSampleAtMs
        rewindSampleCount = if (rewindGuideIndex == candidate && previousAtMs != null &&
            nowMs > previousAtMs && nowMs - previousAtMs <= config.maximumOffRouteSampleGapMs
        ) rewindSampleCount + 1 else 1
        rewindGuideIndex = candidate
        rewindSampleAtMs = nowMs
        if (rewindSampleCount < 2) return false
        nextGuideIndex = candidate
        resetPassedTurnEvidence()
        // A reapproach is a new traversal of this guide; old approach completions must not
        // suppress its fresh maneuver. Speech tokens are retired by the caller.
        completedSpeechCues.removeAll { (index, _) -> index != null && index >= candidate }
        resetRewindEvidence()
        return true
    }

    private fun projectToRoute(
        location: TrustedLocation,
        route: WalkingRoute,
        previousDistanceFromStartM: Double?,
        maximumBacktrackM: Double,
        maximumAdvanceM: Double,
        continuityDistanceToleranceM: Double = 25.0,
    ): RouteProjection? = projectToCachedRoute(
        location, route, requireNotNull(routeGeometry), previousDistanceFromStartM,
        maximumBacktrackM, maximumAdvanceM, continuityDistanceToleranceM,
        latestRouteMatch?.segmentIndex,
    )

    private fun resolveGuideProgressDistances(route: WalkingRoute): List<Double?> {
        var previousDistanceM = 0.0
        return route.guidePoints.map { guide ->
            val declaredM = guide.distanceFromStartM?.toDouble()
                ?: guide.remainingDistanceM?.let { route.summary.distanceM - it.toDouble() }
            val projectedM = if (declaredM == null) {
                projectToRoute(
                    location = TrustedLocation(guide.point.latitude, guide.point.longitude, 0f, 0L),
                    route = route,
                    previousDistanceFromStartM = previousDistanceM,
                    maximumBacktrackM = 0.0,
                    maximumAdvanceM = Double.POSITIVE_INFINITY,
                )?.takeIf { it.distanceToRouteM <= 30.0 }?.distanceFromStartM
            } else {
                orderedGuideShapeProgressM(route, guide.point, declaredM, previousDistanceM)
            }
            // A response may be accepted with a larger declared-vs-shape error than turn timing
            // can use: user progress is measured on the stored shape, so a guide whose declared
            // distance exceeds the turn-distance bound is timed at its shape position instead.
            val distanceM = when {
                declaredM == null -> projectedM
                config.routeGuideVicinityEnabled && guide.directionalCrosswalkHour() != null -> projectedM
                projectedM != null && abs(declaredM - projectedM) > TURN_GUIDE_DISTANCE_TOLERANCE_M -> projectedM
                else -> declaredM
            }
            // The validated backend contract allows 10 m of guide ordering/rounding noise.
            // Keep that accepted point traversable instead of replacing its progress with null.
            distanceM?.coerceAtLeast(previousDistanceM)?.also { previousDistanceM = it }
        }
    }

    /** Summary-scaled shape progress of the on-route visit closest to the declared progress. */
    private fun orderedGuideShapeProgressM(
        route: WalkingRoute,
        point: RoutePoint,
        declaredM: Double,
        minimumM: Double,
    ): Double? {
        if (route.polyline.size < 2) return null
        val geometry = requireNotNull(routeGeometry)
        val geometricTotalM = geometry.totalM
        if (geometricTotalM <= 0.0 || !geometricTotalM.isFinite()) return null
        val scale = route.summary.distanceM.toDouble().takeIf { it > 0.0 }?.div(geometricTotalM) ?: 1.0
        val location = TrustedLocation(point.latitude, point.longitude, 0f, 0L)
        val longitudeScale = kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy.metersPerLongitudeDegree(point.latitude)
        var best: Double? = null
        for (segment in geometry.segments) {
            val startM = segment.cumulativeM * scale
            val endM = (segment.cumulativeM + segment.lengthM) * scale
            if (endM < minimumM - TURN_GUIDE_DISTANCE_TOLERANCE_M) continue
            val currentBest = best
            val possibleErrorM = maxOf(0.0, startM - declaredM, declaredM - endM)
            if (currentBest != null && possibleErrorM >= abs(currentBest - declaredM)) continue
            if (projectionBoundsDistance(location, segment.start, segment.end, longitudeScale) > 30.0 + 1e-9) continue
            val projected = projectToSegment(location, segment.start, segment.end, longitudeScale)
            val progressM = (segment.cumulativeM + segment.lengthM * projected.fraction) * scale
            if (projected.distanceM > 30.0 || progressM < minimumM - TURN_GUIDE_DISTANCE_TOLERANCE_M) continue
            if (best?.let { abs(progressM - declaredM) < abs(it - declaredM) } != false) best = progressM
        }
        return best
    }

    /**
     * S08-18: the next unpassed non-departure guide in the selector's geometric progress. The
     * selector may use a leg beyond its vertex only after advancePassedGuides has consumed it.
     */
    private fun pendingRouteGuide(route: WalkingRoute, location: TrustedLocation): PendingRouteGuide? {
        val guide = route.guidePoints.getOrNull(nextGuideIndex) ?: return null
        val progressM = guideProgressDistancesM.getOrNull(nextGuideIndex)?.takeIf { it.isFinite() } ?: return null
        if (isDepartureGuide(guide, progressM)) return null
        val geometricTotalM = requireNotNull(routeGeometry).totalM
        if (!geometricTotalM.isFinite() || geometricTotalM <= 0.0) return null
        val declaredM = route.summary.distanceM.toDouble()
        val scale = if (declaredM > 0.0) declaredM / geometricTotalM else 1.0
        return PendingRouteGuide(
            progressM / scale, TURN_GUIDE_DISTANCE_TOLERANCE_M / scale, guidePassageMarginM(location) / scale,
        )
    }

    /**
     * Only an already reserved maneuver survives a pending branch; this is not a match or progress
     * grant. The retained projection must still fit the last accepted visit, while the competing
     * projection must be unreachable along the ordered route within the measured elapsed time.
     */
    private fun retainedBranchTurnDeadline(
        route: WalkingRoute,
        context: RouteGuidanceContext,
        sample: RouteLocationSample,
        nowMs: Long,
        match: RouteCorridorMatchResult,
    ): Long? {
        val cue = pendingSpeechCue ?: return null
        if (!cue.isMappedTurn || cue != offeredSpeechCue || cue.routeRevision != routeRevision ||
            cue.guideIndex != nextGuideIndex || context.routeRevision != routeRevision ||
            context.instruction.guideIndex != nextGuideIndex || !context.instruction.mappedTurn ||
            !context.hasTurnApproachContext() ||
            sample.navigationOnly || positioningEvidenceInterrupted || offRouteGuidanceSuspended || pendingDecision != null
        ) return null
        val guide = route.guidePoints.getOrNull(nextGuideIndex) ?: return null
        val turnPoint = directionalCrosswalkTurns.getOrNull(nextGuideIndex)?.point ?: guide.point
        val (acceptedProgress, acceptedAtMs) = lastAcceptedProgress ?: return null
        val filtered = sample.filteredPosition
        val raw = sample.rawLocation
        val retainedProgress = match.geometricProgressM ?: return null
        val competingProgress = match.competingProgressM
        if (competingProgress == null && (!cue.isCrosswalkApproach || match.segmentIndex != lastAcceptedSegmentIndex)) return null
        val ageMs = nowMs - minOf(acceptedAtMs, context.rawLocation.elapsedRealtimeMs)
        if (ageMs !in 0 until BRANCH_TURN_HOLD_MS ||
            !sample.hasCurrentCoordinates(nowMs) ||
            (match.crossTrackDistanceM ?: return null) > filtered.horizontalAccuracyM.coerceAtLeast(1.0) ||
            !sample.turnRadiusDistanceM(turnPoint).insideTurnRadius() ||
            !sample.rawTurnRadiusDistanceM(turnPoint).insideRawTurnRadius() ||
            match.matchedPoint?.let { haversineMeters(it.latitude, it.longitude, turnPoint.latitude, turnPoint.longitude)
                .insideTurnRadius() } != true ||
            directionalCrosswalkTurns.getOrNull(nextGuideIndex)?.let { !abs(retainedProgress - it.progressM).insideTurnRadius() } == true
        ) return null
        val reach = (filtered.elapsedRealtimeMs - acceptedAtMs) / 1_000.0 * progressPriorSpeedBoundMps +
            maxOf(filtered.horizontalAccuracyM, raw.accuracyM.toDouble()) +
            maxOf(context.guidanceLocation.accuracyM, context.rawLocation.accuracyM)
        if (abs(retainedProgress - acceptedProgress) > reach ||
            (competingProgress != null && abs(competingProgress - acceptedProgress) <= reach)
        ) return null
        return nowMs + (BRANCH_TURN_HOLD_MS - ageMs)
    }

    /** The raw fix has a separate turn allowance. Filtered and ordered evidence keep the fixed radius. */
    private fun inGuideVicinity(
        guide: WalkingRouteGuidePoint,
        guideProgressM: Double?,
        progressM: Double?,
        rawRadiusM: Double = ROUTE_GUIDE_VICINITY_M,
        progressRadiusM: Double = ROUTE_GUIDE_VICINITY_M,
    ): Boolean {
        if (!config.routeGuideVicinityEnabled || !latestRouteMatchUsableForGuidance ||
            positioningEvidenceInterrupted || guideProgressM == null || progressM == null
        ) return false
        val sample = latestLocationSample ?: return false
        val now = latestUpdateNowMs ?: return false
        return !sample.navigationOnly && sample.hasCurrentCoordinates(now) &&
            abs(progressM - guideProgressM) <= progressRadiusM + 1e-6 &&
            sample.rawTurnRadiusDistanceM(guide.point) <= rawRadiusM + 1e-6 &&
            sample.turnRadiusDistanceM(guide.point).insideTurnRadius()
    }

    /** Both measured fixes must have cleared the actual ordered corner, not a provider's nearby label. */
    private fun turnHasOutgoingEvidence(guide: WalkingRouteGuidePoint, guideProgressM: Double?): Boolean {
        val sample = latestLocationSample ?: return false
        val filtered = sample.filteredPosition
        val raw = sample.rawLocation
        val match = currentAcceptedRouteMatchFor(filtered.elapsedRealtimeMs) ?: return false
        val geometry = routeGeometry ?: return false
        val distanceM = route?.summary?.distanceM?.takeIf { it > 0 } ?: return false
        val expectedM = guideProgressM?.let { it * geometry.totalM / distanceM } ?: return false
        val index = match.segmentIndex ?: return false
        val currentLeg = geometry.segments.getOrNull(index) ?: return false
        val corner = (index downTo 1).firstNotNullOfOrNull { cornerIndex ->
            val leg = geometry.segments[cornerIndex]
            if (leg.cumulativeM < expectedM - TURN_GUIDE_DISTANCE_TOLERANCE_M) return false
            val incoming = geometry.segments[cornerIndex - 1]
            val angle = (leg.bearingDeg - incoming.bearingDeg + 540f) % 360f - 180f
            val directionMatches = when (guide.turnType) {
                12, 16, 17 -> angle < -15f
                13, 18, 19 -> angle > 15f
                else -> abs(angle) > 15f
            }
            leg.takeIf {
                it.cumulativeM <= expectedM + TURN_GUIDE_DISTANCE_TOLERANCE_M && directionMatches &&
                    haversineMeters(leg.start.latitude, leg.start.longitude,
                        guide.point.latitude, guide.point.longitude) <= 5.0 &&
                    sameOrderedStraightSegment(geometry, cornerIndex, index)
            }
        } ?: return false
        fun beyond(location: TrustedLocation, radiusM: Double): Boolean {
            val projected = projectToSegment(location, corner.start, currentLeg.end)
            val progressFromCorner = projected.fraction * (currentLeg.cumulativeM + currentLeg.lengthM - corner.cumulativeM)
            return projected.distanceM <= maxOf(1.0, radiusM) && progressFromCorner > radiusM
        }
        return beyond(raw, raw.accuracyM.toDouble()) &&
            beyond(filtered.toTrustedLocation(), filtered.horizontalAccuracyM)
    }

    /** Route progress beyond a guide that passes it; S08-18-F2 shares it with the bearing hold. */
    private fun guidePassageMarginM(location: TrustedLocation): Double =
        if (allowDegradedRouteGuidance) MINIMUM_GUIDE_PASSAGE_MARGIN_M
        else maxOf(MINIMUM_GUIDE_PASSAGE_MARGIN_M, location.accuracyM.toDouble())

    private fun isProtectedGuide(guide: WalkingRouteGuidePoint): Boolean =
        guide.turnType in setOf(12, 13, 14, 16, 17, 18, 19, 125, 126, 128, 218) || CrosswalkReferencePolicy.isCrosswalkGuide(guide)

    private fun hasUnpassedProtectedGuide(route: WalkingRoute): Boolean =
        (nextGuideIndex until route.guidePoints.size).any { index ->
            val guide = route.guidePoints[index]
            isProtectedGuide(guide) && !isDepartureGuide(guide, guideProgressDistancesM.getOrNull(index))
        }

    /** The first protected guide can itself be the endpoint: display progress is clamped there.
     * Require both paired observations, including their uncertainty, beyond that guide. */
    private fun firstProtectedTerminalGuidePassed(
        route: WalkingRoute, raw: TrustedLocation, guideProgressM: Double?, matched: Boolean,
    ): Boolean {
        if (!matched || guideProgressM == null || lastPassedImportantTurnRawAtMs != null) return false
        val sample = latestLocationSample?.takeIf { it.rawLocation.hasSameObservationAs(raw) } ?: return false
        val filtered = sample.filteredPosition
        if (raw.elapsedRealtimeMs != filtered.elapsedRealtimeMs) return false
        val match = currentAcceptedRouteMatchFor(filtered.elapsedRealtimeMs) ?: return false
        if (match.segmentIndex != route.polyline.lastIndex - 1 || match.segmentFraction != 1.0 ||
            match.reason in setOf(RouteMatchReason.AMBIGUOUS_CANDIDATES,
                RouteMatchReason.ACTIVE_BRANCH_RETAINED, RouteMatchReason.BRANCH_SWITCH_PENDING)) return false
        val bearing = match.bearingDeg ?: return false
        val geometry = routeGeometry ?: return false
        if (geometry.totalM <= 0.0 || route.summary.distanceM <= 0) return false
        val gap = haversineMeters(raw.latitude, raw.longitude, filtered.point.latitude, filtered.point.longitude)
        if (gap > raw.accuracyM + filtered.horizontalAccuracyM) return false
        val end = route.polyline.last()
        fun lowerProgress(point: RoutePoint, accuracy: Double): Double {
            val distance = haversineMeters(end.latitude, end.longitude, point.latitude, point.longitude)
            val heading = bearingDegrees(end.latitude, end.longitude, point.latitude, point.longitude)
            val advance = distance * cos(Math.toRadians((heading - bearing).toDouble()))
            return (geometry.totalM + advance - maxOf(MINIMUM_GUIDE_PASSAGE_MARGIN_M, accuracy)) *
                route.summary.distanceM / geometry.totalM
        }
        return lowerProgress(RoutePoint(raw.latitude, raw.longitude), raw.accuracyM.toDouble()) > guideProgressM &&
            lowerProgress(filtered.point, filtered.horizontalAccuracyM) > guideProgressM
    }

    private fun isDepartureGuide(guide: WalkingRouteGuidePoint, progressM: Double?): Boolean =
        (guide.pointType.equals("SP", ignoreCase = true) || guide.turnType == 200) &&
            progressM != null && progressM <= 15.0

    private fun confirmDirectionalCrosswalkPassage(route: WalkingRoute, guideProgressM: Double?): Boolean {
        val sample = latestLocationSample ?: return false
        val raw = sample.rawLocation
        val filtered = sample.filteredPosition
        val match = currentAcceptedRouteMatchFor(filtered.elapsedRealtimeMs) ?: return false
        val geometry = routeGeometry ?: return false
        val segment = match.segmentIndex?.let(geometry.segments::getOrNull) ?: return false
        val prevTurnRawAt = lastPassedImportantTurnRawAtMs
        val prevTurnFilteredAt = lastPassedImportantTurnFilteredAtMs
        if (guideProgressM == null || geometry.totalM <= 0.0 || route.summary.distanceM <= 0 ||
            raw.elapsedRealtimeMs != filtered.elapsedRealtimeMs ||
            (prevTurnRawAt != null && raw.elapsedRealtimeMs <= prevTurnRawAt) ||
            (prevTurnFilteredAt != null && filtered.elapsedRealtimeMs <= prevTurnFilteredAt)
        ) return false
        val stationM = directionalCrosswalkTurns.getOrNull(nextGuideIndex)?.progressM
            ?: guideProgressM * geometry.totalM / route.summary.distanceM
        val filteredM = match.geometricProgressM ?: return false
        val rawProjection = projectToSegment(raw, segment.start, segment.end)
        val rawM = segment.cumulativeM + rawProjection.fraction * segment.lengthM
        val state = crosswalkPassage?.takeIf { it.guideIndex == nextGuideIndex }
            ?: DirectionalCrosswalkPassage(nextGuideIndex).also { crosswalkPassage = it }
        if (filteredM <= stationM && rawM <= stationM) {
            state.witness = null
            if (!state.recheckPublished) state.waitingSinceMs = null
            return false
        }
        val corridorM = maxOf(1.0, raw.accuracyM.toDouble())
        if (rawProjection.distanceM > corridorM ||
            (match.crossTrackDistanceM ?: Double.POSITIVE_INFINITY) > maxOf(1.0, filtered.horizontalAccuracyM)
        ) {
            state.witness = null
            return false
        }
        if (state.waitingSinceMs == null) state.waitingSinceMs = raw.elapsedRealtimeMs
        // LOW can signal that we are no longer approaching the guide, but cannot witness passage.
        if (!match.usableForNavigation() || rawM < stationM + corridorM || filteredM < stationM + maxOf(1.0, filtered.horizontalAccuracyM)) {
            state.witness = null
            return false
        }
        val previous = state.witness
        if (previous != null) {
            val elapsedMs = raw.elapsedRealtimeMs - previous.atMs
            if (elapsedMs <= 0L) return false
            if (elapsedMs <= CROSSWALK_PASSAGE_WITNESS_MS) {
                val rawAdvanceM = rawM - previous.rawM
                val filteredAdvanceM = filteredM - previous.filteredM
                val reachM = progressPriorSpeedBoundMps * elapsedMs / 1_000.0 + corridorM
                if (rawAdvanceM in 0.75..reachM && filteredAdvanceM in 0.75..reachM) return true
                // Preserve the first witness during slow progress, not during reversal or a jump.
                if (rawAdvanceM in 0.0..reachM && filteredAdvanceM in 0.0..reachM) return false
            }
        }
        state.witness = CrosswalkPassageWitness(raw.elapsedRealtimeMs, rawM, filteredM)
        return false
    }

    private fun crosswalkWaitUpdate(
        state: DirectionalCrosswalkPassage, nowMs: Long, diagnostic: RouteAlignmentDiagnostic,
    ): RouteNavigatorUpdate {
        val cancel = pendingSpeechCue != null
        latestGuidanceContext = null
        if (offeredSpeechCue != null) invalidateSpeechCue()
        val rechecking = nowMs - requireNotNull(state.waitingSinceMs) >= CROSSWALK_PASSAGE_RECHECK_MS
        val publish = rechecking && !state.recheckPublished && pendingDecision == null
        if (publish) {
            state.recheckPublished = true
            updatePendingDecision(RouteNavigatorUserDecision.LOCATION_RECHECK)
        }
        return RouteNavigatorUpdate(
            instruction = if (publish) "횡단보도 주변 위치를 다시 확인하고 있습니다. 확인되면 안내를 이어갑니다." else null,
            arrived = false, offRoute = false, shouldReroute = false,
            reason = if (rechecking) "crosswalk_passage_recheck" else "crosswalk_passage_wait",
            pendingUserDecision = pendingDecision, cancelStaleNavigationSpeech = cancel,
            routeAlignmentDiagnostic = diagnostic,
        )
    }

    /** Location progress consumes passed points even if their old utterance was suppressed. */
    private fun advancePassedGuides(
        route: WalkingRoute,
        location: TrustedLocation,
        rawLocation: TrustedLocation,
        progressM: Double?,
        matchedForTurnEvidence: Boolean,
        speechOnlyProjection: Boolean,
        /** R5 (nav-F4): an unresolved stationary jump may pass ordinary guides, never protected ones. */
        holdProtectedGuides: Boolean = false,
        /** S07-15 (R7): the sample resuming after a long-gap realignment passes one guide at most. */
        maximumGuidesPassed: Int = Int.MAX_VALUE,
    ): Boolean {
        val previousIndex = nextGuideIndex
        if (speechOnlyProjection && !matchedForTurnEvidence) {
            val guide = route.guidePoints.getOrNull(nextGuideIndex) ?: return false
            if (config.routeGuideVicinityEnabled && guide.directionalCrosswalkHour() != null) return false
            val guideProgressM = guideProgressDistancesM.getOrNull(nextGuideIndex)
            val passed = progressM != null && guideProgressM != null &&
                progressM >= guideProgressM + 3.0
            if (!isDepartureGuide(guide, guideProgressM) && !passed) return false
            val protectedGuide = isProtectedGuide(guide)
            if (holdProtectedGuides && protectedGuide && !isDepartureGuide(guide, guideProgressM)) return false
            // LOW test guidance changes only the displayed guide. It cannot supply the
            // accepted movement evidence needed to consume a subsequent protected guide.
            if (protectedGuide && (lastPassedImportantTurnRawAtMs != null ||
                    lastPassedImportantTurnProgressM != null || speechOnlyImportantTurnPassed)) {
                return false
            }
            nextGuideIndex += 1
            if (protectedGuide) {
                speechOnlyImportantTurnPassed = true
                lastPassedImportantTurnGuideProgressM = guideProgressM
                interruptPassedTurnEvidence()
            }
            return true
        }
        var passedImportantTurn = false
        var subsequentTurnEvidenceComplete = false
        var subsequentTurnObservedProgressM: Double? = null
        if (speechOnlyImportantTurnPassed && matchedForTurnEvidence && progressM != null) {
            // The first accepted fix after a speech-only turn starts, but does not advance,
            // the evidence sequence for the next important turn.
        lastPassedImportantTurnProgressM = progressM
        lastPassedImportantTurnRawAtMs = rawLocation.elapsedRealtimeMs
        lastPassedImportantTurnFilteredAtMs = latestLocationSample?.filteredPosition?.elapsedRealtimeMs
        interruptPassedTurnEvidence()
            passedImportantTurnEvidenceRawAtMs = rawLocation.elapsedRealtimeMs
            passedImportantTurnEvidenceFilteredAtMs = latestLocationSample?.filteredPosition?.elapsedRealtimeMs
            speechOnlyImportantTurnPassed = false
        }
        val lastProtectedRawAtMs = lastPassedImportantTurnRawAtMs
        val lastProtectedFilteredAtMs = lastPassedImportantTurnFilteredAtMs
        val currentFilteredAtMs = latestLocationSample?.takeIf { it.rawLocation.hasSameObservationAs(rawLocation) }
            ?.filteredPosition?.elapsedRealtimeMs
        if (lastPassedImportantTurnProgressM == null &&
            lastPassedImportantTurnGuideProgressM != null &&
            lastProtectedRawAtMs != null && lastProtectedFilteredAtMs != null &&
            matchedForTurnEvidence && progressM != null && currentFilteredAtMs != null &&
            rawLocation.elapsedRealtimeMs > lastProtectedRawAtMs &&
            currentFilteredAtMs > lastProtectedFilteredAtMs
        ) {
            // A protected departure can be consumed before progress is available. Its
            // first later accepted fix only anchors evidence for the next protected guide.
            lastPassedImportantTurnProgressM = progressM
            lastPassedImportantTurnRawAtMs = rawLocation.elapsedRealtimeMs
            lastPassedImportantTurnFilteredAtMs = currentFilteredAtMs
            interruptPassedTurnEvidence()
            passedImportantTurnEvidenceRawAtMs = rawLocation.elapsedRealtimeMs
            passedImportantTurnEvidenceFilteredAtMs = currentFilteredAtMs
        }
        if (lastPassedImportantTurnProgressM != null && lastPassedImportantTurnGuideProgressM != null &&
            (!config.routeGuideVicinityEnabled || route.guidePoints.getOrNull(nextGuideIndex)?.directionalCrosswalkHour() == null)
        ) {
            val sample = latestLocationSample?.takeIf { it.rawLocation.hasSameObservationAs(rawLocation) }
            val acceptedMatch = sample?.takeIf { matchedForTurnEvidence }?.let {
                currentAcceptedRouteMatchFor(it.filteredPosition.elapsedRealtimeMs)
            }?.takeUnless {
                it.reason in setOf(
                    RouteMatchReason.AMBIGUOUS_CANDIDATES,
                    RouteMatchReason.ACTIVE_BRANCH_RETAINED,
                    RouteMatchReason.BRANCH_SWITCH_PENDING,
                )
            }
            val matchedProgressM = acceptedMatch?.geometricProgressM?.takeIf { it.isFinite() }
            val accuracyM = sample?.filteredPosition?.horizontalAccuracyM?.takeIf { it.isFinite() && it >= 0.0 }
            val rawAccuracyM = sample?.rawLocation?.accuracyM?.takeIf { it.isFinite() && it >= 0f }?.toDouble()
            val rawFilteredGapM = sample?.takeIf {
                it.rawLocation.elapsedRealtimeMs == it.filteredPosition.elapsedRealtimeMs
            }?.let {
                haversineMeters(
                    it.rawLocation.latitude, it.rawLocation.longitude,
                    it.filteredPosition.point.latitude, it.filteredPosition.point.longitude,
                )
            }?.takeIf { it.isFinite() }
            // A filtered route match cannot corroborate movement when its paired raw fix
            // is farther away than the uncertainty reported by the two observations.
            val spatiallyCorroborated = rawAccuracyM != null && accuracyM != null &&
                rawFilteredGapM != null && rawFilteredGapM <= rawAccuracyM + accuracyM
            val nextProtectedGuideIndex = (nextGuideIndex until route.guidePoints.size).firstOrNull {
                isProtectedGuide(route.guidePoints[it])
            }
            val nextTurnProgressM = nextProtectedGuideIndex?.let { guideProgressDistancesM.getOrNull(it) }
            val geometricRouteDistanceM = requireNotNull(routeGeometry).totalM
            val previousTurnProgressM = lastPassedImportantTurnGuideProgressM!!
            if (matchedProgressM == null || accuracyM == null || rawAccuracyM == null ||
                rawFilteredGapM == null || nextTurnProgressM == null || !spatiallyCorroborated ||
                !geometricRouteDistanceM.isFinite() || geometricRouteDistanceM <= 0.0 ||
                route.summary.distanceM <= 0 || !previousTurnProgressM.isFinite() ||
                previousTurnProgressM < 0.0 || !nextTurnProgressM.isFinite() ||
                nextTurnProgressM < previousTurnProgressM ||
                nextTurnProgressM > route.summary.distanceM
            ) {
                interruptPassedTurnEvidence()
            } else {
                val effectiveRadiusM = maxOf(accuracyM, rawAccuracyM + rawFilteredGapM)
                // Display progress stops at the endpoint; passage evidence must still describe
                // observed movement and its full uncertainty interval. Only an accepted final
                // segment match can extend that evidence along the terminal segment direction.
                val terminalBearingDeg = acceptedMatch?.bearingDeg
                val terminalAdvanceM = if (acceptedMatch?.segmentIndex == route.polyline.lastIndex - 1 &&
                    acceptedMatch.segmentFraction == 1.0 && terminalBearingDeg != null
                ) {
                    val endpoint = route.polyline.last()
                    val observed = sample.filteredPosition.point
                    val endpointDistanceM = haversineMeters(
                        endpoint.latitude, endpoint.longitude, observed.latitude, observed.longitude,
                    )
                    val offsetBearingDeg = bearingDegrees(
                        endpoint.latitude, endpoint.longitude, observed.latitude, observed.longitude,
                    )
                    (endpointDistanceM * cos(Math.toRadians(
                        (offsetBearingDeg - terminalBearingDeg).toDouble(),
                    ))).coerceAtLeast(0.0)
                } else 0.0
                val evidenceProgressM = matchedProgressM + terminalAdvanceM
                val summaryScale = route.summary.distanceM / geometricRouteDistanceM
                val lowerBoundM = (evidenceProgressM - effectiveRadiusM) * summaryScale
                val centerProgressM = evidenceProgressM * summaryScale
                val upperBoundM = (evidenceProgressM + effectiveRadiusM) * summaryScale
                if (!lowerBoundM.isFinite() || !centerProgressM.isFinite() ||
                    !upperBoundM.isFinite() || lowerBoundM > upperBoundM
                ) {
                    interruptPassedTurnEvidence()
                    return previousIndex != nextGuideIndex
                }
                subsequentTurnObservedProgressM = centerProgressM
                val filteredAtMs = sample.filteredPosition.elapsedRealtimeMs
                val previousRawAtMs = passedImportantTurnEvidenceRawAtMs
                val previousFilteredAtMs = passedImportantTurnEvidenceFilteredAtMs
                if (previousRawAtMs == null || previousFilteredAtMs == null) {
                    // The first accepted fix after an interruption anchors time, not passage.
                    passedImportantTurnEvidenceRawAtMs = rawLocation.elapsedRealtimeMs
                    passedImportantTurnEvidenceFilteredAtMs = filteredAtMs
                } else if (rawLocation.elapsedRealtimeMs > previousRawAtMs && filteredAtMs > previousFilteredAtMs) {
                    when (passedImportantTurnEvidenceStage) {
                        0 -> if (lowerBoundM > previousTurnProgressM &&
                            (upperBoundM < nextTurnProgressM ||
                                // No full uncertainty interval fits between closer turns.
                                // Its center may anchor the approach, but the next two
                                // observations still must clear the turn and each other.
                                (nextTurnProgressM - previousTurnProgressM <= upperBoundM - lowerBoundM &&
                                    centerProgressM < nextTurnProgressM) ||
                                // After an overshoot (including coincident guides), a fresh
                                // beyond-guide fix may anchor the same three-fix sequence.
                                lowerBoundM > nextTurnProgressM)
                        ) {
                            passedImportantTurnEvidenceStage = 1
                            passedImportantTurnEvidenceRawAtMs = rawLocation.elapsedRealtimeMs
                            passedImportantTurnEvidenceFilteredAtMs = filteredAtMs
                        }
                        1 -> if (lowerBoundM > nextTurnProgressM) {
                            passedImportantTurnEvidenceStage = 2
                            passedImportantTurnBeyondUpperBoundM = upperBoundM
                            passedImportantTurnEvidenceRawAtMs = rawLocation.elapsedRealtimeMs
                            passedImportantTurnEvidenceFilteredAtMs = filteredAtMs
                        }
                        2 -> subsequentTurnEvidenceComplete =
                            lowerBoundM > (passedImportantTurnBeyondUpperBoundM ?: Double.POSITIVE_INFINITY)
                    }
                }
            }
        }
        while (true) {
            if (nextGuideIndex - previousIndex >= maximumGuidesPassed) break
            val guide = route.guidePoints.getOrNull(nextGuideIndex) ?: break
            val guideProgressM = guideProgressDistancesM.getOrNull(nextGuideIndex)
            val protectedGuide = isProtectedGuide(guide)
            val directionalCrosswalk = config.routeGuideVicinityEnabled && guide.directionalCrosswalkHour() != null
            val departureGuide = isDepartureGuide(guide, guideProgressM)
            // LOW can describe the route, but cannot consume a crossing or destination marker.
            if (!departureGuide && !directionalCrosswalk && latestRouteMatch?.quality == RouteMatchQuality.LOW &&
                (guide.turnType == 201 || CrosswalkReferencePolicy.isCrosswalkGuide(guide))
            ) break
            // A completed protected passage uses the same accepted observation as its
            // evidence sequence, including real forward movement beyond the endpoint.
            val passageProgressM = if (protectedGuide && subsequentTurnEvidenceComplete) {
                subsequentTurnObservedProgressM
            } else progressM
            val passedMarginM = guidePassageMarginM(location)
            val ordinaryTurn = protectedGuide && guide.turnType in 12..19 &&
                !CrosswalkReferencePolicy.isCrosswalkGuide(guide)
            val rawRadiusM = if (ordinaryTurn) RAW_TURN_VICINITY_M else ROUTE_GUIDE_VICINITY_M
            val nearGuide = !departureGuide && inGuideVicinity(guide, guideProgressM, progressM, rawRadiusM)
            val outgoingTurnPassed = nearGuide && ordinaryTurn && matchedForTurnEvidence &&
                turnHasOutgoingEvidence(guide, guideProgressM)
            if (nearGuide && ordinaryTurn && !outgoingTurnPassed) break
            val ordinaryVicinityArrival = nearGuide && !protectedGuide && guide.turnType != 201
            val passed = if (directionalCrosswalk) {
                !holdProtectedGuides && matchedForTurnEvidence && confirmDirectionalCrosswalkPassage(route, guideProgressM)
            } else outgoingTurnPassed || ordinaryVicinityArrival || (passageProgressM != null && guideProgressM != null &&
                passageProgressM >= guideProgressM + passedMarginM) ||
                (protectedGuide && firstProtectedTerminalGuidePassed(route, rawLocation, guideProgressM, matchedForTurnEvidence))
            if (!departureGuide && !passed) break
            if (holdProtectedGuides && protectedGuide && !departureGuide) break
            // One accepted fix can jump across nearby guides; the next protected guide needs another fix.
            if (protectedGuide && passedImportantTurn) break
            if (protectedGuide && !matchedForTurnEvidence) break
            val lastTurnProgressM = lastPassedImportantTurnProgressM
            val lastTurnGuideProgressM = lastPassedImportantTurnGuideProgressM
            val lastTurnRawAtMs = lastPassedImportantTurnRawAtMs
            val lastTurnFilteredAtMs = lastPassedImportantTurnFilteredAtMs
            val filteredAtMs = latestLocationSample?.filteredPosition?.elapsedRealtimeMs
            // A protected departure without progress must first establish a later accepted anchor.
            if (!directionalCrosswalk && protectedGuide && lastTurnProgressM == null && lastTurnRawAtMs != null) break
            val plausibleTurnTravel = if (protectedGuide && lastTurnProgressM != null) {
                guideProgressM != null && lastTurnGuideProgressM != null &&
                    guideProgressM.isFinite() && lastTurnGuideProgressM.isFinite() &&
                    guideProgressM >= lastTurnGuideProgressM &&
                    lastTurnRawAtMs != null && lastTurnFilteredAtMs != null && filteredAtMs != null &&
                    rawLocation.elapsedRealtimeMs > lastTurnRawAtMs && filteredAtMs > lastTurnFilteredAtMs &&
                    guideProgressM - lastTurnGuideProgressM <=
                    minOf(
                        rawLocation.elapsedRealtimeMs - lastTurnRawAtMs,
                        filteredAtMs - lastTurnFilteredAtMs,
                    ) * MAX_IMPORTANT_TURN_EVIDENCE_SPEED_MPS / 1_000.0
            } else true
            val observedTurnProgressM = subsequentTurnObservedProgressM ?: progressM
            if (!directionalCrosswalk && protectedGuide && lastTurnProgressM != null &&
                (observedTurnProgressM == null || observedTurnProgressM <= lastTurnProgressM ||
                    !subsequentTurnEvidenceComplete || !plausibleTurnTravel)
            ) break
            nextGuideIndex += 1
            if (directionalCrosswalk) crosswalkPassage = null
            if (protectedGuide) {
                passedImportantTurn = true
                lastPassedImportantTurnProgressM = progressM
                lastPassedImportantTurnGuideProgressM = guideProgressM
                lastPassedImportantTurnRawAtMs = rawLocation.elapsedRealtimeMs
                lastPassedImportantTurnFilteredAtMs = latestLocationSample?.filteredPosition?.elapsedRealtimeMs
                interruptPassedTurnEvidence()
                passedImportantTurnEvidenceRawAtMs = rawLocation.elapsedRealtimeMs
                passedImportantTurnEvidenceFilteredAtMs = latestLocationSample?.filteredPosition?.elapsedRealtimeMs
            }
        }
        return previousIndex != nextGuideIndex
    }

    /** A plain relay end marker is not a maneuver; real turns and crossings keep their passage checks. */
    private fun mayOfferDestinationApproach(route: WalkingRoute, instruction: RouteInstruction): Boolean {
        if (instruction.destinationNotice) return false
        val guide = route.guidePoints.getOrNull(nextGuideIndex)
        if (instruction.passageConfirmation &&
            (!route.provider.isRelayWalkingRouteProvider || guide?.turnType != 201)
        ) return false
        return guide == null || guide.turnType == 201 && !CrosswalkReferencePolicy.isCrosswalkGuide(guide)
    }

    /** Provider coordinate families/alternatives never prove a walkable entrance or final link. */
    private fun unconfirmedDestinationAccessWarning(): String {
        val candidates = requestedDestinationCoordinateEvidence?.candidates
        val provenance = if (!candidates.isNullOrEmpty()) {
            "지도에서 받은 목적지 위치는"
        } else "목적지 위치는"
        return provenance + " 실제 출입구와 다를 수 있습니다. " +
            "출입구까지의 통로는 확인되지 않았습니다. "
    }

    private fun RouteLocationSample.turnRadiusDistanceM(point: RoutePoint): Double =
        haversineMeters(filteredPosition.point.latitude, filteredPosition.point.longitude, point.latitude, point.longitude)

    private fun RouteLocationSample.rawTurnRadiusDistanceM(point: RoutePoint): Double =
        haversineMeters(rawLocation.latitude, rawLocation.longitude, point.latitude, point.longitude)

    private fun RouteCorridorMatchResult.isWithinTurnVicinity(sample: RouteLocationSample, turn: RouteDirectionalTurn): Boolean {
        val point = matchedPoint ?: return false
        val progress = geometricProgressM ?: return false
        return abs(progress - turn.progressM).insideTurnCommandProgressWindow() &&
            haversineMeters(point.latitude, point.longitude, turn.point.latitude, turn.point.longitude).insideTurnRadius() &&
            sample.rawTurnRadiusDistanceM(turn.point).insideRawTurnRadius()
    }

    private fun Double.insideTurnRadius(): Boolean = this <= ROUTE_GUIDE_VICINITY_M + 1e-6
    private fun Double.insideRawTurnRadius(): Boolean = this <= RAW_TURN_VICINITY_M + 1e-6
    private fun Double.insideTurnCommandProgressWindow(): Boolean = this <= TURN_COMMAND_PROGRESS_WINDOW_M + 1e-6

    private fun turnPositionRejection(
        guide: WalkingRouteGuidePoint?,
        sample: RouteLocationSample?,
        nowMs: Long?,
    ): String? {
        if (guide == null) return "no_pending_guide"
        if (guide.directionalCrosswalkHour() == null) {
            if (CrosswalkReferencePolicy.isCrosswalkGuide(guide)) return "crosswalk_reference_only"
            if (guide.turnType !in 12..19) return "guide_not_a_turn"
        }
        return when {
            sample == null || nowMs == null || !sample.hasCurrentCoordinates(nowMs) -> "position_not_current"
            sample.navigationOnly -> "position_reference_only"
            currentAcceptedRouteMatchFor(sample.filteredPosition.elapsedRealtimeMs) == null -> "route_match_not_accepted"
            else -> null
        }
    }

    private fun instructionForCurrentGuide(
        route: WalkingRoute, location: TrustedLocation,
        speechProgressM: Double? = progressDistanceM,
        allowPassageConfirmation: Boolean = true,
    ): RouteInstruction {
        val guide = route.guidePoints.getOrNull(nextGuideIndex)
        if (guide != null) {
            val guideProgressM = guideProgressDistancesM.getOrNull(nextGuideIndex)
            val overshootM = if (speechProgressM != null && guideProgressM != null)
                speechProgressM - guideProgressM else null
            val sample = latestLocationSample
            if (config.routeGuideVicinityEnabled && turnPositionRejection(guide, sample, latestUpdateNowMs) == null) {
                val currentSample = requireNotNull(sample)
                val crosswalkTurn = directionalCrosswalkTurns.getOrNull(nextGuideIndex)
                val distanceM = currentSample.turnRadiusDistanceM(crosswalkTurn?.point ?: guide.point)
                if (distanceM.insideTurnRadius()) {
                    val hour = guide.directionalCrosswalkHour()
                    if (hour != null) {
                        val command = crosswalkTurn != null &&
                            currentAcceptedRouteMatchFor(currentSample.filteredPosition.elapsedRealtimeMs)
                                ?.isWithinTurnVicinity(currentSample, crosswalkTurn) == true
                        val text = if (command)
                            "경로 기준 ${hour}시 방향으로 꺾으세요. 횡단보도 주변을 확인하세요."
                        else "경로 기준 ${hour}시 방향에 횡단보도가 있습니다. 주변을 확인하세요."
                        return RouteInstruction(text, nextGuideIndex, distanceM.roundToInt(),
                            turnApproach = true, mappedTurn = true, directionalCrosswalkApproach = true,
                            crosswalkTurnAction = command)
                    } else if (!isDepartureGuide(guide, guideProgressM) &&
                        inGuideVicinity(guide, guideProgressM, speechProgressM, rawRadiusM = RAW_TURN_VICINITY_M,
                            progressRadiusM = TURN_COMMAND_PROGRESS_WINDOW_M)
                    ) {
                        // Preserve the ordinary mapped maneuver and its route-relative wording.
                        guide.maneuverInstruction()?.let { maneuver ->
                            return RouteInstruction(text = maneuver, guideIndex = nextGuideIndex,
                                distanceM = distanceM.roundToInt(), turnApproach = true, mappedTurn = guide.turnType != 14,
                                actionText = (NEAR_PENDING_TURN_PREFIX + maneuver).takeUnless { guide.turnType == 14 })
                        }
                    }
                }
            }
            if (allowPassageConfirmation && overshootM != null && overshootM > 0.0 &&
                !(config.routeGuideVicinityEnabled && guide.directionalCrosswalkHour() != null)
            ) {
                // A slight projection overshoot can precede passage evidence. Keep the mapped
                // turn as route information, not as a new command or a confirmed passage.
                val turnOverview = if (overshootM <= MINIMUM_GUIDE_PASSAGE_MARGIN_M &&
                    guide.turnType?.let { it in 12..19 } == true && !CrosswalkReferencePolicy.isCrosswalkGuide(guide)
                ) guide.maneuverOverview(null) else null
                return RouteInstruction(
                    text = turnOverview?.let { "$it 안내 지점 통과 여부를 확인 중입니다." }
                        ?: "안내 지점 통과 여부를 확인 중입니다.",
                    guideIndex = nextGuideIndex,
                    passageConfirmation = true,
                )
            }
            val routeDistanceToGuideM = speechProgressM?.let { progressM ->
                guideProgressM?.let { (it - progressM).coerceAtLeast(0.0).roundToInt() }
            }
            CrosswalkReferencePolicy.noticeFor(guide)?.let { notice ->
                // Only mapped ordinary maneuvers and directional crossing references survive
                // a crossing marker, never provider commands or signal-based permission to cross.
                val maneuver = guide.takeIf { it.turnType in setOf(11, 12, 13, 14, 16, 17, 18, 19, 212, 213, 214, 215, 216, 217) }
                    ?.maneuverInstruction() ?: "횡단보도 안내 지점입니다."
                val prefix = routeDistanceToGuideM?.let { "${it}m 앞, " } ?: ""
                return RouteInstruction(
                    text = "$prefix$maneuver $notice",
                    guideIndex = nextGuideIndex,
                    distanceM = routeDistanceToGuideM,
                    actionText = "다음 안내 지점에서 경로 기준으로 $maneuver $notice",
                )
            }
            val instruction = guide.maneuverInstruction()
            val text = instruction ?: routeDistanceToGuideM?.let { distanceM ->
                "전방 ${distanceM}m 안내 지점까지 이동하세요."
            } ?: "다음 안내 지점까지 이동하세요."
            return RouteInstruction(
                text = if (routeDistanceToGuideM != null && routeDistanceToGuideM > 0 && instruction != null) {
                    "${routeDistanceToGuideM}m 앞, $text"
                } else {
                    text
                },
                guideIndex = nextGuideIndex,
                distanceM = routeDistanceToGuideM,
                actionText = instruction?.takeUnless { config.routeGuideVicinityEnabled && guide.turnType in 12..19 }?.let {
                    guide.facilityNameKo()?.let { facility -> "다음 안내 지점은 $facility 진입 지점입니다." }
                        ?: "다음 안내 지점에서 경로 기준으로 $it"
                },
            )
        }
        val endpoint = route.polyline.last()
        val destination = route.arrivalTarget() ?: endpoint
        val endpointGapM = haversineMeters(endpoint.latitude, endpoint.longitude, destination.latitude, destination.longitude)
        val routeRemainingM = speechProgressM?.let { progressM ->
            (route.summary.distanceM - progressM).coerceAtLeast(0.0).roundToInt()
        }
        val routeEndGapNotice = endpointGapM > config.arrivalRadiusM && routeRemainingM != null &&
            routeRemainingM <= maxOf(20, location.accuracyM.roundToInt())
        val text = if (endpointGapM > config.arrivalRadiusM) {
            if (routeRemainingM == null) {
                "남은 거리를 확인 중입니다."
            } else if (routeRemainingM <= maxOf(20, location.accuracyM.roundToInt())) {
                // S20-27: the route end is not the destination. Say how far apart they are (10 m steps),
                // as information only: there is no route for that gap, so it is never a move command.
                val gapM = (((endpointGapM + 5.0) / 10.0).toInt() * 10).coerceAtLeast(10)
                "경로 종점입니다. 요청한 목적지는 종점에서 직선으로 약 ${gapM}m 떨어져 있습니다. " +
                    "요청한 목적지의 최종 접근을 확인하세요."
            } else {
                "종점까지 약 ${routeRemainingM}m 남았습니다."
            }
        } else {
            routeRemainingM?.let { remainingM ->
                val label = if (route.provider.isRelayWalkingRouteProvider) "안내 종점" else "목적지"
                "${label}까지 약 ${remainingM}m 남았습니다."
            } ?: "남은 거리를 확인 중입니다."
        }
        return RouteInstruction(text = text, guideIndex = null, distanceM = routeRemainingM,
            routeEndGapNotice = routeEndGapNotice)
    }
}

private fun TrustedLocation.hasCurrentCoordinates(nowMs: Long): Boolean =
    latitude.isFinite() && latitude in -90.0..90.0 &&
        longitude.isFinite() && longitude in -180.0..180.0 &&
        accuracyM.isFinite() && accuracyM >= 0f && elapsedRealtimeMs >= 0L &&
        nowMs >= elapsedRealtimeMs && nowMs - elapsedRealtimeMs <= LocationTrustConfig().maxAgeMs

/** Shared by the actor and the read-only callback classifier; sector confirmation is separate. */
private fun RouteFacingGuidanceResult.losesEvidenceTo(
    measured: RouteFacingGuidanceResult,
    current: RouteFacingGuidanceResult,
): Boolean =
    (direction != RouteFacingDirection.UNKNOWN && current.direction == RouteFacingDirection.UNKNOWN) ||
        (clockRange != null && !clockReferenceOverlaps(measured)) ||
        (clockHour != null && measured.clockHour == null && !measured.clockPrecisionAvailable &&
            !clockReferenceOverlaps(measured)) ||
        current.direction == direction.reversed() || commandReversedBy(current)

/** Full support for a not-yet-started packet, independently of adjacent PLAYING continuity. */
private fun RouteFacingGuidanceResult.fullySupportedBy(current: RouteFacingGuidanceResult): Boolean =
    direction == current.direction && if (clockRange != null) rangeCovers(current)
    else (clockHour != null && clockHour == current.clockHour && current.clockRange == null) ||
        sharesNominalClockBoundaryWith(current)

/** Compare with the original offered representative, never accumulate small later turns. */
private fun RouteFacingGuidanceResult.sharesNominalClockBoundaryWith(current: RouteFacingGuidanceResult): Boolean {
    if (direction != current.direction || clockReferenceKind != RouteClockReferenceKind.NOMINAL_TREND_CLOCK ||
        current.clockReferenceKind != RouteClockReferenceKind.NOMINAL_TREND_CLOCK
    ) return false
    val offeredHour = clockHour ?: return false
    val currentHour = current.clockHour ?: return false
    val clockwiseSteps = (currentHour - offeredHour + 12) % 12
    if (clockwiseSteps != 1 && clockwiseSteps != 11) return false
    val offeredAngle = signedDifferenceDegrees ?: return false
    val currentAngle = current.signedDifferenceDegrees ?: return false
    return abs((currentAngle - offeredAngle + 540.0) % 360.0 - 180.0) <=
        NOMINAL_CLOCK_BOUNDARY_CONTINUITY_DEGREES
}

/** Partial nominal overlap retains grace; full same-command support can recover. */
private fun RouteFacingGuidanceResult.isWeakerNominalClockFor(offered: RouteFacingGuidanceResult?): Boolean =
    clockReferenceKind == RouteClockReferenceKind.NOMINAL_TREND_CLOCK &&
        offered?.clockReferenceKind == RouteClockReferenceKind.REPORTED_ERROR &&
        offered.clockReferenceOverlaps(this) && !offered.fullySupportedBy(this)

/**
 * S08-23 (nav-F2): a fresh usable facing reverses an offered command beyond the margin it was
 * classified with: an "ahead" cue once the route is more than a right angle off either side, a
 * left/right cue once the route is on the other side of the phone's front (not across the back).
 */
private fun RouteFacingGuidanceResult.commandReversedBy(fresh: RouteFacingGuidanceResult): Boolean {
    if (fresh.direction == RouteFacingDirection.UNKNOWN) return false
    val difference = fresh.signedDifferenceDegrees ?: return false
    val margin = fresh.directionMarginDegrees ?: return false
    return when (direction) {
        RouteFacingDirection.FRONT -> abs(difference) - margin > 90.0
        RouteFacingDirection.LEFT -> difference - margin > 0.0 && difference + margin < 180.0
        RouteFacingDirection.RIGHT -> difference + margin < 0.0 && difference - margin > -180.0
        RouteFacingDirection.BEHIND, RouteFacingDirection.UNKNOWN -> false
    }
}

/** S08-23: the direction whose body-turn command means the opposite; UNKNOWN has none. */
private fun RouteFacingDirection.reversed(): RouteFacingDirection? = when (this) {
    RouteFacingDirection.FRONT -> RouteFacingDirection.BEHIND
    RouteFacingDirection.BEHIND -> RouteFacingDirection.FRONT
    RouteFacingDirection.LEFT -> RouteFacingDirection.RIGHT
    RouteFacingDirection.RIGHT -> RouteFacingDirection.LEFT
    RouteFacingDirection.UNKNOWN -> null
}

private data class StationaryJumpAnchor(val progressM: Double, val stepProgressM: Double, val atElapsedRealtimeMs: Long)

enum class RouteDirectionGraceMode { NORMAL, GRACE_RETAINED, RECHECK_WAIT, PROBLEM }
enum class RouteDirectionGraceAuthorization { NORMAL_PENDING, GRACE_PACKET, RECOVERED_GRACE_PACKET, NORMAL_FRESH_REVALIDATED }

/** Read-only diagnostic values. Times and quality come from the original evidence, never a new fix. */
data class RouteDirectionGraceSnapshot(
    val mode: RouteDirectionGraceMode,
    val episodeId: Long?,
    val onsetElapsedRealtimeMs: Long?,
    val deadlineElapsedRealtimeMs: Long?,
    val reason: RouteCompassHeadingReason?,
    val retainedObservedAtElapsedRealtimeMs: Long?,
    val retainedSource: RouteFacingSource?,
    val retainedReportedHeadingAccuracyDegrees: Double?,
    val authorizedCueRevision: Long? = null,
    val authorizationKind: RouteDirectionGraceAuthorization? = null,
    val authorizationEpisodeId: Long? = null,
    val authorizationDeadlineElapsedRealtimeMs: Long? = null,
    val authorizationObservedAtElapsedRealtimeMs: Long? = null,
)

private data class RetainedRouteDirection(
    val routeRevision: Long,
    val guideIndex: Int?,
    val directionOnly: Boolean,
    val bearingDegrees: Double?,
    val segmentIndex: Int?,
    val geometry: RouteGeometryCache?,
    val referencePhase: RouteAlignmentReason,
    val classifiedAtMs: Long,
    val observation: RouteFacingObservation,
    val facing: RouteFacingGuidanceResult,
    val normalValidUntilMs: Long,
) {
    fun matches(context: RouteGuidanceContext): Boolean = routeRevision == context.routeRevision &&
        guideIndex == context.instruction.guideIndex && directionOnly == context.directionOnly &&
        sameOrderedStraightSegment(geometry, segmentIndex, context.alignment.diagnostic.segmentIndex) &&
        referencePhase == context.alignment.diagnostic.reason

    fun facingFor(context: RouteGuidanceContext): RouteFacingGuidanceResult? {
        if (!matches(context)) return null
        val cached = RouteFacingGuidance.evaluateRetainedReference(context.alignment.bearingDegrees,
            observation, classifiedAtMs, context.alignment.bearingUncertaintyDegrees)
        return cached.takeIf { it.hasClockReference && it.direction == facing.direction &&
            facing.clockReferenceOverlaps(it) }
    }
}

/** A provider's split of one ordered straight leg is not a new movement target.
 * Require every intervening leg to keep the same bearing; a parallel return branch or corner
 * cannot qualify merely because its endpoint bearing happens to agree. The one-degree bound
 * is the existing RouteCorridorMatcher straight-run classification, not a facing grace change.
 */
private fun sameOrderedStraightSegment(geometry: RouteGeometryCache?, previous: Int?, current: Int?): Boolean {
    if (previous == current) return true
    if (geometry == null || previous == null || current == null) return false
    val first = minOf(previous, current)
    val last = maxOf(previous, current)
    if (first < 0 || last >= geometry.segments.size) return false
    val reference = geometry.segments[first].bearingDeg.toDouble()
    if (!reference.isFinite()) return false
    return (first..last).all { index ->
        val segment = geometry.segments[index]
        segment.lengthM.isFinite() && segment.lengthM > 0.01 && segment.bearingDeg.isFinite() &&
            abs((segment.bearingDeg.toDouble() - reference + 540.0) % 360.0 - 180.0) <= 1.0
    }
}

private data class RecoveredDirectionGracePacket(
    val token: RouteSpeechCueToken,
    val retained: RetainedRouteDirection,
    val episodeId: Long,
    val startedAtMs: Long,
    val deadlineMs: Long,
    val recoveredAtMs: Long,
)

private data class NormalDirectionGracePacket(
    val token: RouteSpeechCueToken,
    val episodeId: Long,
    val retained: RetainedRouteDirection,
)

private data class FreshDirectionStartAuthorization(
    val token: RouteSpeechCueToken,
    val observation: RouteFacingObservation,
    val authorizedAtMs: Long,
    val validUntilMs: Long,
)

private data class DirectionRecheckEpisode(
    val id: Long,
    val routeRevision: Long,
    val startedAtMs: Long,
    val deadlineMs: Long,
    val lastCheckedAtMs: Long,
    val retained: RetainedRouteDirection?,
    val latestRejectedObservedAtMs: Long,
    val problemPublished: Boolean = false,
    val retentionUsable: Boolean = true,
)

private data class DirectionContinuity(
    val retained: RetainedRouteDirection? = null,
    val retainedFacing: RouteFacingGuidanceResult? = null,
    val waiting: Boolean = false,
    val problemTransition: Boolean = false,
    val revoked: Boolean = false,
    val withholdFreshReference: Boolean = false,
)

/** S07-15 (R7): how an accepted sample relates to a long position gap. */
private enum class GapRealignment { NONE, HOLD, RESUME }

private data class RouteInstruction(
    val text: String,
    val guideIndex: Int?,
    val distanceM: Int? = null,
    val passageConfirmation: Boolean = false,
    val turnApproach: Boolean = false,
    val mappedTurn: Boolean = false,
    val directionalCrosswalkApproach: Boolean = false,
    val crosswalkTurnAction: Boolean = false,
    val destinationApproach: Boolean = false,
    val routeEndGapNotice: Boolean = false,
    /** Action at the guide only; never an approach-distance sentence reused as an action. */
    val actionText: String? = null,
    val parallelSidewalk: Boolean = false,
    val sidewalkCorner: Boolean = false,
) {
    // Both explain destination context without a relative direction or a movement claim.
    val destinationNotice: Boolean get() = destinationApproach || routeEndGapNotice
}

private data class TurnAlignmentObservation(val guideIndex: Int, val firstAtMs: Long, val latestAtMs: Long)

private data class SidewalkTurnDelivery(val guideIndex: Int, val spokenAtMs: Long)

private data class CompletedRouteSpeechCue(
    val guideIndex: Int?,
    val distanceBand: Int,
    val directionOnly: Boolean,
    val facingDirection: RouteFacingDirection?,
    val clockHour: Int?,
    val destinationNotice: Boolean = false,
    val recoveryExplanation: Boolean = false,
    val clockRange: RouteClockRange? = null,
    val isMappedTurn: Boolean = false,
    val crosswalkTurnAction: Boolean = false,
    val turnAlignment: Boolean = false,
    val walkingDirection: Boolean = false,
    val parallelSidewalk: Boolean = false,
    val incomingTurn: Boolean = false,
    val compasslessTurnExit: Boolean = false,
) {
    val sidewalkStraight: Boolean get() = parallelSidewalk && distanceBand == -1

    /** A clock number appearing or disappearing alone does not restart the completed cadence. */
    fun covers(other: CompletedRouteSpeechCue): Boolean =
        guideIndex == other.guideIndex && directionOnly == other.directionOnly &&
            destinationNotice == other.destinationNotice &&
            isMappedTurn == other.isMappedTurn && crosswalkTurnAction == other.crosswalkTurnAction &&
            turnAlignment == other.turnAlignment &&
            walkingDirection == other.walkingDirection &&
            parallelSidewalk == other.parallelSidewalk &&
            recoveryExplanation == other.recoveryExplanation &&
            incomingTurn == other.incomingTurn && compasslessTurnExit == other.compasslessTurnExit &&
            (isMappedTurn || compasslessTurnExit || (distanceBand == other.distanceBand && facingDirection == other.facingDirection &&
                clockRange == other.clockRange &&
                (clockHour == other.clockHour || clockHour == null || other.clockHour == null)))
}

private data class TerminalApproachEvidence(
    val rawM: Double, val filteredM: Double, val atMs: Long, val verified: Boolean = false,
)

private data class RouteGeometryRecoveryEpisode(
    val routeRevision: Long, val startedAtMs: Long, val deadlineMs: Long,
    val retained: RouteGuidanceContext?, val lastBadRawAtMs: Long, val lastBadFilteredAtMs: Long,
    val firstRecovery: RouteGeometryRecoverySample? = null, val problemPublished: Boolean = false,
)
private data class RouteGeometryRecoverySample(val sample: RouteLocationSample, val match: RouteCorridorMatchResult)

private class DirectionalCrosswalkPassage(val guideIndex: Int) {
    var witness: CrosswalkPassageWitness? = null
    var waitingSinceMs: Long? = null
    var recheckPublished = false
}

private data class CrosswalkPassageWitness(val atMs: Long, val rawM: Double, val filteredM: Double)

private data class RouteGuidanceContext(
    val routeRevision: Long,
    val rawLocation: TrustedLocation,
    val guidanceLocation: TrustedLocation,
    val instruction: RouteInstruction,
    val alignment: RouteAlignmentSelection,
    val positionEstimateUncertain: Boolean,
    val offRoute: Boolean,
    val stepProgressConsistent: Boolean?,
    val directionOnly: Boolean = false,
    val departureSidewalk: Boolean = false,
    /** Observed speed between the last two samples (GNSS beyond uncertainty, or steps); null if none. */
    val recentMovementSpeedMps: Double? = null,
    val walkingEvidence: RouteWalkingEvidence? = null,
)

private data class RouteLocationSample(
    val rawLocation: TrustedLocation,
    val filteredPosition: FilteredRoutePosition,
) {
    val navigationOnly: Boolean get() = rawLocation.navigationOnly || filteredPosition.navigationOnly
    /** Uncertainty metadata alone must not become a new position or cancel duplicate speech retries. */
    fun hasSameObservationAs(other: RouteLocationSample?): Boolean = other != null &&
        rawLocation.hasSameObservationAs(other.rawLocation) &&
        filteredPosition.copy(uncertaintyKind = other.filteredPosition.uncertaintyKind) == other.filteredPosition

    /** Shared with the user's arrival request; overlap is deliberately not a precise position. */
    fun possiblyNearDestination(destination: RoutePoint, arrivalRadiusM: Double): Boolean {
        val areaM = arrivalRadiusM + 5.0
        val maxAccuracyM = LocationTrustConfig().maxAccuracyM
        return rawLocation.accuracyM <= maxAccuracyM && filteredPosition.horizontalAccuracyM <= maxAccuracyM &&
            haversineMeters(rawLocation.latitude, rawLocation.longitude,
                destination.latitude, destination.longitude) - rawLocation.accuracyM <= areaM &&
            haversineMeters(filteredPosition.point.latitude, filteredPosition.point.longitude,
                destination.latitude, destination.longitude) - filteredPosition.horizontalAccuracyM <= areaM
    }

    fun hasCurrentCoordinates(nowMs: Long): Boolean = rawLocation.hasCurrentCoordinates(nowMs) &&
        filteredPosition.toTrustedLocation().hasCurrentCoordinates(nowMs)
}

private data class RouteWalkingEvidence(
    val latest: RouteWalkingFix,
    val anchor: RouteWalkingFix,
    val hasQualifiedLeg: Boolean = false,
    val confirmedAtMs: Long? = null,
    val acceptedSinceMs: Long? = null,
)

private data class RouteWalkingFix(val sample: RouteLocationSample, val segmentIndex: Int, val progressM: Double) {
    val atMs: Long get() = sample.rawLocation.elapsedRealtimeMs

    fun follows(previous: RouteWalkingFix, bearing: Double, qualifiedLeg: Boolean): Boolean {
        val intervalS = (atMs - previous.atMs) / 1_000.0
        if (intervalS <= 0.0 || qualifiedLeg && intervalS < 1.0) return false
        val advanceM = progressM - previous.progressM
        if (advanceM / intervalS !in 0.35..3.5) return false

        fun observedCourseFollows(beforeLat: Double, beforeLon: Double, afterLat: Double, afterLon: Double, radiusM: Double): Boolean {
            val distanceM = haversineMeters(beforeLat, beforeLon, afterLat, afterLon)
            if (distanceM / intervalS !in 0.35..3.5) return false
            val course = bearingDegrees(beforeLat, beforeLon, afterLat, afterLon).toDouble()
            val error = abs((course - bearing + 540.0) % 360.0 - 180.0)
            return error <= WALKING_DIRECTION_MAX_BEARING_ERROR_DEG && (!qualifiedLeg || (advanceM > radiusM && distanceM > radiusM &&
                error + Math.toDegrees(atan2(radiusM, distanceM)) <= 30.0))
        }

        val raw = sample.rawLocation
        val priorRaw = previous.sample.rawLocation
        if (!observedCourseFollows(priorRaw.latitude, priorRaw.longitude, raw.latitude, raw.longitude,
                maxOf(1.0, priorRaw.accuracyM.toDouble()) + maxOf(1.0, raw.accuracyM.toDouble()))) return false
        val fix = sample.filteredPosition
        val priorFix = previous.sample.filteredPosition
        return observedCourseFollows(priorFix.point.latitude, priorFix.point.longitude, fix.point.latitude, fix.point.longitude,
            maxOf(1.0, priorFix.horizontalAccuracyM) + maxOf(1.0, fix.horizontalAccuracyM))
    }
}

private fun TrustedLocation.hasSameObservationAs(other: TrustedLocation): Boolean =
    copy(uncertaintyKind = other.uncertaintyKind) == other

private data class RouteProjection(
    val distanceToRouteM: Double,
    val distanceFromStartM: Double,
    val bearingDeg: Float,
    val segmentIndex: Int,
    val segmentStart: RoutePoint,
    val segmentEnd: RoutePoint,
)

private fun scaleGeometricProgressToRouteSummary(
    route: WalkingRoute,
    geometry: RouteGeometryCache,
    geometricProgressM: Double,
): Double {
    val geometricTotalM = geometry.totalM
    if (geometricTotalM <= 0.0 || !geometricTotalM.isFinite()) return geometricProgressM
    val declaredDistanceM = route.summary.distanceM.toDouble()
    val scale = if (declaredDistanceM > 0.0) declaredDistanceM / geometricTotalM else 1.0
    return (geometricProgressM * scale).coerceIn(0.0, maxOf(declaredDistanceM, geometricTotalM * scale))
}

private fun FilteredRoutePosition.withMovementHeading(
    previous: FilteredRoutePosition?,
): FilteredRoutePosition {
    if (heading != null || previous == null) return this
    val movementDistanceM = haversineMeters(
        previous.point.latitude,
        previous.point.longitude,
        point.latitude,
        point.longitude,
    )
    val combinedAccuracyM = hypot(previous.horizontalAccuracyM, horizontalAccuracyM)
    if (movementDistanceM <= combinedAccuracyM || movementDistanceM <= 0.0) return this
    val headingStandardDeviationDeg = Math.toDegrees(atan2(combinedAccuracyM, movementDistanceM))
    if (!headingStandardDeviationDeg.isFinite() || headingStandardDeviationDeg > 45.0) return this
    return copy(
        heading = RouteHeadingEstimate(
            degrees = bearingDegrees(
                previous.point.latitude,
                previous.point.longitude,
                point.latitude,
                point.longitude,
            ).toDouble(),
            standardDeviationDeg = headingStandardDeviationDeg.coerceAtLeast(8.0),
        ),
    )
}

private fun projectToCachedRoute(
    location: TrustedLocation,
    route: WalkingRoute,
    geometry: RouteGeometryCache,
    previousDistanceFromStartM: Double?,
    maximumBacktrackM: Double,
    maximumAdvanceM: Double,
    continuityDistanceToleranceM: Double,
    preferredSegmentIndex: Int?,
): RouteProjection? {
    val geometricTotalM = geometry.totalM
    if (geometricTotalM <= 0.0 || !geometricTotalM.isFinite()) return null
    val routeScale = route.summary.distanceM.toDouble().takeIf { it > 0.0 }?.div(geometricTotalM) ?: 1.0
    val longitudeScale = kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy.metersPerLongitudeDegree(location.latitude)
    var best: RouteProjection? = null
    var continuousBest: RouteProjection? = null
    val minimumContinuousM = previousDistanceFromStartM?.minus(maximumBacktrackM)?.coerceAtLeast(0.0)
    val maximumContinuousM = previousDistanceFromStartM?.plus(maximumAdvanceM)
    fun project(segment: RouteGeometrySegment): RouteProjection {
        val projected = projectToSegment(location, segment.start, segment.end, longitudeScale)
        return RouteProjection(
            distanceToRouteM = projected.distanceM,
            distanceFromStartM = (segment.cumulativeM + segment.lengthM * projected.fraction) * routeScale,
            bearingDeg = segment.bearingDeg,
            segmentIndex = segment.index,
            segmentStart = segment.start,
            segmentEnd = segment.end,
        )
    }
    fun closer(candidate: RouteProjection, current: RouteProjection?): Boolean = current == null ||
        candidate.distanceToRouteM < current.distanceToRouteM ||
        (candidate.distanceToRouteM == current.distanceToRouteM && candidate.segmentIndex < current.segmentIndex)
    fun consider(segment: RouteGeometrySegment) {
        val boundM = projectionBoundsDistance(location, segment.start, segment.end, longitudeScale)
        val canBeContinuous = minimumContinuousM != null && maximumContinuousM != null &&
            (segment.cumulativeM + segment.lengthM) * routeScale >= minimumContinuousM &&
            segment.cumulativeM * routeScale <= maximumContinuousM
        if (best != null && boundM > requireNotNull(best).distanceToRouteM + 1e-9 &&
            (!canBeContinuous || (continuousBest != null &&
                boundM > requireNotNull(continuousBest).distanceToRouteM + 1e-9))
        ) return
        val candidate = project(segment)
        if (closer(candidate, best)) best = candidate
        if (minimumContinuousM != null && maximumContinuousM != null &&
            candidate.distanceFromStartM in minimumContinuousM..maximumContinuousM && closer(candidate, continuousBest)
        ) continuousBest = candidate
    }
    val nearbyStart = preferredSegmentIndex?.minus(12)?.coerceAtLeast(0)
    val nearbyEnd = preferredSegmentIndex?.plus(12)?.coerceAtMost(geometry.segments.lastIndex)
    if (nearbyStart != null && nearbyEnd != null) {
        for (index in nearbyStart..nearbyEnd) consider(geometry.segments[index])
    }
    // Keep the global minimum and continuous alternative even after a local candidate was found.
    // This restores displacement/re-entry and preserves loops and overlapping route visits.
    for (segment in geometry.segments) {
        if (nearbyStart == null || nearbyEnd == null || segment.index !in nearbyStart..nearbyEnd) consider(segment)
    }
    val globalBest = best ?: return null
    if (previousDistanceFromStartM == null) {
        val start = route.polyline.first()
        val distanceToStartM = haversineMeters(location.latitude, location.longitude, start.latitude, start.longitude)
        if (distanceToStartM <= maxOf(15.0, location.accuracyM.toDouble() * 2.0)) {
            var earliest: RouteProjection? = null
            for (segment in geometry.segments) {
                if (projectionBoundsDistance(location, segment.start, segment.end, longitudeScale) > globalBest.distanceToRouteM + 15.0 + 1e-9) continue
                val candidate = project(segment)
                if (candidate.distanceToRouteM <= globalBest.distanceToRouteM + 15.0 &&
                    (earliest == null || candidate.distanceFromStartM < requireNotNull(earliest).distanceFromStartM)
                ) earliest = candidate
            }
            return earliest ?: globalBest
        }
    }
    val continuous = continuousBest
    return if (continuous != null && continuous.distanceToRouteM <= globalBest.distanceToRouteM + continuityDistanceToleranceM) {
        continuous
    } else {
        globalBest
    }
}

/** A conservative bound in exactly the longitude frame used by this file's projection. */
private fun projectionBoundsDistance(
    location: TrustedLocation,
    start: RoutePoint,
    end: RoutePoint,
    longitudeScale: Double,
): Double {
    val wrap = kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy::wrapLongitudeDegrees
    val ax = -wrap(location.longitude - start.longitude) * longitudeScale
    val bx = ax + wrap(end.longitude - start.longitude) * longitudeScale
    val ay = (start.latitude - location.latitude) * kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy.METERS_PER_DEGREE
    val by = (end.latitude - location.latitude) * kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy.METERS_PER_DEGREE
    val east = maxOf(0.0, minOf(ax, bx), -maxOf(ax, bx))
    val north = maxOf(0.0, minOf(ay, by), -maxOf(ay, by))
    return hypot(east, north)
}

private data class SegmentProjection(val fraction: Double, val distanceM: Double)

private fun projectToSegment(
    location: TrustedLocation,
    start: RoutePoint,
    end: RoutePoint,
    longitudeScale: Double = kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy.metersPerLongitudeDegree(location.latitude),
): SegmentProjection {
    val latScale = kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy.METERS_PER_DEGREE
    val lonScale = longitudeScale
    val wrap = kr.co.hanium.dreamup.walksafe.navigation.positioning.LocalGeodesy::wrapLongitudeDegrees
    val ax = -wrap(location.longitude - start.longitude) * lonScale
    val ay = (start.latitude - location.latitude) * latScale
    val bx = ax + wrap(end.longitude - start.longitude) * lonScale
    val by = (end.latitude - location.latitude) * latScale
    val abx = bx - ax
    val aby = by - ay
    val denominator = abx * abx + aby * aby
    val fraction = if (denominator <= 0.000001) 0.0 else (-(ax * abx + ay * aby) / denominator).coerceIn(0.0, 1.0)
    return SegmentProjection(
        fraction = fraction,
        distanceM = kotlin.math.hypot(ax + abx * fraction, ay + aby * fraction),
    )
}

fun distanceToPolylineMeters(location: TrustedLocation, polyline: List<RoutePoint>): Double {
    if (polyline.isEmpty()) return Double.POSITIVE_INFINITY
    if (polyline.size == 1) {
        val point = polyline.single()
        return haversineMeters(location.latitude, location.longitude, point.latitude, point.longitude)
    }
    return polyline.zipWithNext().minOf { (a, b) -> distanceToSegmentMeters(location, a, b) }
}

private fun distanceToSegmentMeters(location: TrustedLocation, start: RoutePoint, end: RoutePoint): Double {
    return projectToSegment(location, start, end).distanceM
}

private fun WalkingRoute.localRouteFingerprint(): String {
    val canonical = buildString {
        append(priority).append('|')
        append(summary.distanceM).append('|').append(summary.durationS)
        polyline.forEach { point ->
            append('|').append(point.latitude).append(',').append(point.longitude)
        }
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    return "tmap-local:" + digest.take(12).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
