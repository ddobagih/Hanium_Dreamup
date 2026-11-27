package kr.co.hanium.dreamup.walksafe.report

import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.navigation.LocationTrustConfig
import kr.co.hanium.dreamup.walksafe.navigation.LocationTrustPolicy
import kr.co.hanium.dreamup.walksafe.navigation.TrustedLocation
import kr.co.hanium.dreamup.walksafe.navigation.AndroidTactileFrameComposition
import kr.co.hanium.dreamup.walksafe.navigation.TactileSnapshotFrameResult
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot
import kr.co.hanium.dreamup.walksafe.runtime.vision.frame.FrameRecognitionAdmission
import org.json.JSONObject

data class AndroidReportCandidateInput(
    val depth: TrackedObjectDepth,
    val location: TrustedLocation?,
    val modelKey: String?,
    val sourceModel: String?,
    val runtimeMode: String?,
    val modelConfigSha256: String?,
    val modelVersion: String?,
    val sourceCommit: String,
    val threshold: Float?,
    val capturedAtMs: Long,
    val requestElapsedRealtimeMs: Long,
    val trigger: String = "auto",
    val reporterUserId: String? = null,
    val traceId: String,
    val deviceGateAllowsReports: Boolean,
    val depthSampleCount: Int? = null,
    val depthValidSampleRatio: Float? = null,
    val detectionAgeMs: Long? = null,
    val coordinateGateStatus: String? = null,
    val heading: Float? = null,
    val apkSha256: String? = null,
    val fallbackUsed: Boolean? = null,
    val loadedModelKey: String? = null,
    val modelLoadReason: String? = null,
    val capturedAtElapsedRealtimeMs: Long? = null,
)

/** Non-image facts for a still; the photo itself owns the model key, location, actor and clocks. */
internal data class StationaryReportMetadata(
    val sourceModel: String,
    val threshold: Float,
    val sourceCommit: String,
    val deviceGateAllowsReports: Boolean,
    val modelConfigSha256: String? = null,
    val modelVersion: String? = null,
    val apkSha256: String? = null,
    val fallbackUsed: Boolean? = null,
    val loadedModelKey: String? = null,
    val modelLoadReason: String? = null,
)

data class AndroidReportCandidate(
    val metadata: JSONObject,
    val reason: String,
)

/**
 * Internal diagnostic reason for a refused candidate. [diagnosticCode] is a fixed token: it never
 * carries image bytes, coordinates or other input values, so it may be logged or shown in status.
 */
enum class AndroidReportCandidateRejection(val diagnosticCode: String) {
    COORDINATE_GATE_NOT_PASSED("coordinate_gate"),
    DEPTH_SOURCE_NOT_SENSOR("depth_source"),
    DEPTH_NOT_MEASURED("depth_not_measured"),
    DISTANCE_INVALID("distance_invalid"),
    DEPTH_EXPIRED("depth_expired"),
    NUMBER_INVALID("number_invalid"),
    BBOX_INVALID("bbox_invalid"),
    DEVICE_GATE_BLOCKED("device_gate"),
    CLASS_NOT_REPORTABLE("class_not_reportable"),
    TRIGGER_NOT_ALLOWED("trigger_not_allowed"),
    AUTOMATIC_TRACK_UNSTABLE("automatic_track_unstable"),
    AUTOMATIC_CONFIDENCE_LOW("automatic_confidence_low"),
    MODEL_NOT_ALLOWED("model_not_allowed"),
    DETECTION_AGE_INVALID("detection_age"),
    LOCATION_UNTRUSTED("location_untrusted"),
    THRESHOLD_MISSING("threshold_missing"),
    SOURCE_MODEL_MISSING("source_model_missing"),
    MODEL_CLASS_UNMAPPED("model_class_unmapped"),
    SOURCE_COMMIT_INVALID("source_commit_invalid"),
}

