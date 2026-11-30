package kr.co.hanium.dreamup.walksafe

import java.util.Locale
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.inference.ObstacleLabels

/** Home presentation only: no predicted distance may look like a current measurement. */
internal object HomeCameraCaptions {
    const val DISTANCE_MAX_AGE_MS = 2_000L
    private const val SEPARATOR = " · "
    const val SAM_AREA = "FastSAM 영역"

    fun yolo(className: String, output: TrackedObjectDepth?, fullEstimateM: Float? = null): String {
        val measured = output.currentMeasurement()
        val name = ObstacleLabels.labelFor(className)
        val measuredDistance = measured?.riskDistanceM
        return if (measuredDistance != null) label(name, measuredDistance.toDouble(), measured.source == DepthSource.ARCORE_FULL_DEPTH)
            else label(name, fullEstimateM?.toDouble(), approximate = true)
    }

    fun fastSam(candidate: CameraUnknownObservation.DisplayCandidate): String {
        candidate.partialFullDistanceM?.let { return label(SAM_AREA, it, approximate = true, qualifier = "일부 영역 ") }
        val observed = candidate.observation
        val measured = candidate.output.currentMeasurement()?.takeUnless { it.depthReprojected == true }
        if (observed == null) {
            return label(SAM_AREA, measured?.riskDistanceM?.toDouble(), measured?.source == DepthSource.ARCORE_FULL_DEPTH)
        }
        val range = measured?.rayDistanceM?.toDouble()
        return if (measured != null && range != null) label(SAM_AREA, range, measured.source == DepthSource.ARCORE_FULL_DEPTH)
        else label(SAM_AREA, observed.takeIf { it.depth.newDepthInformation }?.let(CameraUnknownObservation::distanceM),
            observed.depth.source == "ARCORE_FULL_DEPTH")
    }

    fun withoutDistance(label: String): String = label.substringBefore(SEPARATOR)

    fun distanceText(label: String): String? = label.substringAfter(SEPARATOR, "").takeIf(String::isNotEmpty)

    fun withDistance(label: String, distance: String, previous: Boolean): String =
        withoutDistance(label) + SEPARATOR + (if (previous) "이전 $distance" else distance)

    private fun TrackedObjectDepth?.currentMeasurement(): TrackedObjectDepth? = this?.takeIf {
        it.prediction == null && it.depthAvailability == DepthAvailability.MEASURED &&
            (it.source == DepthSource.ARCORE_RAW_DEPTH || it.source == DepthSource.ARCORE_FULL_DEPTH) &&
            it.confidence.hardGate > 0f && it.confidence.freshnessQuality > 0f
    }

    private fun label(name: String, distance: Double?, approximate: Boolean, qualifier: String = ""): String {
        if (distance == null || !distance.isFinite() || distance <= 0.0) return name
        val format = if (approximate) "%s · ${qualifier}약 %.2fm (추정)" else "%s · %.2fm"
        return String.format(Locale.ROOT, format, name, distance)
    }
}
