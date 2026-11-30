package kr.co.hanium.dreamup.walksafe

import kr.co.hanium.dreamup.walksafe.depth.unknown.MaskDepthEstimator
import kr.co.hanium.dreamup.walksafe.depth.unknown.UnknownDepthObservation
import kr.co.hanium.dreamup.walksafe.depth.MessageLevel
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth

/** Keep whole-mask distance, a supported nearby surface and unmeasured geometry distinct. */
internal object CameraUnknownObservation {
    data class DisplayCandidate(
        val observation: UnknownDepthObservation?, val output: TrackedObjectDepth?,
        val partialFullDistanceM: Double? = null,
    ) {
        val feedbackId: String? get() = observation?.let(CameraUnknownObservation::feedbackId) ?: output?.trackId
        val distanceM: Double? get() = partialFullDistanceM ?: if (observation != null)
            CameraUnknownObservation.distanceM(observation) ?: output?.prediction?.distanceM?.toDouble()
            else output?.riskDistanceM?.toDouble()
        val bboxNorm: RectNorm get() = observation?.let { observation ->
            val mask = mask(observation)
            RectNorm(mask.left.toFloat() / mask.originalWidth, mask.top.toFloat() / mask.originalHeight,
                mask.width.toFloat() / mask.originalWidth, mask.height.toFloat() / mask.originalHeight)
        } ?: requireNotNull(output).bboxNorm
    }

    fun distanceM(observation: UnknownDepthObservation): Double? {
        if (observation.suppressionReason == "mask_outside_calibrated_depth_coverage") return null
        val nearby = observation.proximityDistanceM?.takeIf { it.isFinite() && it > 0f }
        if (nearby != null) return nearby.toDouble()
        return observation.depth.axialDepthM?.takeIf {
            observation.depth.status == MaskDepthEstimator.Status.KNOWN &&
                observation.depth.distanceScope == MaskDepthEstimator.Scope.ALL_COMPONENTS && it.isFinite() && it > 0.0
        }
    }

    private fun partialFullDistance(observation: UnknownDepthObservation): Double? {
        // Only add a display estimate where the forward candidate lacks a whole distance.
        if (observation.walkingSelection?.reason != "depth_unconfirmed" ||
            (observation.suppressionReason != null &&
                observation.suppressionReason != "mask_outside_calibrated_depth_coverage")) return null
        val depth = observation.depth
        if (depth.source != "ARCORE_FULL_DEPTH" || !depth.newDepthInformation ||
            depth.componentDepthConflict || depth.nearerLayers.isNotEmpty()) return null
        val distance = if (depth.status == MaskDepthEstimator.Status.KNOWN) {
            if (observation.suppressionReason == null || depth.components.sumOf { it.inlierPixels } < 16) return null
            depth.euclideanRangeM
        } else {
            val supported = depth.components.singleOrNull { it.status == MaskDepthEstimator.Status.KNOWN } ?: return null
            if (supported.inlierPixels < 16 || depth.support.knownComponentMaskFraction() < .55) return null
            supported.euclideanRangeM
        }
        return distance?.takeIf { it.isFinite() && it > 0.0 && it <= 3.0 }
    }

    fun mask(observation: UnknownDepthObservation) = observation.proximityMask ?: observation.mask
    /** Only this displayed region's output may annotate its distance and bounds. */
    fun feedbackId(observation: UnknownDepthObservation) = observation.proximityRegionId ?: observation.trackId

    /** Rank every visible region together before the diagnostic cap; feedback admission is unchanged. */
    fun selectForDisplay(observations: List<UnknownDepthObservation>, outputs: List<TrackedObjectDepth>,
                         admittedOutputs: List<TrackedObjectDepth>, limit: Int = 6,
                         homeCaptions: Boolean = false): List<DisplayCandidate> {
        if (limit <= 0) return emptyList()
        val outputsById = outputs.associateBy { it.trackId }
        val admittedById = admittedOutputs.associateBy { it.trackId }
        val displayed = observations.mapNotNull { observation ->
            val partial = if (homeCaptions) partialFullDistance(observation) else null
            if (homeCaptions && observation.walkingSelection?.show != true && partial == null) null
            else DisplayCandidate(observation, outputsById[feedbackId(observation)], partial)
        }
        val candidates = displayed + unrepresentedWarnings(
            if (homeCaptions) displayed.mapNotNull { it.observation } else observations, outputs,
        ).map { DisplayCandidate(null, it) }
        val ordered = candidates.sortedWith(compareByDescending<DisplayCandidate> {
            admittedById[it.feedbackId]?.userFacing?.messageLevel?.takeIf { level -> level in ALERT_LEVELS }?.ordinal ?: 0
        }.thenBy { admittedById[it.feedbackId]?.timeToCollisionMs?.takeIf { ttc -> ttc >= 0L } ?: Long.MAX_VALUE }
            .thenBy { it.distanceM == null }.thenBy { it.distanceM ?: Double.MAX_VALUE })
        val accepted = mutableListOf<DisplayCandidate>()
        for (candidate in ordered) {
            val observation = candidate.observation
            val duplicate = observation != null && accepted.any { earlier ->
                earlier.observation?.let { prior ->
                    mask(observation).iou(mask(prior)) >= 0.70f && candidate.distanceM?.let { distance ->
                        earlier.distanceM?.let { kotlin.math.abs(distance - it) <= 0.30 }
                    } == true
                } == true
            }
            // A hidden intermediate region cannot suppress another visible surface transitively.
            if (!duplicate) accepted += candidate
            if (accepted.size == limit) break
        }
        return accepted
    }

    fun unrepresentedWarnings(observations: List<UnknownDepthObservation>, outputs: List<TrackedObjectDepth>): List<TrackedObjectDepth> {
        val displayedIds = observations.mapNotNull(::feedbackId).toSet()
        return outputs.filter { output ->
            output.trackId !in displayedIds && output.walkingObstacleCandidate &&
                output.userFacing.messageLevel in ALERT_LEVELS &&
                output.riskDistanceM?.let { it.isFinite() && it > 0f } == true
        }
    }

    private val ALERT_LEVELS = setOf(MessageLevel.CAUTION, MessageLevel.WARNING, MessageLevel.STOP)
}

