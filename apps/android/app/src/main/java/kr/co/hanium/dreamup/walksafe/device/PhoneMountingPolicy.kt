package kr.co.hanium.dreamup.walksafe.device

import kr.co.hanium.dreamup.walksafe.session.EnvironmentEvidenceStatus
import kr.co.hanium.dreamup.walksafe.session.WalkRuntimeEpoch
import kr.co.hanium.dreamup.walksafe.session.WalkSessionReadinessEvidence

enum class PhoneMountingMethod {
    CHEST_FORWARD,
    NECKLACE_FORWARD,
    HANDHELD,
    POCKET,
    UNKNOWN,
}

data class PhoneMountingUserConfirmation(
    val epoch: WalkRuntimeEpoch,
    val confirmedAtElapsedRealtimeMs: Long,
    val method: PhoneMountingMethod,
    val postFaultCorrectionConfirmed: Boolean,
)

/** Requests fresh sensor checks; never asserts a mounting method or changes observations. */
data class PhoneMountingCheckRequest(
    val epoch: WalkRuntimeEpoch,
    val requestId: Long,
    val requestedAtElapsedRealtimeMs: Long,
)

data class ApprovedPhoneMountingProfile(
    val profileId: String,
    val cameraFrameQualityProfileId: String,
    /** Maximum age for camera-derived mounting evidence. */
    val maximumEvidenceAgeMs: Long,
    val maximumRuntimeRetryAttempts: Int,
    /** A user confirmation is session-bound and may remain valid longer than a camera frame. */
    val maximumUserConfirmationAgeMs: Long,
) {
    constructor(
        profileId: String,
        cameraFrameQualityProfileId: String,
        maximumEvidenceAgeMs: Long,
        maximumRuntimeRetryAttempts: Int,
    ) : this(
        profileId = profileId,
        cameraFrameQualityProfileId = cameraFrameQualityProfileId,
        maximumEvidenceAgeMs = maximumEvidenceAgeMs,
        maximumRuntimeRetryAttempts = maximumRuntimeRetryAttempts,
        maximumUserConfirmationAgeMs = maximumEvidenceAgeMs,
    )

    init {
        require(profileId.isNotBlank()) { "profileId must not be blank" }
        require(cameraFrameQualityProfileId.isNotBlank()) {
            "cameraFrameQualityProfileId must not be blank"
        }
        require(maximumEvidenceAgeMs >= 0L) {
            "maximumEvidenceAgeMs must not be negative"
        }
        require(maximumRuntimeRetryAttempts > 0) {
            "maximumRuntimeRetryAttempts must be positive"
        }
        require(maximumUserConfirmationAgeMs >= 0L) {
            "maximumUserConfirmationAgeMs must not be negative"
        }
    }
}

data class PhoneMountingRuntimeState(
    val epoch: WalkRuntimeEpoch,
    val approvedProfile: ApprovedPhoneMountingProfile?,
    val correctionRequiredSinceElapsedRealtimeMs: Long? = null,
    val failedRuntimeRetryAttempts: Int = 0,
    val safetyStopRequired: Boolean = false,
    // Existing fault states remain conservative; only a known camera-quality episode clears this.
    val requiresExplicitCorrection: Boolean = true,
) {
    init {
        require(failedRuntimeRetryAttempts >= 0) {
            "failedRuntimeRetryAttempts must not be negative"
        }
    }
}

enum class PhoneMountingStatus {
    SUITABLE,
    CORRECTION_REQUIRED,
    UNUSABLE,
}

enum class PhoneMountingAssessmentPhase {
    PREFLIGHT,
    ACTIVE,
}

