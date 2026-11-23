package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import java.util.BitSet
import kotlin.math.floor
import kotlin.math.sqrt
import kr.co.hanium.dreamup.walksafe.depth.CameraImageTimestampEvidence
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.sameCapture
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation.InstanceMask
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot

internal data class SamBox(val l: Int, val t: Int, val r: Int, val b: Int)
internal fun rotateSamBox(b: SamBox, w: Int, h: Int, q: Int): SamBox = when (q) {
    0 -> b
    1 -> SamBox(h - b.b, b.l, h - b.t, b.r)
    2 -> SamBox(w - b.r, h - b.b, w - b.l, h - b.t)
    3 -> SamBox(b.t, w - b.r, b.b, w - b.l)
    else -> error("invalid quarter turn")
}

internal data class SamSurfacePoint(val x: Float, val y: Float, val z: Float) {
    val range get() = sqrt(x*x + y*y + z*z)
    fun close(other: SamSurfacePoint): Boolean {
        val dx = other.x - x; val dy = other.y - y; val dz = other.z - z
        return dx*dx + dy*dy + dz*dz <= .12f * .12f
    }
}

/** Donor display criterion: nearest clique of three, not a chain or an object distance. */
internal fun samSurfaceRange(points: List<SamSurfacePoint>, live: () -> Boolean): Float? {
    val sorted = points.distinct().map { it to it.range }.filter { it.second in .1f..20f }.sortedBy { it.second }
    for (i in sorted.indices) {
        if (!live()) return null
        val (a, range) = sorted[i]
        val neighbors = ArrayList<SamSurfacePoint>()
        for (j in i + 1 until sorted.size) {
            if ((j and 31) == 0 && !live()) return null
            val (b, r) = sorted[j]
            if (r - range > .08f) break
            if (!a.close(b)) continue
            if (neighbors.any { it.close(b) }) return range
            neighbors.add(b)
        }
    }
    return null
}

/** Two independent completions, with an exact provider receipt (not latest YOLO). */
internal class GroupedSamJoin(
    private val receipt: CameraImageTimestampEvidence,
    val token: FastSamFrameToken,
    val turns: Int,
    val geometry: Long,
) {
    private var boxes: List<EvidenceSamFusion.Known>? = null
    private var sam: Pair<FrozenUnknownDepthCapture, List<InstanceMask>>? = null
    private var closed = false

    @Synchronized fun recordNamed(input: CameraImageTimestampEvidence?, snapshot: DetectionSnapshot,
        result: AndroidDetectionResult): GroupedSamInput? {
        val evidence = snapshot.frameEvidence ?: return null
        if (closed || boxes != null || input !== receipt || receipt.cameraImageTimestampNs != token.cpuImageTimestampNs ||
            !result.inferenceCompleted || result.partial || snapshot.partial || snapshot.detections != result.detections ||
            snapshot.captureFrameId != token.frameId || snapshot.frameTimestampMs != token.cameraTimestampNs / 1_000_000L ||
            snapshot.capturedAtElapsedRealtimeMs != token.capturedElapsedNs / 1_000_000L ||
            snapshot.imageWidth != token.width || snapshot.imageHeight != token.height ||
            evidence.frameId != token.frameId || evidence.depthSnapshot.frameTimestampNs != token.cameraTimestampNs ||
            evidence.depthSnapshot.cameraImageTimestampNs != token.cpuImageTimestampNs ||
            evidence.imageQuarterTurns != turns || evidence.geometryVersion != geometry || result.detections.size > 300
        ) return null
        boxes = result.detections.map { det ->
            val b = det.bboxNorm
            val l = b.x.toDouble() * token.width; val r = (b.x + b.width).toDouble() * token.width
            val t = b.y.toDouble() * token.height; val bottom = (b.y + b.height).toDouble() * token.height
            if (!listOf(l, r, t, bottom).all { it.isFinite() } || r <= l || bottom <= t) return null
            val w = token.width.toDouble(); val h = token.height.toDouble()
            when (turns) {
                0 -> EvidenceSamFusion.Known(l, t, r, bottom)
                1 -> EvidenceSamFusion.Known(h-bottom, l, h-t, r)
                2 -> EvidenceSamFusion.Known(w-r, h-bottom, w-l, h-t)
                3 -> EvidenceSamFusion.Known(t, w-r, bottom, w-l)
                else -> return null
            }
        }
        return claim()
    }

    @Synchronized fun recordMasks(capture: FrozenUnknownDepthCapture, resultToken: FastSamFrameToken,
        masks: List<InstanceMask>): GroupedSamInput? = recordMasks(capture, resultToken, masks, null)

    private var diagnostic: DistanceCut? = null
    @Synchronized fun recordMasks(capture: FrozenUnknownDepthCapture, resultToken: FastSamFrameToken,
        masks: List<InstanceMask>, cut: DistanceCut?): GroupedSamInput? {
        if (closed || sam != null || capture.imageQuarterTurns != turns || !sameCapture(token, capture.token) ||
            !sameCapture(token, resultToken) || masks.size > 100 ||
            masks.any { it.imageWidth() != token.width || it.imageHeight() != token.height || !it.score().isFinite() }
        ) return null
        diagnostic = cut?.takeIf { it.token === capture.token }
        sam = capture to masks.toList()
        return claim()
    }

    @Synchronized fun retire() { closed = true; boxes = null; sam = null; diagnostic = null }
    private fun claim(): GroupedSamInput? {
        val named = boxes ?: return null
        val (frozen, masks) = sam ?: return null
        val cut = diagnostic
        retire()
        return GroupedSamInput(frozen, masks, named).also { it.diagnostic = cut }
    }
}

