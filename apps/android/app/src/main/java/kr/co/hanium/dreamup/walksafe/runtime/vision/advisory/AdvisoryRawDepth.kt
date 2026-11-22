package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import kr.co.hanium.dreamup.walksafe.depth.CameraImageTimestampEvidence
import kr.co.hanium.dreamup.walksafe.depth.DepthAgeBudget
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.sameCapture
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

internal data class AdvisoryDepthKey(val capture: AdvisoryCapture, val receipt: CameraImageTimestampEvidence)

/** The owner replaces slots under ownerLock. Never hold it while measuring depth. */
internal class AdvisoryRawDepthReader(
    private val slot: AdvisoryRawDepthSlot,
    private val key: AdvisoryDepthKey,
    private val ownerLock: Any,
    private val currentSlot: () -> AdvisoryRawDepthSlot?,
    private val sourceCurrent: () -> Boolean,
) {
    fun isSelected() = currentSlot() === slot && !slot.isRetired

    fun read(): AdvisoryRawDepth? {
        if (!isSelected() || !sourceCurrent()) return null
        return synchronized(ownerLock) { if (isSelected()) slot.read(key) else null }
    }

    /** Only the final, small result write can run under the selection fence. */
    fun publishIfCurrent(publish: () -> Unit): Boolean {
        if (!isSelected() || !sourceCurrent()) return false
        return synchronized(ownerLock) {
            if (!isSelected()) return@synchronized false
            publish()
            true
        }
    }
}

/** Attached to the existing admitted SAM capture. No new acquisition, copies of planes, or waiting. */
internal class AdvisoryRawDepthSlot(private val key: AdvisoryDepthKey, private val token: FastSamFrameToken) {
    @Volatile private var evidence: AdvisoryRawDepth? = null
    @Volatile var isRetired = false
        private set

    // Called under the reader's ownerLock, not during range computation.
    @Synchronized fun retire() { isRetired = true; evidence = null }

    fun matches(candidate: AdvisoryDepthKey, source: FastSamFrameToken) =
        key.capture == candidate.capture && key.receipt === candidate.receipt && sameCapture(token, source)

    @Synchronized fun complete(frozen: FrozenUnknownDepthCapture, resultToken: FastSamFrameToken, masks: List<InstanceMask>) = complete(frozen, resultToken, masks, null)

    @Synchronized fun complete(frozen: FrozenUnknownDepthCapture, resultToken: FastSamFrameToken,
        masks: List<InstanceMask>, cut: DistanceCut?) {
        val c = key.capture
        val s = frozen.snapshot
        if (isRetired || evidence != null || !sameCapture(token, resultToken) || !sameCapture(token, frozen.token) ||
            token.source != FastSamFrameToken.Source.LIVE_CAMERA || token.frameId != c.frameId ||
            token.cameraTimestampNs != c.frameId || token.cpuImageTimestampNs != key.receipt.cameraImageTimestampNs ||
            token.capturedElapsedNs / 1_000_000L != c.capturedAt || token.width != c.sensorWidth || token.height != c.sensorHeight ||
            frozen.imageQuarterTurns != c.owner.turns
        ) return
        val observed = cut?.takeIf { it.token === frozen.token && it.slot == null }
        if (!s.hasFreshMetricRawDepth) { observed?.recordSlot(End.RAW_NOT_FRESH); return }
        if (s.rawDepthTimestampNs != token.cameraTimestampNs) { observed?.recordSlot(End.AR_CLOCK); return }
        if (frozen.depth?.calibration?.intrinsics == null) { observed?.recordSlot(End.CALIBRATION); return }
        if (masks.size !in 1..100 ||
            token.width.toLong() * token.height > 2_100_000L ||
            masks.any { it.imageWidth() != token.width || it.imageHeight() != token.height || !it.score().isFinite() }
        ) { observed?.recordSlot(End.SLOT_GUARD); return }
        evidence = AdvisoryRawDepth(frozen, masks.toList()).also { it.diagnostic = observed }
        observed?.recordSlot(End.SLOT_READY)
    }