enum class PhoneMountingReason(
    val accessibleReasonKo: String,
    val accessibleActionKo: String,
    val speakReason: Boolean = true,
    private val spokenActionKo: String = accessibleActionKo,
) {
    PASSED(
        "휴대전화가 앞을 향하도록 고정되었고 카메라 상태가 확인되었습니다.",
        "보행을 시작하거나 다시 시작하기 전 주변 안전을 한 번 더 확인하세요.",
    ),
    SENSOR_CHECK_PASSED(
        "카메라 방향과 영상 품질이 실제 센서 점검 기준을 충족했습니다.",
        "장착 방식을 자동 판별한 결과는 아닙니다. 휴대전화를 앞을 향하게 안정적으로 유지하세요.",
    ),
    CHECK_REQUEST_EPOCH_MISMATCH(
        "이전 보행의 센서 점검 요청은 현재 보행에 사용할 수 없습니다.",
        "현재 목적지에서 안내 시작을 다시 선택하세요.",
        speakReason = false,
    ),
    CHECK_REQUEST_INVALID(
        "센서 점검 요청 시각이나 요청 정보가 올바르지 않습니다.",
        "안내 시작을 다시 선택해 새 센서 점검을 요청하세요.",
    ),
    POST_CHECK_CAMERA_EVIDENCE_REQUIRED(
        "이번 안내 시작 요청 이후의 새 카메라 측정이 필요합니다.",
        "휴대전화를 앞을 향하게 유지하고 새 센서 점검 결과를 기다리세요.",
        speakReason = false,
        spokenActionKo = "휴대전화를 앞을 향하게 유지하면 다시 확인합니다.",
    ),
    POST_FAULT_CHECK_REQUEST_REQUIRED(
        "장착 문제가 발생한 뒤의 새 센서 점검 요청이 필요합니다.",
        "안전한 곳에서 자세를 바로잡고 점검을 다시 요청하세요.",
    ),
    PROFILE_NOT_APPROVED(
        "승인된 휴대전화 장착 기준이 없어 장착 상태를 확인할 수 없습니다.",
        "보행을 시작하지 말고 기존 보조수단을 계속 사용하세요.",
    ),
    STATE_EPOCH_MISMATCH(
        "이전 보행의 장착 상태가 남아 있어 현재 보행에 사용할 수 없습니다.",
        "안전한 곳에서 장착 상태를 다시 확인하세요.",
        speakReason = false,
    ),
    USER_CONFIRMATION_MISSING(
        "휴대전화 정면 고정 확인이 필요합니다.",
        "휴대전화를 앞을 향하도록 고정한 뒤 화면의 장착 확인을 선택하세요.",
        speakReason = false,
    ),
    USER_CONFIRMATION_EPOCH_MISMATCH(
        "이전 보행에서 확인한 장착 정보는 현재 보행에 사용할 수 없습니다.",
        "현재 보행 화면에서 장착 상태를 다시 확인하세요.",
        speakReason = false,
    ),
    USER_CONFIRMATION_STALE(
        "장착 확인 시간이 오래되었거나 올바르지 않습니다.",
        "휴대전화 장착 상태를 지금 다시 확인하세요.",
        speakReason = false,
        spokenActionKo = "화면에서 장착 상태를 다시 확인하세요.",
    ),
    PROHIBITED_MOUNTING_METHOD(
        "손에 들거나 주머니에 넣은 휴대전화는 안전한 장착으로 인정되지 않습니다.",
        "휴대전화를 몸 앞에 세로로 고정하고 후면 카메라가 바깥을 향하게 하세요.",
        speakReason = false,
    ),
    CAMERA_EVIDENCE_MISSING(
        "카메라 방향과 가림, 영상 품질을 확인할 수 없습니다.",
        "렌즈가 앞을 향하고 가리지 않았는지 확인한 뒤 다시 검사하세요.",
    ),
    CAMERA_EPOCH_MISMATCH(
        "이전 보행에서 측정한 카메라 상태는 현재 보행에 사용할 수 없습니다.",
        "현재 장착 상태에서 카메라 검사를 다시 실행하세요.",
        speakReason = false,
    ),
    CAMERA_PROFILE_MISMATCH(
        "승인된 카메라 검사 기준과 현재 검사 기준이 일치하지 않습니다.",
        "보행을 시작하지 말고 공식 지원 설정에서 다시 검사하세요.",
    ),
    CAMERA_EVIDENCE_STALE(
        "카메라 장착 검사가 오래되었거나 측정 시간이 올바르지 않습니다.",
        "현재 장착 상태에서 카메라 검사를 다시 실행하세요.",
        speakReason = false,
    ),
    POST_CONFIRMATION_CAMERA_EVIDENCE_REQUIRED(
        "현재 장착을 확인하기 전에 측정한 카메라 결과는 사용할 수 없습니다.",
        "장착 확인 뒤 새 카메라 검사가 끝날 때까지 기다리세요.",
        speakReason = false,
        spokenActionKo = "휴대전화를 앞을 향하게 유지하면 다시 확인합니다.",
    ),
    CAMERA_QUALITY_UNKNOWN(
        "카메라 장착 품질을 신뢰할 수 있는 근거가 부족합니다.",
        "렌즈 방향과 가림을 확인한 뒤 다시 검사하세요.",
        speakReason = false,
    ),
    CAMERA_ANGLE_RECHECK(
        "휴대전화 기울기의 작은 변화를 다시 확인하고 있습니다.",
        "휴대전화를 앞을 향하게 유지하면 새 측정으로 자동 확인합니다.",
        speakReason = false,
    ),
    CAMERA_QUALITY_FAILED(
        "카메라 방향, 가림 또는 영상 품질이 장착 기준에 맞지 않습니다.",
        "휴대전화 위치와 렌즈 가림을 바로잡은 뒤 다시 검사하세요.",
        speakReason = false,
    ),
    POST_FAULT_CAMERA_EVIDENCE_REQUIRED(
        "장착 문제가 발생하기 전에 측정한 카메라 결과로는 카메라 안내를 재개할 수 없습니다.",
        "장착 교정을 확인한 뒤 새 카메라 검사 결과를 기다리세요.",
        speakReason = false,
    ),
    POST_FAULT_CONFIRMATION_REQUIRED(
        "장착 문제를 바로잡았다는 새 확인 없이는 카메라 안내를 재개할 수 없습니다.",
        "현재 장착 상태를 확인하고 교정 완료를 명시적으로 선택하세요.",
        speakReason = false,
    ),
    RETRY_LIMIT_REACHED(
        "제한된 장착 재검사에서 상태가 회복되지 않았습니다.",
        "카메라 위험 안내를 이용할 수 없습니다. 안전한 곳에서 장착 상태를 확인하세요.",
        speakReason = false,
    ),
    SAFETY_STOP_LATCHED(
        "장착 문제로 카메라 안내가 제한되어 자동으로 재개할 수 없습니다.",
        "안전한 곳에서 멈춘 뒤 새 보행으로 장착 확인을 다시 시작하세요.",
        speakReason = false,
    ),
    ;

    /** The screen keeps the detailed cause while speech focuses on the required action. */
    val spokenGuidanceKo: String
        get() = if (speakReason) "$accessibleReasonKo $spokenActionKo" else spokenActionKo
}