sealed interface AndroidReportCandidateResult {
    data class Ready(val candidate: AndroidReportCandidate) : AndroidReportCandidateResult

    data class Rejected(val reason: AndroidReportCandidateRejection) : AndroidReportCandidateResult
}

/**
 * Fail-closed client policy for damage-only report candidates. It requires a trusted location and
 * known deployed model provenance; the backend remains responsible for validating client metadata.
 */
class AndroidReportCandidatePolicy {
    fun prepare(input: AndroidReportCandidateInput): AndroidReportCandidate? =
        (evaluate(input) as? AndroidReportCandidateResult.Ready)?.candidate

    /** Same decision as [prepare], with the first failed check kept for diagnostics. */
    fun evaluate(input: AndroidReportCandidateInput): AndroidReportCandidateResult {
        fun rejected(reason: AndroidReportCandidateRejection) =
            AndroidReportCandidateResult.Rejected(reason)
        val depth = input.depth
        reportEvidenceRejectionOrNull(input, depth)?.let { return rejected(it) }
        if (!input.deviceGateAllowsReports) {
            return rejected(AndroidReportCandidateRejection.DEVICE_GATE_BLOCKED)
        }
        if (!isReportableDamageClass(depth.className)) {
            return rejected(AndroidReportCandidateRejection.CLASS_NOT_REPORTABLE)
        }
        if (input.trigger !in ALLOWED_TRIGGERS) {
            return rejected(AndroidReportCandidateRejection.TRIGGER_NOT_ALLOWED)
        }
        if (input.trigger == TRIGGER_AUTO && !isStableAutomaticDetection(depth)) {
            return rejected(AndroidReportCandidateRejection.AUTOMATIC_TRACK_UNSTABLE)
        }
        if (input.trigger == TRIGGER_AUTO && !isAutomaticConfidenceAllowed(depth.detectionConfidence)) {
            return rejected(AndroidReportCandidateRejection.AUTOMATIC_CONFIDENCE_LOW)
        }
        val modelKey = input.modelKey?.takeIf { it in ALLOWED_MODEL_KEYS }
            ?: return rejected(AndroidReportCandidateRejection.MODEL_NOT_ALLOWED)
        val detectionAgeMs = input.detectionAgeMs?.takeIf { it in 0L..REPORT_MAX_DETECTION_AGE_MS }
            ?: return rejected(AndroidReportCandidateRejection.DETECTION_AGE_INVALID)
        val captureElapsed = input.capturedAtElapsedRealtimeMs
            ?: return rejected(AndroidReportCandidateRejection.LOCATION_UNTRUSTED)
        if (captureElapsed < 0L || input.requestElapsedRealtimeMs < captureElapsed ||
            input.requestElapsedRealtimeMs - captureElapsed != detectionAgeMs ||
            input.requestElapsedRealtimeMs - captureElapsed > REPORT_MAX_DETECTION_AGE_MS ||
            input.location?.elapsedRealtimeMs?.let { it < 0L || it > captureElapsed } != false
        ) return rejected(AndroidReportCandidateRejection.LOCATION_UNTRUSTED)
        val location = freshReportLocation(input.location, input.requestElapsedRealtimeMs)
            ?: return rejected(AndroidReportCandidateRejection.LOCATION_UNTRUSTED)
        val threshold = input.threshold
            ?: return rejected(AndroidReportCandidateRejection.THRESHOLD_MISSING)
        val sourceModel = input.sourceModel?.takeIf { it.isNotBlank() }
            ?: return rejected(AndroidReportCandidateRejection.SOURCE_MODEL_MISSING)
        val modelClassId = REPORT_CLASS_IDS[modelKey]?.get(depth.className)
            ?: return rejected(AndroidReportCandidateRejection.MODEL_CLASS_UNMAPPED)
        if (!isValidSourceCommit(input.sourceCommit)) {
            return rejected(AndroidReportCandidateRejection.SOURCE_COMMIT_INVALID)
        }

        val metadata = captureMetadata(modelKey, sourceModel, modelClassId, depth.detectionConfidence, depth.bboxNorm,
            threshold, input.capturedAtMs, detectionAgeMs, location)
            .put("distance_m", depth.riskDistanceM?.toDouble())
            .put("distance_source", "sensor_depth")
            .put("distance_confidence", depth.confidence.finalScore.toDouble())
            .put("coordinate_gate_status", input.coordinateGateStatus)
            .put("depth_sample_count", input.depthSampleCount ?: depth.validSampleCount)
            .put("depth_valid_sample_ratio", input.depthValidSampleRatio ?: depth.validSampleRatio.toDouble())
            .put("heading", input.heading?.normalizedHeading()?.toDouble())
            .put("trigger", input.trigger)
            .put("auto_reported", input.trigger == "auto")
            .put("reporter_user_id", input.reporterUserId?.takeIf { it.isNotBlank() })
            .put("trace_id", input.traceId)
            .put("bbox_coordinate_space", "arcore_image_to_texture_normalized")
            .put("depth_coordinate_space", "arcore_depth_metric")
            .put("runtime_mode", input.runtimeMode ?: "android")
            .put("apk_sha256", input.apkSha256)
            .put("model_config_sha256", input.modelConfigSha256)
            .put("android_model_version", input.modelVersion)
            .put("source_commit", input.sourceCommit)
            .put("fallback_used", input.fallbackUsed == true)
            .put("loaded_model_key", input.loadedModelKey)
            .put("model_load_reason", input.modelLoadReason)
        return ready(metadata)
    }