internal data class GroupedSamInput(val frozen: FrozenUnknownDepthCapture, val masks: List<InstanceMask>,
    val named: List<EvidenceSamFusion.Known>) {
    internal var diagnostic: DistanceCut? = null
}
internal data class GroupedSamRow(val box: SamBox, val members: List<Int>, val namedLinks: List<Int>, val surfaceRangeM: Float?)
internal data class GroupedSamSource(val frameId: Long, val capturedAtMs: Long,
    val width: Int, val height: Int, val turns: Int)
internal data class GroupedSamDisplay(val count: Int, val rows: List<GroupedSamRow>,
    val source: GroupedSamSource? = null)

internal object GroupedSamAdapter {
    fun display(input: GroupedSamInput, live: () -> Boolean): GroupedSamDisplay? {
        val cut = input.diagnostic
        if (cut == null) return compute(input, live)
        try { return compute(input, live) } finally { cut.publishGrouped() }
    }

    private fun compute(input: GroupedSamInput, live: () -> Boolean): GroupedSamDisplay? {
        val token = input.frozen.token
        val w = token.width; val h = token.height; val q = input.frozen.imageQuarterTurns
        // Do not reinterpret a truncated mask set as the full capture. This optional workload
        // can be skipped outright; it must not increase the production SAM admission budget.
        if (!live() || w.toLong() * h > 2_100_000L || input.masks.sumOf { it.area().toLong() } > 3_000_000L) return null
        val uw = if (q % 2 == 0) w else h
        val uh = if (q % 2 == 0) h else w
        var runCount = 0
        val masks = input.masks.map { mask ->
            if (!live()) return null
            val bits = BitSet(uw * uh)
            mask.forEachPixel { x, y -> bits.set(uprightIndex(x, y, w, h, q, uw)) }
            val runs = ArrayList<EvidenceSamFusion.Run>()
            var i = bits.nextSetBit(0)
            while (i >= 0) {
                if (++runCount > 24_000 || ((runCount and 127) == 0 && !live())) return null
                val row = i / uw
                val end = minOf(bits.nextClearBit(i), (row + 1) * uw)
                runs.add(EvidenceSamFusion.Run(row, i % uw, end - row * uw))
                i = bits.nextSetBit(end)
            }
            EvidenceSamFusion.Mask(uw, uh, mask.score().toDouble(), runs)
        }
        if (!live()) return null
        val groups = EvidenceSamFusion.select(uw, uh, masks, input.named)
        if (!live()) return null
        val counts = input.diagnostic?.takeIf { it.token === token && it.grouped.end == null }?.grouped
        val points = capturedRawPoints(input.frozen, live, counts)
        val rows = groups.take(3).mapIndexed { index, g ->
            if (!live()) { if (counts?.end == null) counts?.end = End.RETIRED; return null }
            val b = g.box()
            val inside = points.filter { p ->
                val i = uprightIndex(p.x, p.y, w, h, q, uw)
                i % uw in b.l() until b.r() && i / uw in b.t() until b.b() &&
                    g.members().any { input.masks[it].contains(p.x, p.y) }
            }
            val range = samSurfaceRange(inside.map { it.point }, if (counts == null) live else ({
                live().also { if (!it && counts.rowEnd[index] == null) counts.rowEnd[index] = End.RETIRED }
            }))
            if (counts != null && counts.reliable >= 0) {
                counts.rows[index] = inside.size
                if (counts.rowEnd[index] == null) counts.rowEnd[index] = if (range == null) End.NO_CLIQUE else End.MEASURED
            }
            GroupedSamRow(SamBox(b.l(), b.t(), b.r(), b.b()), g.members(), g.matchedYolo(), range)
        }
        return GroupedSamDisplay(groups.size, rows, GroupedSamSource(token.frameId,
            token.capturedElapsedNs / 1_000_000L, w, h, q)).takeIf { live() }.also {
            if (counts != null && counts.end == null) counts.end = if (it == null) End.RETIRED else End.SCAN_COMPLETE
        }
    }