data class PhoneMountingAssessment(
    val phase: PhoneMountingAssessmentPhase,
    val status: PhoneMountingStatus,
    val reason: PhoneMountingReason,
    val profileId: String?,
    val nextState: PhoneMountingRuntimeState,
    val retryAllowed: Boolean,
    val assessedAtElapsedRealtimeMs: Long? = null,
    val readinessEvidence: List<WalkSessionReadinessEvidence> = emptyList(),
) {
    val canStartOrResumeDetection: Boolean
        get() = status == PhoneMountingStatus.SUITABLE

    val mustSuppressDetectionOutput: Boolean
        get() = status != PhoneMountingStatus.SUITABLE

    val requiresSafetyStop: Boolean
        get() =
            phase == PhoneMountingAssessmentPhase.ACTIVE &&
                status == PhoneMountingStatus.UNUSABLE

    private val cameraOnlyRestriction: Boolean
        get() = phase == PhoneMountingAssessmentPhase.ACTIVE &&
            status == PhoneMountingStatus.CORRECTION_REQUIRED && !nextState.requiresExplicitCorrection

    val accessibleReasonKo: String
        get() = if (cameraOnlyRestriction) "카메라 영상 품질을 다시 확인하고 있습니다." else reason.accessibleReasonKo

    val accessibleActionKo: String
        get() = if (cameraOnlyRestriction) {
            "렌즈가 앞을 향하고 가리지 않게 유지하세요. 새 영상이 확인되면 카메라 안내가 자동으로 회복됩니다."
        } else reason.accessibleActionKo

    val spokenGuidanceKo: String
        get() = if (cameraOnlyRestriction) {
            "$accessibleReasonKo $accessibleActionKo"
        } else if (
            phase == PhoneMountingAssessmentPhase.ACTIVE &&
            status == PhoneMountingStatus.CORRECTION_REQUIRED &&
            reason in setOf(
                PhoneMountingReason.PROHIBITED_MOUNTING_METHOD,
                PhoneMountingReason.CAMERA_EVIDENCE_MISSING,
                PhoneMountingReason.CAMERA_EPOCH_MISMATCH,
                PhoneMountingReason.CAMERA_EVIDENCE_STALE,
                PhoneMountingReason.POST_CHECK_CAMERA_EVIDENCE_REQUIRED,
                PhoneMountingReason.POST_CONFIRMATION_CAMERA_EVIDENCE_REQUIRED,
                PhoneMountingReason.CAMERA_QUALITY_UNKNOWN,
                PhoneMountingReason.CAMERA_QUALITY_FAILED,
            )
        ) {
            // Physical mounting and invalid evidence faults still need an explicit correction.
            "휴대전화를 앞을 향하게 고정하고 렌즈 가림을 바로잡은 뒤 화면에서 장착 교정을 확인하세요."
        } else {
            reason.spokenGuidanceKo
        }
}