    internal fun evaluateStationary(
        metadata: StationaryReportMetadata,
        still: StationaryReportCapture.Result.Ready,
        nowElapsedRealtimeMs: Long,
    ): AndroidReportCandidateResult {
        fun rejected(reason: AndroidReportCandidateRejection) = AndroidReportCandidateResult.Rejected(reason)
        if (!metadata.deviceGateAllowsReports) return rejected(AndroidReportCandidateRejection.DEVICE_GATE_BLOCKED)
        val detection = still.detection
        if (!hasValidReportBox(detection.bboxNorm)) return rejected(AndroidReportCandidateRejection.BBOX_INVALID)
        if (!detection.detectionConfidence.isReportUnitValue() || !metadata.threshold.isReportUnitValue()) {
            return rejected(AndroidReportCandidateRejection.NUMBER_INVALID)
        }
        val classes = REPORT_CLASS_IDS[still.modelKey] ?: return rejected(AndroidReportCandidateRejection.MODEL_NOT_ALLOWED)
        val classId = classes[detection.className]?.takeIf { it == detection.rawYoloClassId }
            ?: return rejected(AndroidReportCandidateRejection.MODEL_CLASS_UNMAPPED)
        val captureElapsed = still.facts.capturedAtElapsedRealtimeMs
        val ageMs = nowElapsedRealtimeMs - captureElapsed
        if (captureElapsed < 0L || nowElapsedRealtimeMs < captureElapsed || ageMs > REPORT_MAX_DETECTION_AGE_MS) {
            return rejected(AndroidReportCandidateRejection.DETECTION_AGE_INVALID)
        }
        val location = freshReportLocation(still.facts.trustedLocation, nowElapsedRealtimeMs)
            ?.takeIf { it.elapsedRealtimeMs in 0L..captureElapsed }
            ?: return rejected(AndroidReportCandidateRejection.LOCATION_UNTRUSTED)
        if (metadata.sourceModel.isBlank()) return rejected(AndroidReportCandidateRejection.SOURCE_MODEL_MISSING)
        if (!isValidSourceCommit(metadata.sourceCommit)) return rejected(AndroidReportCandidateRejection.SOURCE_COMMIT_INVALID)
        return ready(captureMetadata(still.modelKey, metadata.sourceModel, classId, detection.detectionConfidence,
            detection.bboxNorm, metadata.threshold, still.capturedAtMs, ageMs, location)
            .put("trigger", TRIGGER_ON_SCREEN)
            .put("auto_reported", false)
            .put("reporter_user_id", still.facts.reporterActorId)
            .put("trace_id", "still-${still.frameId}")
            .put("bbox_coordinate_space", "camera_image_normalized")
            .put("runtime_mode", "android")
            .put("apk_sha256", metadata.apkSha256)
            .put("model_config_sha256", metadata.modelConfigSha256)
            .put("android_model_version", metadata.modelVersion)
            .put("source_commit", metadata.sourceCommit)
            .put("fallback_used", metadata.fallbackUsed == true)
            .put("loaded_model_key", metadata.loadedModelKey)
            .put("model_load_reason", metadata.modelLoadReason))
    }