    private fun uprightIndex(x: Int, y: Int, w: Int, h: Int, q: Int, uw: Int) = when (q) {
        0 -> y * uw + x
        1 -> x * uw + h - 1 - y
        2 -> (h - 1 - y) * uw + w - 1 - x
        else -> (w - 1 - x) * uw + y
    }

    private data class Pixel(val x: Int, val y: Int, val point: SamSurfacePoint)
    private fun capturedRawPoints(c: FrozenUnknownDepthCapture, live: () -> Boolean, counts: DistanceCut.Counts?): List<Pixel> {
        fun stop(reason: End): List<Pixel> { counts?.end = reason; return emptyList() }
        val snapshot = c.snapshot
        // No reprojected, full-estimated, prior-frame or clock-tolerant fallback in E7.
        if (!snapshot.hasFreshMetricRawDepth) return stop(End.RAW_NOT_FRESH)
        val raw = snapshot.rawDepth ?: return stop(End.CALIBRATION)
        val confidence = snapshot.rawConfidence ?: return stop(End.CALIBRATION)
        val calibration = c.depth?.calibration ?: return stop(End.CALIBRATION)
        val intr = calibration.intrinsics ?: return stop(End.CALIBRATION)
        if (!(intr.fx() > 0 && intr.fy() > 0 && listOf(intr.fx(), intr.fy(), intr.cx(), intr.cy()).all { it.isFinite() }) || raw.width.toLong() * raw.height > 24_000L) return stop(End.CALIBRATION)
        val m = calibration.imageToDepthUv() ?: return stop(End.CALIBRATION)
        val a = m[0]; val b = m[1]; val d = m[2]
        val e = m[3]; val f = m[4]; val k = m[5]
        val g = m[6]; val h = m[7]; val j = m[8]
        // The common determinant cancels in the homogeneous divide.
        val inverse = doubleArrayOf(f*j-k*h, d*h-b*j, b*k-d*f, k*g-e*j, a*j-d*g, d*e-a*k, e*h-f*g, b*g-a*h, a*f-b*e)
        val det = a*inverse[0] + b*inverse[3] + d*inverse[6]
        if (!det.isFinite() || kotlin.math.abs(det) < 1e-15) return stop(End.CALIBRATION)
        val points = ArrayList<Pixel>()
        val used = HashSet<Int>()
        var reliable = 0
        for (y in 0 until raw.height) {
            if (!live()) return stop(End.RETIRED)
            for (x in 0 until raw.width) {
                val idx = y * raw.width + x
                if ((confidence.values[idx].toInt() and 255) < 141) continue
                val z = raw.millimeters[idx] / 1000f
                if (z !in .1f..20f) continue
                if (counts != null) reliable++
                val u = (x+.5)/raw.width; val v = (y+.5)/raw.height
                val denom = inverse[6]*u + inverse[7]*v + inverse[8]
                val px = (inverse[0]*u + inverse[1]*v + inverse[2])/denom
                val py = (inverse[3]*u + inverse[4]*v + inverse[5])/denom
                if (!(px >= 0 && px < c.token.width && py >= 0 && py < c.token.height)) continue
                val ix = floor(px).toInt(); val iy = floor(py).toInt()
                if (!used.add(iy * c.token.width + ix)) continue
                points.add(Pixel(ix, iy, SamSurfacePoint(((px-intr.cx())*z/intr.fx()).toFloat(),
                    ((py-intr.cy())*z/intr.fy()).toFloat(), z)))
            }
        }
        if (counts != null) { counts.reliable = reliable; counts.projected = points.size }
        return points
    }
}