    fun read(candidate: AdvisoryDepthKey): AdvisoryRawDepth? = evidence.takeIf { !isRetired && matches(candidate, token) }
}

/** Approximate optical-center-to-surface range, for the ONNX helper label only. */
internal class AdvisorySurfaceRange internal constructor(val meters: Float) {
    companion object { const val MAX_AGE_MS = DepthAgeBudget.PROXIMITY_DISPLAY_MAX_AGE_MS }
}

internal class AdvisoryRawDepth internal constructor(
    private val frozen: FrozenUnknownDepthCapture, private val masks: List<InstanceMask>,
) {
    private val w = frozen.token.width
    private val h = frozen.token.height

    internal var diagnostic: DistanceCut? = null
    fun surfaceRange(box: AdvisoryBox, live: () -> Boolean): AdvisorySurfaceRange? {
        val cut = diagnostic?.takeIf { it.claimAdvisory() }
        if (cut == null) return measure(box, live, null)
        try { return measure(box, live, cut.advisory) } finally { cut.publishAdvisory() }
    }

    private fun measure(box: AdvisoryBox, live: () -> Boolean, counts: DistanceCut.Counts?): AdvisorySurfaceRange? {
        fun stop(reason: End): AdvisorySurfaceRange? { counts?.end = reason; return null }
        val q = frozen.imageQuarterTurns
        val rect = box.sensorRect(if (q % 2 == 0) w else h, if (q % 2 == 0) h else w, q)
        val l = rect.x.toDouble() * w; val t = rect.y.toDouble() * h
        val r = (rect.x.toDouble() + rect.width) * w; val b = (rect.y.toDouble() + rect.height) * h
        if (!listOf(l, t, r, b).all { it.isFinite() } || r <= l || b <= t) return stop(End.ROI)
        if (!live()) return stop(End.RETIRED)
        val x0 = ceil(l - .5).toInt().coerceIn(0, w); val x1 = ceil(r - .5).toInt().coerceIn(0, w)
        val y0 = ceil(t - .5).toInt().coerceIn(0, h); val y1 = ceil(b - .5).toInt().coerceIn(0, h)
        if (x0 >= x1 || y0 >= y1) return stop(End.ROI)

        // Assess actual foreground, not detector-box or SAM ROI overlap. Never choose between two
        // plausible masks by depth or combine their pixels. Smaller holes remain holes.
        var chosen: InstanceMask? = null
        for (mask in masks) {
            if (!live()) return stop(End.RETIRED)
            val left = maxOf(x0, mask.maskLeft()); val right = minOf(x1, mask.maskRightExclusive())
            val top = maxOf(y0, mask.maskTop()); val bottom = minOf(y1, mask.maskBottomExclusive())
            if (right <= left || bottom <= top || mask.area() <= 0) continue
            var count = 0
            var minX = right; var maxX = left; var minY = bottom; var maxY = top
            for (y in top until bottom) {
                if (!live()) return stop(End.RETIRED)
                for (x in left until right) if (mask.contains(x, y)) {
                    count++
                    minX = minOf(minX, x); maxX = maxOf(maxX, x)
                    minY = minOf(minY, y); maxY = maxOf(maxY, y)
                }
            }
            if (count < .75 * mask.area() || count < .12 * (x1 - x0) * (y1 - y0) ||
                maxX - minX + 1 < .5 * (x1 - x0) || maxY - minY + 1 < .5 * (y1 - y0)) continue
            if (chosen != null) return stop(End.MASK_AMBIGUOUS)
            chosen = mask
        }
        val mask = chosen ?: return stop(End.MASK_MISSING)
        val calibration = frozen.depth?.calibration ?: return stop(End.CALIBRATION)
        val intr = calibration.intrinsics ?: return stop(End.CALIBRATION)
        val map = inverse(calibration.imageToDepthUv() ?: return stop(End.CALIBRATION)) ?: return stop(End.CALIBRATION)
        val raw = frozen.snapshot.rawDepth ?: return stop(End.CALIBRATION)
        val conf = frozen.snapshot.rawConfidence ?: return stop(End.CALIBRATION)
        if (raw.width.toLong() * raw.height > 100_000L || intr.fx() <= 0 || intr.fy() <= 0 ||
            !listOf(intr.fx(), intr.fy(), intr.cx(), intr.cy()).all { it.isFinite() }) return stop(End.CALIBRATION)
        val alongX = r - l > b - t
        fun reliableDepth(x: Int, y: Int): Int? {
            if (x !in 0 until raw.width || y !in 0 until raw.height) return null
            val i = y * raw.width + x
            val mm = raw.millimeters[i]
            return mm.takeIf { it in 100..20_000 && (conf.values[i].toInt() and 255) >= 141 }
        }
        fun flankDepth(x: Int, y: Int, sign: Int): Int? {
            // Search only the local cross-section, allowing a cell straddling the silhouette.
            for (offset in 1..2) {
                val sx = if (alongX) x else x + sign * offset
                val sy = if (alongX) y + sign * offset else y
                val mm = reliableDepth(sx, sy) ?: continue
                val bounds = projectedCell(map, sx.toDouble()/raw.width, sy.toDouble()/raw.height,
                    (sx+1.0)/raw.width, (sy+1.0)/raw.height) ?: continue
                if (bounds.inImage(w, h) && bounds.allPixels { px, py -> !mask.contains(px, py) }) return mm
            }
            return null
        }
        var minAxis = Double.POSITIVE_INFINITY; var maxAxis = Double.NEGATIVE_INFINITY
        var minZ = Int.MAX_VALUE; var maxZ = Int.MIN_VALUE
        val used = HashSet<Int>()
        val ranges = ArrayList<Float>()
        var reliable = 0
        for (y in 0 until raw.height) {
            if (!live()) return stop(End.RETIRED)
            for (x in 0 until raw.width) {
                if ((x and 63) == 0 && !live()) return stop(End.RETIRED)
                val mm = reliableDepth(x, y) ?: continue
                if (counts != null) reliable++
                val u = x.toDouble() / raw.width; val v = y.toDouble() / raw.height
                val u1 = (x + 1.0) / raw.width; val v1 = (y + 1.0) / raw.height
                val center = map.project((u + u1) * .5, (v + v1) * .5) ?: continue
                if (!(center.x >= l && center.x < r && center.y >= t && center.y < b)) continue
                val ix = floor(center.x).toInt(); val iy = floor(center.y).toInt()
                if (!mask.contains(ix, iy) || !cellInsideMask(map, u, v, u1, v1, mask, l, t, r, b)) continue
                if (!used.add(iy * w + ix)) continue
                minZ = minOf(minZ, mm); maxZ = maxOf(maxZ, mm)
                if (maxZ - minZ > SURFACE_SPREAD_MM) return stop(End.CONFLICTING_SURFACE) // conflicting surfaces; do not pick the nearest
                // Mask containment alone does not separate a missed thin object from the wall
                // behind it. Require a depth break to a coherent, locally sampled surround.
                val nearSide = flankDepth(x, y, -1) ?: continue
                val farSide = flankDepth(x, y, 1) ?: continue
                if (abs(nearSide - farSide) > SURFACE_SPREAD_MM ||
                    minOf(nearSide, farSide) - mm <= SURFACE_SPREAD_MM) continue
                val axis = if (alongX) center.x else center.y
                minAxis = minOf(minAxis, axis); maxAxis = maxOf(maxAxis, axis)
                val px = (center.x - intr.cx()) / intr.fx(); val py = (center.y - intr.cy()) / intr.fy()
                val range = (mm / 1000.0 * sqrt(1 + px * px + py * py)).toFloat()
                if (!range.isFinite()) return stop(End.CALIBRATION)
                ranges.add(range)
            }
        }
        if (!live()) return stop(End.RETIRED)
        if (counts != null) { counts.reliable = reliable; counts.inside = used.size; counts.support = ranges.size }
        if (ranges.size < 3) return stop(End.TOO_FEW_SUPPORT)
        if (maxAxis - minAxis < .2 * maxOf(r - l, b - t)) return stop(End.AXIS_COVERAGE)
        ranges.sort()
        val middle = ranges.size / 2
        val median = if (ranges.size % 2 == 0) (ranges[middle - 1] + ranges[middle]) / 2f else ranges[middle]
        if (!live()) return stop(End.RETIRED)
        counts?.end = End.MEASURED
        return AdvisorySurfaceRange(median)
    }

    private fun cellInsideMask(map: Inverse, u: Double, v: Double, u1: Double, v1: Double,
        mask: InstanceMask, l: Double, t: Double, r: Double, b: Double): Boolean {
        val cell = projectedCell(map, u, v, u1, v1) ?: return false
        return cell.inImage(w, h) && cell.left >= l && cell.top >= t && cell.right <= r && cell.bottom <= b &&
            cell.allPixels { x, y -> mask.contains(x, y) }
    }

    private fun projectedCell(map: Inverse, u: Double, v: Double, u1: Double, v1: Double): Cell? {
        val a = map.project(u, v) ?: return null
        val c = map.project(u1, v) ?: return null
        val d = map.project(u, v1) ?: return null
        val e = map.project(u1, v1) ?: return null
        // A sign change would mean a projective pole crosses the cell.
        if (c.positive != a.positive || d.positive != a.positive || e.positive != a.positive) return null
        return Cell(minOf(a.x, c.x, d.x, e.x), minOf(a.y, c.y, d.y, e.y),
            maxOf(a.x, c.x, d.x, e.x), maxOf(a.y, c.y, d.y, e.y))
    }

    private data class Cell(val left: Double, val top: Double, val right: Double, val bottom: Double) {
        fun inImage(w: Int, h: Int) = left >= 0 && top >= 0 && right <= w && bottom <= h

        // Conservative bounding raster for both complete containment and complete exclusion.
        inline fun allPixels(accept: (Int, Int) -> Boolean): Boolean {
            val x0 = floor(left).toInt(); val x1 = ceil(right).toInt()
            val y0 = floor(top).toInt(); val y1 = ceil(bottom).toInt()
            if (x0 >= x1 || y0 >= y1 || (x1 - x0).toLong() * (y1 - y0) > 256) return false
            for (y in y0 until y1) for (x in x0 until x1) if (!accept(x, y)) return false
            return true
        }
    }

    private companion object { const val SURFACE_SPREAD_MM = 150 }

    private data class Pixel(val x: Double, val y: Double, val positive: Boolean)
    private class Inverse(private val a: DoubleArray) {
        fun project(u: Double, v: Double): Pixel? {
            val denom = a[6] * u + a[7] * v + a[8]
            if (!denom.isFinite() || denom == 0.0) return null
            val x = (a[0] * u + a[1] * v + a[2]) / denom
            val y = (a[3] * u + a[4] * v + a[5]) / denom
            return if (x.isFinite() && y.isFinite()) Pixel(x, y, denom > 0) else null
        }
    }

    private fun inverse(m: DoubleArray): Inverse? {
        val (a, b, c) = m
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        // The common determinant cancels in the homogeneous divide.
        val adj = doubleArrayOf(e*i-f*h, c*h-b*i, b*f-c*e, f*g-d*i, a*i-c*g, c*d-a*f, d*h-e*g, b*g-a*h, a*e-b*d)
        val determinant = a * adj[0] + b * adj[3] + c * adj[6]
        return if (determinant.isFinite() && abs(determinant) >= 1e-15) Inverse(adj) else null
    }
}