    private fun captureMetadata(
        modelKey: String, sourceModel: String, classId: Int, confidence: Float, box: RectNorm,
        threshold: Float, capturedAtMs: Long, ageMs: Long, location: TrustedLocation,
    ): JSONObject = JSONObject()
        .put("schema_version", "detect.v2")
        .put("source", "android")
        .put("model_key", modelKey)
        .put("source_model", sourceModel)
        .put("model_class_id", classId)
        .put("class_name", DAMAGED_TACTILE_BLOCK)
        .put("category", "tactile_damage")
        .put("confidence", confidence.toDouble())
        .put("bbox", box.toJson())
        .put("threshold_used", threshold.toDouble())
        .put("captured_at", capturedAtMs.timestampMsToIsoUtc())
        .put("detection_age_ms", ageMs)
        .put("gps", location.toGpsJson())
        .put("location_kind", LOCATION_KIND_CAPTURE_DEVICE)

    private fun ready(metadata: JSONObject) =
        AndroidReportCandidateResult.Ready(AndroidReportCandidate(metadata, reason = "damage_only_android_candidate"))

    private fun isValidSourceCommit(commit: String): Boolean =
        commit == "unverified" || SOURCE_COMMIT_PATTERN.matches(commit)

    private fun freshReportLocation(location: TrustedLocation?, nowElapsedRealtimeMs: Long): TrustedLocation? =
        LocationTrustPolicy.freshOrNull(location, nowElapsedRealtimeMs, REPORT_LOCATION_CONFIG)?.takeIf {
            it.latitude.isFinite() && it.latitude in -90.0..90.0 &&
                it.longitude.isFinite() && it.longitude in -180.0..180.0 &&
                it.accuracyM.isFinite() && it.accuracyM in 0f..REPORT_LOCATION_CONFIG.maxAccuracyM
        }

    private fun RectNorm.toJson(): JSONObject {
        return JSONObject()
            .put("x", x.toDouble())
            .put("y", y.toDouble())
            .put("width", width.toDouble())
            .put("height", height.toDouble())
    }

    private fun TrustedLocation.toGpsJson(): JSONObject {
        return JSONObject()
            .put("latitude", latitude)
            .put("longitude", longitude)
            .put("accuracy_m", accuracyM.toDouble())
    }

    private fun Long.timestampMsToIsoUtc(): String {
        return java.time.Instant.ofEpochMilli(this).toString()
    }

    private fun Float.normalizedHeading(): Float {
        val normalized = this % 360f
        return if (normalized < 0f) normalized + 360f else normalized
    }