object PhoneMountingPolicy {
    val productionProfile: ApprovedPhoneMountingProfile? = null

    private val allowedMethods = setOf(
        PhoneMountingMethod.CHEST_FORWARD,
        PhoneMountingMethod.NECKLACE_FORWARD,
    )

    fun initialState(
        epoch: WalkRuntimeEpoch,
        approvedProfile: ApprovedPhoneMountingProfile?,
    ) = PhoneMountingRuntimeState(
        epoch = epoch,
        approvedProfile = approvedProfile,
    )

    fun assess(
        phase: PhoneMountingAssessmentPhase,
        currentEpoch: WalkRuntimeEpoch,
        nowElapsedRealtimeMs: Long,
        userConfirmation: PhoneMountingUserConfirmation?,
        cameraFrameQuality: CameraFrameQualityAssessment?,
        previousState: PhoneMountingRuntimeState,
        runtimeRetryRequested: Boolean = false,
        checkRequest: PhoneMountingCheckRequest? = null,
    ): PhoneMountingAssessment = assessCurrentEvidence(
        phase = phase,
        currentEpoch = currentEpoch,
        nowElapsedRealtimeMs = nowElapsedRealtimeMs,
        userConfirmation = userConfirmation,
        cameraFrameQuality = cameraFrameQuality,
        previousState = previousState,
        runtimeRetryRequested = runtimeRetryRequested,
        checkRequest = checkRequest,
    ).let { assessment ->
        val profile = previousState.approvedProfile
        assessment.copy(
            assessedAtElapsedRealtimeMs = nowElapsedRealtimeMs,
            readinessEvidence = if (profile != null && assessment.canStartOrResumeDetection) {
                buildList {
                    val camera = checkNotNull(cameraFrameQuality)
                    add(
                        WalkSessionReadinessEvidence(
                            source = "phone_mounting:camera",
                            observedAtElapsedRealtimeMs = checkNotNull(camera.observedAtElapsedRealtimeMs),
                            maxAgeMs = minOf(profile.maximumEvidenceAgeMs, checkNotNull(camera.maximumEvidenceAgeMs)),
                            sourceVersion = checkNotNull(camera.profileId),
                            requiredVersion = profile.cameraFrameQualityProfileId,
                        ),
                    )
                    if (checkRequest == null) {
                        add(
                            WalkSessionReadinessEvidence(
                                source = "phone_mounting:user_confirmation",
                                observedAtElapsedRealtimeMs = checkNotNull(userConfirmation).confirmedAtElapsedRealtimeMs,
                                maxAgeMs = profile.maximumUserConfirmationAgeMs,
                                sourceVersion = profile.profileId,
                            ),
                        )
                    }
                }
            } else {
                emptyList()
            },
        )
    }

