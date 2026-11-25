package kr.co.hanium.dreamup.walksafe.depth

data class DepthFrameSnapshot(
    val frameTimestampNs: Long,
    val rawDepth: DepthImage16?,
    val rawConfidence: ConfidenceImage8?,
    val fullDepth: DepthImage16?,
    val rawDepthTimestampNs: Long? = null,
    val cameraPoseEvidence: CameraPoseEvidence? = null,
    val fullDepthTimestampNs: Long? = null,
    // Actual CPU Image timestamp, distinct from ARCore's frame/pose and camera metadata clocks.
    val cameraImageTimestampNs: Long? = null,
    // Actual confidence Image clock; null preserves legacy callers without claiming a verified pair.
    val rawConfidenceTimestampNs: Long? = null,
    // Optional same-Frame semantic observation; it supplies no metric/alignment qualification.
    val semanticFrame: SemanticFrameSnapshot? = null,
) {
    /** Metric Raw Depth requires a same-observation depth/confidence pair. */
    val hasMetricRawDepth: Boolean get() = rawConfidenceMatchesRawDepth
    /** Strict same-observation evidence, independent of raw-versus-CPU freshness/reprojection. */
    val rawConfidenceMatchesRawDepth: Boolean
        get() {
            val raw = rawDepth ?: return false
            val confidence = rawConfidence ?: return false
            return rawConfidenceObservationMatches(
                rawDepthTimestampNs, rawConfidenceTimestampNs,
                raw.width, raw.height, confidence.width, confidence.height,
            )
        }
    val hasFullDepth: Boolean get() = fullDepth != null
    val hasFreshFullDepth: Boolean
        get() = hasFullDepth && matchesCameraImageTimestamp(fullDepthTimestampNs)
    val rawDepthMatchesCameraImage: Boolean
        get() = rawDepth != null && matchesCameraImageTimestamp(rawDepthTimestampNs)
    val hasFreshMetricRawDepth: Boolean
        get() = hasMetricRawDepth && rawDepthMatchesCameraImage
    val rawDepthFreshnessQuality: Float
        get() = if (rawDepthMatchesCameraImage) 1f else REPROJECTED_RAW_DEPTH_QUALITY

    private fun matchesCameraImageTimestamp(imageTimestampNs: Long?): Boolean =
        frameTimestampNs > 0L && cameraImageTimestampNs != null && cameraImageTimestampNs > 0L &&
            imageTimestampNs == cameraImageTimestampNs

    /** Reprojected raw pixels still describe this camera frame; only qualification needs new data. */
    fun validMetricSampleCount(
        minimumRawConfidence: Double,
        minimumDistanceMeters: Double,
        maximumDistanceMeters: Double,
        requireFreshRaw: Boolean = false,
    ): Int {
        val rawCount = if (!requireFreshRaw || hasFreshMetricRawDepth) {
            countValidRawSamples(minimumRawConfidence, minimumDistanceMeters, maximumDistanceMeters)
        } else 0
        val fullCount = fullDepth?.takeIf { hasFreshFullDepth }?.let { full ->
            (0 until full.width * full.height).count {
                full.millimeters[it] / 1_000.0 in minimumDistanceMeters..maximumDistanceMeters
            }
        } ?: 0
        return maxOf(rawCount, fullCount)
    }

    internal fun hasValidRawMetricSample(
        minimumRawConfidence: Double,
        minimumDistanceMeters: Double,
        maximumDistanceMeters: Double,
    ): Boolean = countValidRawSamples(
        minimumRawConfidence, minimumDistanceMeters, maximumDistanceMeters, stopAfter = 1,
    ) > 0

    private fun countValidRawSamples(
        minimumRawConfidence: Double,
        minimumDistanceMeters: Double,
        maximumDistanceMeters: Double,
        stopAfter: Int = Int.MAX_VALUE,
    ): Int {
        val raw = rawDepth ?: return 0
        val confidence = rawConfidence ?: return 0
        if (!hasMetricRawDepth) return 0
        var count = 0
        for (index in 0 until raw.width * raw.height) {
            val confidenceValue = (confidence.values[index].toInt() and 0xff) / 255.0
            if (confidenceValue >= minimumRawConfidence &&
                raw.millimeters[index] / 1_000.0 in minimumDistanceMeters..maximumDistanceMeters) {
                count++
                if (count == stopAfter) break
            }
        }
        return count
    }
}

fun ArCoreDepthBundle.toSnapshotAndClose(): DepthFrameSnapshot {
    return use { bundle ->
        val matchingRawPair = bundle.hasRawDepth
        DepthFrameSnapshot(
            frameTimestampNs = bundle.frameTimestampNs,
            rawDepth = bundle.rawDepth?.takeIf { matchingRawPair }?.toDepthImage16Snapshot(),
            rawConfidence = bundle.rawConfidence?.takeIf { matchingRawPair }?.toConfidenceImage8Snapshot(),
            fullDepth = bundle.copyFullDepthSnapshot(),
            rawDepthTimestampNs = bundle.rawDepthTimestampNs,
            fullDepthTimestampNs = bundle.fullDepthTimestampNs,
            cameraImageTimestampNs = bundle.cameraImageTimestampNs,
            rawConfidenceTimestampNs = bundle.rawConfidenceTimestampNs ?: bundle.rawConfidence?.timestamp,
        )
    }
}

internal fun rawConfidenceObservationMatches(
    rawTimestampNs: Long?,
    confidenceTimestampNs: Long?,
    rawWidth: Int,
    rawHeight: Int,
    confidenceWidth: Int,
    confidenceHeight: Int,
): Boolean = rawTimestampNs != null && rawTimestampNs > 0L && confidenceTimestampNs == rawTimestampNs &&
    rawWidth > 0 && rawHeight > 0 && rawWidth == confidenceWidth && rawHeight == confidenceHeight

private const val REPROJECTED_RAW_DEPTH_QUALITY = 0.70f
