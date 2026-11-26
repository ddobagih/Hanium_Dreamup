package kr.co.hanium.dreamup.walksafe

import java.util.Locale
import kr.co.hanium.dreamup.walksafe.depth.DepthAvailability
import kr.co.hanium.dreamup.walksafe.depth.DepthFrameSnapshot
import kr.co.hanium.dreamup.walksafe.depth.DepthSource
import kr.co.hanium.dreamup.walksafe.depth.TrackedObjectDepth
import kr.co.hanium.dreamup.walksafe.device.RuntimeMetricPreflightPolicy
import kr.co.hanium.dreamup.walksafe.inference.ObstacleLabels

/** Home presentation only: no predicted distance may look like a current measurement. */
internal object HomeCameraCaptions {
    private const val SEPARATOR = " · "
    private const val TITLE = "카메라 테스트"
    const val SAM_AREA = "FastSAM 영역"

    fun yolo(className: String, output: TrackedObjectDepth?): String {
        val measured = output.currentMeasurement()
        return label(ObstacleLabels.labelFor(className), measured?.riskDistanceM?.toDouble(),
            measured?.source == DepthSource.ARCORE_FULL_DEPTH)
    }

    fun fastSam(candidate: CameraUnknownObservation.DisplayCandidate): String {
        val observed = candidate.observation
        val measured = candidate.output.currentMeasurement()
        if (observed == null) {
            return label(SAM_AREA, measured?.riskDistanceM?.toDouble(), measured?.source == DepthSource.ARCORE_FULL_DEPTH)
        }
        val range = measured?.rayDistanceM?.toDouble()
        return if (measured != null && range != null) label(SAM_AREA, range, measured.source == DepthSource.ARCORE_FULL_DEPTH)
        else label(SAM_AREA, CameraUnknownObservation.distanceM(observed), observed.depth.source == "ARCORE_FULL_DEPTH")
    }

    fun withoutDistance(label: String): String = label.substringBefore(SEPARATOR)

    fun status(tracking: Boolean, snapshot: DepthFrameSnapshot): String {
        if (!tracking) return "$TITLE\n거리 데이터 없음"
        val raw = snapshot.hasFreshMetricRawDepth && snapshot.hasValidRawMetricSample(
            RuntimeMetricPreflightPolicy.RUNTIME_METRIC_MIN_RAW_CONFIDENCE,
            RuntimeMetricPreflightPolicy.MIN_VALID_DISTANCE_METERS,
            RuntimeMetricPreflightPolicy.MAX_VALID_DISTANCE_METERS,
        )
        if (raw) return TITLE
        val full = snapshot.fullDepth
        if (snapshot.hasFreshFullDepth && full != null) {
            for (index in 0 until full.width * full.height) {
                if (full.millimeters[index] in MIN_DISTANCE_MM..MAX_DISTANCE_MM) return TITLE
            }
        }
        return "$TITLE\n거리 데이터 없음"
    }

    private fun TrackedObjectDepth?.currentMeasurement(): TrackedObjectDepth? = this?.takeIf {
        it.prediction == null && it.depthAvailability == DepthAvailability.MEASURED &&
            (it.source == DepthSource.ARCORE_RAW_DEPTH || it.source == DepthSource.ARCORE_FULL_DEPTH) &&
            it.confidence.hardGate > 0f && it.confidence.freshnessQuality > 0f
    }

    private fun label(name: String, distance: Double?, approximate: Boolean): String {
        if (distance == null || !distance.isFinite() || distance <= 0.0) return name
        val format = if (approximate) "%s · 약 %.2fm (추정)" else "%s · %.2fm"
        return String.format(Locale.ROOT, format, name, distance)
    }

    private val MIN_DISTANCE_MM = (RuntimeMetricPreflightPolicy.MIN_VALID_DISTANCE_METERS * 1_000).toInt()
    private val MAX_DISTANCE_MM = (RuntimeMetricPreflightPolicy.MAX_VALID_DISTANCE_METERS * 1_000).toInt()
}