    private fun assessCurrentEvidence(
        phase: PhoneMountingAssessmentPhase,
        currentEpoch: WalkRuntimeEpoch,
        nowElapsedRealtimeMs: Long,
        userConfirmation: PhoneMountingUserConfirmation?,
        cameraFrameQuality: CameraFrameQualityAssessment?,
        previousState: PhoneMountingRuntimeState,
        runtimeRetryRequested: Boolean,
        checkRequest: PhoneMountingCheckRequest?,
    ): PhoneMountingAssessment {
        require(
            phase == PhoneMountingAssessmentPhase.ACTIVE || !runtimeRetryRequested,
        ) {
            "runtime retry is only valid during an active walk"
        }
        val state = previousState
        if (state.epoch != currentEpoch) {
            return unusable(
                phase = phase,
                previousState = state,
                reason = PhoneMountingReason.STATE_EPOCH_MISMATCH,
            )
        }
        if (state.safetyStopRequired) {
            return unusable(
                phase = phase,
                previousState = state,
                reason = PhoneMountingReason.SAFETY_STOP_LATCHED,
            )
        }

        val profile = state.approvedProfile ?: return unusable(
            phase = phase,
            previousState = state,
            reason = PhoneMountingReason.PROFILE_NOT_APPROVED,
        )

        val failureReason = validateCurrentEvidence(
            phase = phase,
            currentEpoch = currentEpoch,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
            userConfirmation = userConfirmation,
            cameraFrameQuality = cameraFrameQuality,
            profile = profile,
            checkRequest = checkRequest,
        )
        if (failureReason != null) {
            val runtimeReason = if (phase == PhoneMountingAssessmentPhase.ACTIVE &&
                failureReason == PhoneMountingReason.CAMERA_QUALITY_FAILED &&
                cameraFrameQuality?.reason == CameraFrameQualityReason.MOUNT_ANGLE_RECHECK_PENDING &&
                (state.correctionRequiredSinceElapsedRealtimeMs == null || !state.requiresExplicitCorrection)
            ) PhoneMountingReason.CAMERA_ANGLE_RECHECK else failureReason
            if (phase == PhoneMountingAssessmentPhase.PREFLIGHT) {
                return preflightCorrection(
                    profile = profile,
                    previousState = state,
                    reason = failureReason,
                )
            }
            val cameraOnlyFailure = isRecoverableCameraOnlyFailure(runtimeReason, cameraFrameQuality, state, nowElapsedRealtimeMs)
            return correctionOrStop(
                // A queued recheck must not supersede a good frame captured later on the
                // camera thread. Its measurement time, not UI delivery, defines ordering.
                faultAtElapsedRealtimeMs = if (cameraOnlyFailure &&
                    cameraFrameQuality?.reason == CameraFrameQualityReason.MOUNT_ANGLE_RECHECK_PENDING
                ) requireNotNull(cameraFrameQuality.observedAtElapsedRealtimeMs) else nowElapsedRealtimeMs,
                profile = profile,
                previousState = state,
                reason = runtimeReason,
                runtimeRetryRequested = runtimeRetryRequested,
                cameraOnlyFailure = cameraOnlyFailure,
            )
        }

        val faultSince = state.correctionRequiredSinceElapsedRealtimeMs
        if (phase == PhoneMountingAssessmentPhase.ACTIVE && faultSince != null) {
            val cameraObservedAt = cameraFrameQuality?.observedAtElapsedRealtimeMs
            if (cameraObservedAt == null || cameraObservedAt <= faultSince) {
                return correctionAfterFaultOrStop(
                    profile = profile,
                    previousState = state,
                    reason = PhoneMountingReason.POST_FAULT_CAMERA_EVIDENCE_REQUIRED,
                    runtimeRetryRequested = runtimeRetryRequested,
                )
            }
            if (state.requiresExplicitCorrection) {
                val sensorCheckAt = checkRequest?.requestedAtElapsedRealtimeMs?.takeIf { it > faultSince }
                val explicitCorrectionAt = userConfirmation?.takeIf {
                    it.epoch == currentEpoch && it.method in allowedMethods &&
                        it.postFaultCorrectionConfirmed && it.confirmedAtElapsedRealtimeMs > faultSince &&
                        isFresh(it.confirmedAtElapsedRealtimeMs, nowElapsedRealtimeMs, profile.maximumUserConfirmationAgeMs)
                }?.confirmedAtElapsedRealtimeMs
                // The native start request remains the sensor owner; a later explicit correction
                // is also valid, but its own identity, method and lifetime must still be checked.
                val correctionRequestedAt = listOfNotNull(sensorCheckAt, explicitCorrectionAt).maxOrNull()
                if (correctionRequestedAt == null) {
                    return correctionAfterFaultOrStop(
                        profile = profile,
                        previousState = state,
                        reason = if (checkRequest != null) {
                            PhoneMountingReason.POST_FAULT_CHECK_REQUEST_REQUIRED
                        } else {
                            PhoneMountingReason.POST_FAULT_CONFIRMATION_REQUIRED
                        },
                        runtimeRetryRequested = runtimeRetryRequested,
                    )
                }
                if (cameraObservedAt <= correctionRequestedAt) {
                    return correctionAfterFaultOrStop(
                        profile = profile,
                        previousState = state,
                        reason = PhoneMountingReason.POST_FAULT_CAMERA_EVIDENCE_REQUIRED,
                        runtimeRetryRequested = runtimeRetryRequested,
                    )
                }
            }
        }

        return PhoneMountingAssessment(
            phase = phase,
            status = PhoneMountingStatus.SUITABLE,
            reason = if (checkRequest != null) PhoneMountingReason.SENSOR_CHECK_PASSED else PhoneMountingReason.PASSED,
            profileId = profile.profileId,
            nextState = state.copy(
                correctionRequiredSinceElapsedRealtimeMs = null,
                failedRuntimeRetryAttempts = 0,
            ),
            retryAllowed = false,
        )
    }