    companion object {
        /** Frozen coordinate provenance only; authority, confidence and device gates remain separate. */
        internal fun frozenFrameCoordinateGateStatus(
            output: TrackedObjectDepth,
            capturedAtMs: Long,
            reportImage: ByteArray?,
            frozenReportCapture: Pair<DetectionSnapshot, TactileSnapshotFrameResult>?,
            currentGeometryVersion: () -> Long,
        ): String? {
            val snapshot = frozenReportCapture?.first
            val frame = frozenReportCapture?.second
            val evidence = frame?.matchedEvidence
            val key = evidence?.visualFrameKey
            val mapper = evidence?.depthMapper
            val geometryVersion by lazy(currentGeometryVersion)
            val sourceIndex = output.sourceDetectionIndex
            // This is the existing frozen frame's validation, never a confidence/device PASS.
            val coordinateGateStatus = if (
                snapshot != null && frame != null && evidence != null && key != null && mapper != null &&
                !snapshot.partial && frame.depthProcessingAttempted && evidence === snapshot.frameEvidence &&
                AndroidTactileFrameComposition.identity(snapshot.identity, evidence.tactileFrameIdentity())
                    .matchesCapture(evidence.tactileContext, requireDepthMapper = true) &&
                FrameRecognitionAdmission.matchesDepth(key.cameraTimestampNs, evidence.frameId, evidence.depthSnapshot) &&
                key.frameId == evidence.frameId && snapshot.capturedAtElapsedRealtimeMs == key.capturedAtElapsedRealtimeMs &&
                evidence.geometryVersion == key.geometryVersion && evidence.geometryVersion == geometryVersion &&
                mapper.imagePixelsToDepthUvMatrix(snapshot.imageWidth ?: 0, snapshot.imageHeight ?: 0) != null &&
                mapper.imageToDepth(output.centerNorm) != null &&
                output.frameId == evidence.frameId && output.timestampMs == evidence.frameTimestampMs &&
                frame.guidance.outputs.any { it === output } &&
                (sourceIndex == null || frame.depthDetections.getOrNull(sourceIndex)?.className == output.className) &&
                snapshot.reportImage != null && snapshot.reportImage === reportImage && snapshot.capturedAtMs == capturedAtMs &&
                ReportCoordinateEvidence.capture(snapshot, frame, output, geometryVersion)
                    ?.statusFor(output, reportImage, capturedAtMs, geometryVersion) == "pass"
            ) "pass" else null
            return coordinateGateStatus
        }

        const val DAMAGED_TACTILE_BLOCK = "damaged_tactile_block"

        /**
         * S15-14: `gps` is the phone's own position when the photo was taken, with its accuracy.
         * It is not the damaged facility's position; no facility position is estimated here
         * (no pose/metric-depth projection with uncertainty exists, and GPS travel direction is
         * never used as the camera's line of sight).
         */
        const val LOCATION_KIND_CAPTURE_DEVICE = "CAPTURE_DEVICE"
        const val TRIGGER_AUTO = "auto"
        const val TRIGGER_ON_SCREEN = "on_screen"
        const val TRIGGER_VOICE = "voice"
        const val AUTO_REPORT_MIN_TRACK_AGE_FRAMES = 3
        const val AUTO_REPORT_MIN_TRACK_STABLE_MS = 700L
        const val AUTO_REPORT_MIN_DETECTION_CONFIDENCE = 0.70f
        const val REPORT_MAX_DETECTION_AGE_MS = 1_200L
        val ALLOWED_TRIGGERS = setOf(TRIGGER_AUTO, TRIGGER_ON_SCREEN, TRIGGER_VOICE)
        // Keep the model-local class id while reporting a shared damage category to the backend.
        val REPORT_CLASS_IDS = mapOf(
            "custom_tactile" to mapOf(DAMAGED_TACTILE_BLOCK to 1),
            "unified_walksafe" to mapOf(DAMAGED_TACTILE_BLOCK to 8),
            "walkmate_21cls" to mapOf(
                "damaged_linear_tactile_paving" to 1,
                "damaged_dot_tactile_paving" to 3,
            ),
        )
        val ALLOWED_MODEL_KEYS = REPORT_CLASS_IDS.keys
        private val REPORTABLE_DAMAGE_CLASSES = REPORT_CLASS_IDS.values.flatMap { it.keys }.toSet()

        fun isReportableDamageClass(className: String): Boolean = className in REPORTABLE_DAMAGE_CLASSES

        fun isStableAutomaticDetection(depth: TrackedObjectDepth): Boolean {
            return depth.trackAgeFrames >= AUTO_REPORT_MIN_TRACK_AGE_FRAMES &&
                depth.trackStableMs >= AUTO_REPORT_MIN_TRACK_STABLE_MS
        }

        fun isAutomaticConfidenceAllowed(confidence: Float): Boolean {
            return confidence.isFinite() && confidence >= AUTO_REPORT_MIN_DETECTION_CONFIDENCE
        }

        private val REPORT_LOCATION_CONFIG = LocationTrustConfig(maxAccuracyM = 15f, maxAgeMs = 10_000L)
        private val SOURCE_COMMIT_PATTERN = Regex("[0-9a-f]{40}")
    }
}