    private fun isRecoverableCameraOnlyFailure(
        reason: PhoneMountingReason,
        camera: CameraFrameQualityAssessment?,
        previousState: PhoneMountingRuntimeState,
        nowMs: Long,
    ): Boolean {
        if (previousState.correctionRequiredSinceElapsedRealtimeMs != null &&
            previousState.requiresExplicitCorrection
        ) return false
        val measured = camera ?: return false
        val cameraOnlyQualityFailure = measured.status == EnvironmentEvidenceStatus.FAIL &&
            measured.reason in setOf(
                CameraFrameQualityReason.FRAME_UNAVAILABLE,
                CameraFrameQualityReason.BRIGHTNESS_OUTSIDE_APPROVED_RANGE,
                CameraFrameQualityReason.OCCLUSION_OUTSIDE_APPROVED_RANGE,
                CameraFrameQualityReason.SHAKE_OUTSIDE_APPROVED_RANGE,
                CameraFrameQualityReason.MOUNT_ANGLE_RECHECK_PENDING,
            )
        if (reason in setOf(PhoneMountingReason.CAMERA_QUALITY_FAILED, PhoneMountingReason.CAMERA_ANGLE_RECHECK)) return cameraOnlyQualityFailure
        // Expiry of a known PASS restricts output until a new frame passes; it does not establish
        // a physical mounting fault. Existing rejected causes still keep their original boundary.
        val observedAt = measured.observedAtElapsedRealtimeMs ?: return false
        val maximumAge = measured.maximumEvidenceAgeMs ?: return false
        val knownPriorPass = measured.status == EnvironmentEvidenceStatus.PASS &&
            measured.reason == CameraFrameQualityReason.PASSED
        val qualifiedAngleRecheck = measured.status == EnvironmentEvidenceStatus.FAIL &&
            measured.reason == CameraFrameQualityReason.MOUNT_ANGLE_RECHECK_PENDING
        return reason == PhoneMountingReason.CAMERA_EVIDENCE_STALE &&
            (knownPriorPass || qualifiedAngleRecheck || cameraOnlyQualityFailure &&
                previousState.correctionRequiredSinceElapsedRealtimeMs != null &&
                !previousState.requiresExplicitCorrection) && observedAt >= 0L &&
            nowMs >= observedAt && maximumAge >= 0L
    }

    private fun preflightCorrection(
        profile: ApprovedPhoneMountingProfile,
        previousState: PhoneMountingRuntimeState,
        reason: PhoneMountingReason,
    ) = PhoneMountingAssessment(
        phase = PhoneMountingAssessmentPhase.PREFLIGHT,
        status = PhoneMountingStatus.CORRECTION_REQUIRED,
        reason = reason,
        profileId = profile.profileId,
        nextState = previousState.copy(
            correctionRequiredSinceElapsedRealtimeMs = null,
            failedRuntimeRetryAttempts = 0,
            safetyStopRequired = false,
        ),
        retryAllowed = true,
    )

    private fun validateCurrentEvidence(
        phase: PhoneMountingAssessmentPhase,
        currentEpoch: WalkRuntimeEpoch,
        nowElapsedRealtimeMs: Long,
        userConfirmation: PhoneMountingUserConfirmation?,
        cameraFrameQuality: CameraFrameQualityAssessment?,
        profile: ApprovedPhoneMountingProfile,
        checkRequest: PhoneMountingCheckRequest?,
    ): PhoneMountingReason? {
        val confirmation = userConfirmation
        if (checkRequest != null) {
            if (checkRequest.epoch != currentEpoch) return PhoneMountingReason.CHECK_REQUEST_EPOCH_MISMATCH
            if (checkRequest.requestId <= 0L || checkRequest.requestedAtElapsedRealtimeMs < 0L ||
                checkRequest.requestedAtElapsedRealtimeMs > nowElapsedRealtimeMs
            ) return PhoneMountingReason.CHECK_REQUEST_INVALID
            if (confirmation?.epoch == currentEpoch &&
                confirmation.method in setOf(PhoneMountingMethod.HANDHELD, PhoneMountingMethod.POCKET)
            ) return PhoneMountingReason.PROHIBITED_MOUNTING_METHOD
        } else {
            if (confirmation == null) return PhoneMountingReason.USER_CONFIRMATION_MISSING
            if (confirmation.epoch != currentEpoch) {
                return PhoneMountingReason.USER_CONFIRMATION_EPOCH_MISMATCH
            }
            if (!isFresh(
                    observedAtElapsedRealtimeMs = confirmation.confirmedAtElapsedRealtimeMs,
                    nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                    maximumAgeMs = profile.maximumUserConfirmationAgeMs,
                )
            ) {
                return PhoneMountingReason.USER_CONFIRMATION_STALE
            }
            if (confirmation.method !in allowedMethods) {
                return PhoneMountingReason.PROHIBITED_MOUNTING_METHOD
            }
        }

        val camera = cameraFrameQuality ?: return PhoneMountingReason.CAMERA_EVIDENCE_MISSING
        if (camera.epoch != currentEpoch) {
            return PhoneMountingReason.CAMERA_EPOCH_MISMATCH
        }
        if (camera.profileId != profile.cameraFrameQualityProfileId) {
            return PhoneMountingReason.CAMERA_PROFILE_MISMATCH
        }
        val cameraMaximumAgeMs = camera.maximumEvidenceAgeMs
            ?: return PhoneMountingReason.CAMERA_EVIDENCE_STALE
        val cameraObservedAt = camera.observedAtElapsedRealtimeMs
            ?: return PhoneMountingReason.CAMERA_EVIDENCE_STALE
        if (!isFresh(
                observedAtElapsedRealtimeMs = cameraObservedAt,
                nowElapsedRealtimeMs = nowElapsedRealtimeMs,
                maximumAgeMs = minOf(profile.maximumEvidenceAgeMs, cameraMaximumAgeMs),
            )
        ) {
            return PhoneMountingReason.CAMERA_EVIDENCE_STALE
        }
        if (checkRequest != null && cameraObservedAt <= checkRequest.requestedAtElapsedRealtimeMs) {
            return PhoneMountingReason.POST_CHECK_CAMERA_EVIDENCE_REQUIRED
        }
        if (checkRequest == null && phase == PhoneMountingAssessmentPhase.PREFLIGHT &&
            cameraObservedAt <= requireNotNull(confirmation).confirmedAtElapsedRealtimeMs
        ) {
            return PhoneMountingReason.POST_CONFIRMATION_CAMERA_EVIDENCE_REQUIRED
        }
        if (
            camera.status == EnvironmentEvidenceStatus.PASS &&
            camera.reason != CameraFrameQualityReason.PASSED
        ) {
            return PhoneMountingReason.CAMERA_QUALITY_UNKNOWN
        }
        return when (camera.status) {
            EnvironmentEvidenceStatus.PASS -> null
            EnvironmentEvidenceStatus.FAIL -> PhoneMountingReason.CAMERA_QUALITY_FAILED
            EnvironmentEvidenceStatus.UNKNOWN -> PhoneMountingReason.CAMERA_QUALITY_UNKNOWN
        }
    }