/** Validate evidence before JSON construction can normalize or throw on malformed inputs. */
private fun reportEvidenceRejectionOrNull(
    input: AndroidReportCandidateInput,
    depth: TrackedObjectDepth,
): AndroidReportCandidateRejection? {
    if (input.coordinateGateStatus != "pass") {
        return AndroidReportCandidateRejection.COORDINATE_GATE_NOT_PASSED
    }
    // Android's existing sensor-depth providers only; do not admit inferred or new sources.
    if (depth.source != DepthSource.ARCORE_RAW_DEPTH && depth.source != DepthSource.ARCORE_FULL_DEPTH) {
        return AndroidReportCandidateRejection.DEPTH_SOURCE_NOT_SENSOR
    }
    if (depth.depthAvailability != DepthAvailability.MEASURED) {
        return AndroidReportCandidateRejection.DEPTH_NOT_MEASURED
    }
    val distance = depth.riskDistanceM
    if (distance == null || !distance.isFinite() || distance <= 0f) {
        return AndroidReportCandidateRejection.DISTANCE_INVALID
    }
    val validUntil = depth.sourceValidUntilElapsedRealtimeMs
    if (validUntil != null && input.requestElapsedRealtimeMs > validUntil) {
        return AndroidReportCandidateRejection.DEPTH_EXPIRED
    }
    return if (hasValidReportNumbers(input, depth)) {
        null
    } else if (!hasValidReportBox(depth.bboxNorm)) {
        AndroidReportCandidateRejection.BBOX_INVALID
    } else {
        AndroidReportCandidateRejection.NUMBER_INVALID
    }
}

private fun hasValidReportNumbers(input: AndroidReportCandidateInput, depth: TrackedObjectDepth): Boolean {
    val threshold = input.threshold ?: return false
    val confidence = depth.confidence
    if (!listOf(
            threshold,
            depth.detectionConfidence,
            confidence.sourceQuality,
            confidence.sampleQuality,
            confidence.depthQuality,
            confidence.detectionQuality,
            confidence.trackingQuality,
            confidence.motionQuality,
            confidence.freshnessQuality,
            confidence.corridorQuality,
            confidence.hardGate,
            confidence.finalScore,
        ).all { it.isFinite() && it in 0f..1f }
    ) return false
    if (input.heading?.isFinite() == false) return false
    val sampleCount = input.depthSampleCount ?: depth.validSampleCount
    val sampleRatio = input.depthValidSampleRatio ?: depth.validSampleRatio
    if (sampleCount < 0 || !sampleRatio.isFinite() || sampleRatio !in 0f..1f) return false
    return hasValidReportBox(depth.bboxNorm)
}

private fun Float.isReportUnitValue(): Boolean = isFinite() && this in 0f..1f

private fun hasValidReportBox(box: RectNorm): Boolean {
    return box.x.isFinite() && box.y.isFinite() && box.width.isFinite() && box.height.isFinite() &&
        box.x in 0f..1f && box.y in 0f..1f && box.width > 0f && box.height > 0f &&
        box.width.toDouble() <= 1.0 - box.x.toDouble() &&
        box.height.toDouble() <= 1.0 - box.y.toDouble()
}