    private fun correctionOrStop(
        faultAtElapsedRealtimeMs: Long,
        profile: ApprovedPhoneMountingProfile,
        previousState: PhoneMountingRuntimeState,
        reason: PhoneMountingReason,
        runtimeRetryRequested: Boolean,
        cameraOnlyFailure: Boolean,
    ): PhoneMountingAssessment {
        val retryAttempts = previousState.failedRuntimeRetryAttempts +
            if (
                !cameraOnlyFailure && runtimeRetryRequested &&
                previousState.correctionRequiredSinceElapsedRealtimeMs != null
            ) {
                1
            } else {
                0
            }
        if (
            !cameraOnlyFailure && (
                profile.maximumRuntimeRetryAttempts == 0 ||
                    retryAttempts >= profile.maximumRuntimeRetryAttempts
            )
        ) {
            return unusable(
                phase = PhoneMountingAssessmentPhase.ACTIVE,
                previousState = previousState.copy(
                    failedRuntimeRetryAttempts = retryAttempts,
                ),
                reason = PhoneMountingReason.RETRY_LIMIT_REACHED,
            )
        }
        val nextState = previousState.copy(
            correctionRequiredSinceElapsedRealtimeMs = maxOf(
                previousState.correctionRequiredSinceElapsedRealtimeMs ?: faultAtElapsedRealtimeMs,
                faultAtElapsedRealtimeMs,
            ),
            failedRuntimeRetryAttempts = retryAttempts,
            requiresExplicitCorrection = !cameraOnlyFailure,
        )
        return PhoneMountingAssessment(
            phase = PhoneMountingAssessmentPhase.ACTIVE,
            status = PhoneMountingStatus.CORRECTION_REQUIRED,
            reason = reason,
            profileId = profile.profileId,
            nextState = nextState,
            retryAllowed = true,
        )
    }

    private fun correctionAfterFaultOrStop(
        profile: ApprovedPhoneMountingProfile,
        previousState: PhoneMountingRuntimeState,
        reason: PhoneMountingReason,
        runtimeRetryRequested: Boolean,
    ): PhoneMountingAssessment {
        val retryAttempts = previousState.failedRuntimeRetryAttempts +
            if (runtimeRetryRequested && previousState.requiresExplicitCorrection) 1 else 0
        if (previousState.requiresExplicitCorrection && retryAttempts >= profile.maximumRuntimeRetryAttempts) {
            return unusable(
                phase = PhoneMountingAssessmentPhase.ACTIVE,
                previousState = previousState.copy(
                    failedRuntimeRetryAttempts = retryAttempts,
                ),
                reason = PhoneMountingReason.RETRY_LIMIT_REACHED,
            )
        }
        return PhoneMountingAssessment(
            phase = PhoneMountingAssessmentPhase.ACTIVE,
            status = PhoneMountingStatus.CORRECTION_REQUIRED,
            reason = reason,
            profileId = profile.profileId,
            nextState = previousState.copy(
                failedRuntimeRetryAttempts = retryAttempts,
            ),
            retryAllowed = true,
        )
    }

    private fun unusable(
        phase: PhoneMountingAssessmentPhase,
        previousState: PhoneMountingRuntimeState,
        reason: PhoneMountingReason,
    ) = PhoneMountingAssessment(
        phase = phase,
        status = PhoneMountingStatus.UNUSABLE,
        reason = reason,
        profileId = previousState.approvedProfile?.profileId,
        nextState = previousState.copy(
            requiresExplicitCorrection = true,
            safetyStopRequired =
                previousState.safetyStopRequired ||
                    phase == PhoneMountingAssessmentPhase.ACTIVE,
        ),
        retryAllowed = false,
    )

    private fun isFresh(
        observedAtElapsedRealtimeMs: Long,
        nowElapsedRealtimeMs: Long,
        maximumAgeMs: Long,
    ): Boolean {
        if (observedAtElapsedRealtimeMs < 0L || nowElapsedRealtimeMs < 0L) return false
        val ageMs = nowElapsedRealtimeMs - observedAtElapsedRealtimeMs
        return ageMs in 0L..maximumAgeMs
    }
}
