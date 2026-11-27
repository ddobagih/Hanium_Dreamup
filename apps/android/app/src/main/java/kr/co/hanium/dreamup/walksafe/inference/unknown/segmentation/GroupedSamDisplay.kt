package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation

import java.util.BitSet
import kotlin.math.abs
import kotlin.math.sqrt
import kr.co.hanium.dreamup.walksafe.depth.CameraImageTimestampEvidence
import kr.co.hanium.dreamup.walksafe.depth.RectNorm
import kr.co.hanium.dreamup.walksafe.depth.unknown.FrozenUnknownDepthCapture
import kr.co.hanium.dreamup.walksafe.depth.unknown.sameCapture
import kr.co.hanium.dreamup.walksafe.inference.AndroidDetectionResult
import kr.co.hanium.dreamup.walksafe.inference.unknown.FastSamFrameToken
import kr.co.hanium.dreamup.walksafe.runtime.DetectionSnapshot

/** Optional exact-frame YOLO context. Never fill a missing match from the latest detector result. */
internal class GroupedSamJoin(
    private val receipt: CameraImageTimestampEvidence?,
    val token: FastSamFrameToken,
    private val turns: Int,
    private val geometry: Long,
) {
    private var named: List<GroupedSamKnown>? = null
    private var closed = false

    @Synchronized fun recordNamed(input: CameraImageTimestampEvidence?, snapshot: DetectionSnapshot,
        result: AndroidDetectionResult) {
        val evidence = snapshot.frameEvidence ?: return
        if (closed || named != null || receipt == null || input !== receipt ||
            receipt.cameraImageTimestampNs != token.cpuImageTimestampNs ||
            !result.inferenceCompleted || result.partial || snapshot.partial || snapshot.detections != result.detections ||
            snapshot.captureFrameId != token.frameId || snapshot.frameTimestampMs != token.cameraTimestampNs / 1_000_000L ||
            snapshot.capturedAtElapsedRealtimeMs != token.capturedElapsedNs / 1_000_000L ||
            snapshot.imageWidth != token.width || snapshot.imageHeight != token.height ||
            evidence.frameId != token.frameId || evidence.depthSnapshot.frameTimestampNs != token.cameraTimestampNs ||
            evidence.depthSnapshot.cameraImageTimestampNs != token.cpuImageTimestampNs ||
            evidence.imageQuarterTurns != turns || evidence.geometryVersion != geometry || result.detections.size > 300
        ) return
        val w = token.width.toDouble()
        val h = token.height.toDouble()
        named = result.detections.map { det ->
            val box = det.bboxNorm
            val l = box.x * w; val r = (box.x + box.width) * w
            val t = box.y * h; val b = (box.y + box.height) * h
            if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite() || r <= l || b <= t) return
            when (turns) {
                0 -> GroupedSamKnown(l, t, r, b)
                1 -> GroupedSamKnown(h - b, l, h - t, r)
                2 -> GroupedSamKnown(w - r, h - b, w - l, h - t)
                3 -> GroupedSamKnown(t, w - r, b, w - l)
                else -> return
            }
        }
    }

    /** The checked scheduler may run only SAM on this capture. Publish that evidence without waiting. */
    @Synchronized fun takeMasks(capture: FrozenUnknownDepthCapture, resultToken: FastSamFrameToken,
        masks: List<InstanceMask>): GroupedSamInput? {
        if (closed || capture.imageQuarterTurns != turns || !sameCapture(token, capture.token) ||
            !sameCapture(token, resultToken)) return null
        val boxes = named.orEmpty()
        retire()
        return GroupedSamInput(capture, masks, boxes)
    }

    @Synchronized fun retire() { closed = true; named = null }
}

internal data class GroupedSamKnown(val left: Double, val top: Double, val right: Double, val bottom: Double)

internal class GroupedSamInput internal constructor(
    val capture: FrozenUnknownDepthCapture,
    val masks: List<InstanceMask>,
    internal val named: List<GroupedSamKnown>,
)

internal data class GroupedSamRow(val sensorBox: RectNorm, val memberCount: Int, val overlapsNamed: Boolean,
    val surfaceRangeM: Float?)

internal data class GroupedSamDisplay(val frameId: Long, val capturedAtMs: Long, val count: Int,
    val rows: List<GroupedSamRow>)

/** Renderable capture geometry and display-only distances; nothing is returned to warning or tracking. */
internal object GroupedSamAdapter {
    fun display(input: GroupedSamInput, live: () -> Boolean): GroupedSamDisplay? {
        val capture = input.capture
        val token = capture.token
        val w = token.width
        val h = token.height
        val q = capture.imageQuarterTurns
        if (!live() || w.toLong() * h > 2_100_000L || input.masks.size > 100 ||
            input.masks.any { it.imageWidth() != w || it.imageHeight() != h || !it.score().isFinite() } ||
            input.masks.sumOf { it.area().toLong() } > 3_000_000L) return null
        val uw = if (q % 2 == 0) w else h
        val uh = if (q % 2 == 0) h else w
        var runCount = 0
        val masks = input.masks.map { mask ->
            if (!live()) return null
            val bits = BitSet(uw * uh)
            mask.forEachPixel { x, y -> bits.set(uprightIndex(x, y, w, h, q, uw)) }
            val runs = ArrayList<EvidenceSamFusion.Run>()
            var left = uw
            var right = 0
            var i = bits.nextSetBit(0)
            while (i >= 0) {
                if (++runCount > 24_000 || ((runCount and 127) == 0 && !live())) return null
                val row = i / uw
                val end = minOf(bits.nextClearBit(i), (row + 1) * uw)
                val l = i % uw; val r = end - row * uw
                left = minOf(left, l)
                right = maxOf(right, r)
                runs.add(EvidenceSamFusion.Run(row, l, r))
                i = bits.nextSetBit(end)
            }
            val bounds = if (runs.isEmpty()) EvidenceSamFusion.Box(0, 0, 0, 0)
                else EvidenceSamFusion.Box(left, runs.first().y(), right, runs.last().y() + 1)
            EvidenceSamFusion.Mask(uw, uh, mask, bounds, bits, runs)
        }
        if (!live()) return null
        val groups = EvidenceSamFusion.select(uw, uh, masks, input.named)
        if (!live()) return null
        val points = if (groups.isEmpty()) emptyList() else capturedRawPoints(capture, live)
        val rows = groups.take(3).map { group ->
            if (!live()) return null
            val box = rotate(group.box(), uw, uh, (4 - q) % 4)
            val inside = points.filter { p ->
                p.x in box.l() until box.r() && p.y in box.t() until box.b() &&
                    group.members().any { input.masks[it].contains(p.x, p.y) }
            }
            GroupedSamRow(RectNorm(box.l().toFloat() / w, box.t().toFloat() / h,
                (box.r() - box.l()).toFloat() / w, (box.b() - box.t()).toFloat() / h),
                group.members().size, group.matchedYolo().isNotEmpty(), surfaceRange(inside, live))
        }
        return GroupedSamDisplay(token.frameId, token.capturedElapsedNs / 1_000_000L, groups.size, rows).takeIf { live() }
    }

    private fun rotate(b: EvidenceSamFusion.Box, w: Int, h: Int, q: Int): EvidenceSamFusion.Box = when (q) {
        0 -> b
        1 -> EvidenceSamFusion.Box(h - b.b(), b.l(), h - b.t(), b.r())
        2 -> EvidenceSamFusion.Box(w - b.r(), h - b.b(), w - b.l(), h - b.t())
        else -> EvidenceSamFusion.Box(b.t(), w - b.r(), b.b(), w - b.l())
    }

    private fun uprightIndex(x: Int, y: Int, w: Int, h: Int, q: Int, uw: Int) = when (q) {
        0 -> y * uw + x
        1 -> x * uw + h - 1 - y
        2 -> (h - 1 - y) * uw + w - 1 - x
        else -> (w - 1 - x) * uw + y
    }

    private data class Pixel(val x: Int, val y: Int, val cx: Float, val cy: Float, val z: Float) {
        val range = sqrt(cx * cx + cy * cy + z * z)
        fun close(other: Pixel): Boolean {
            val dx = other.cx - cx; val dy = other.cy - cy; val dz = other.z - z
            return dx * dx + dy * dy + dz * dz <= .12f * .12f
        }
    }

    /** Nearest three mutually consistent raw points, not a chain or an object distance. */
    private fun surfaceRange(points: List<Pixel>, live: () -> Boolean): Float? {
        val sorted = points.filter { it.range in .1f..20f }.sortedBy { it.range }
        val neighbors = ArrayList<Pixel>()
        for (i in sorted.indices) {
            if (!live()) return null
            neighbors.clear()
            val a = sorted[i]
            for (j in i + 1 until sorted.size) {
                if ((j and 31) == 0 && !live()) return null
                val b = sorted[j]
                if (b.range - a.range > .08f) break
                if (!a.close(b)) continue
                if (neighbors.any { it.close(b) }) return a.range
                neighbors.add(b)
            }
        }
        return null
    }

    private fun capturedRawPoints(capture: FrozenUnknownDepthCapture, live: () -> Boolean): List<Pixel> {
        val snapshot = capture.snapshot
        if (!snapshot.hasFreshMetricRawDepth) return emptyList()
        val raw = snapshot.rawDepth ?: return emptyList()
        val confidence = snapshot.rawConfidence ?: return emptyList()
        val calibration = capture.depth?.calibration ?: return emptyList()
        val intr = calibration.intrinsics ?: return emptyList()
        if (!(intr.fx() > 0 && intr.fy() > 0 && intr.fx().isFinite() && intr.fy().isFinite() &&
                intr.cx().isFinite() && intr.cy().isFinite()) || raw.width.toLong() * raw.height > 24_000L) return emptyList()
        val m = calibration.imageToDepthUv() ?: return emptyList()
        val a = m[0]; val b = m[1]; val d = m[2]
        val e = m[3]; val f = m[4]; val k = m[5]
        val g = m[6]; val h = m[7]; val j = m[8]
        // The common determinant cancels in the homogeneous divide.
        val inverse = doubleArrayOf(f*j-k*h, d*h-b*j, b*k-d*f, k*g-e*j, a*j-d*g, d*e-a*k, e*h-f*g, b*g-a*h, a*f-b*e)
        val determinant = a * inverse[0] + b * inverse[3] + d * inverse[6]
        if (!determinant.isFinite() || abs(determinant) < 1e-15) return emptyList()
        val token = capture.token
        val points = ArrayList<Pixel>()
        val used = BitSet()
        for (y in 0 until raw.height) {
            if (!live()) return emptyList()
            for (x in 0 until raw.width) {
                val i = y * raw.width + x
                if ((confidence.values[i].toInt() and 255) < 141) continue
                val z = raw.millimeters[i] / 1000f
                if (z !in .1f..20f) continue
                val u = (x + .5) / raw.width; val v = (y + .5) / raw.height
                val denom = inverse[6] * u + inverse[7] * v + inverse[8]
                val px = (inverse[0] * u + inverse[1] * v + inverse[2]) / denom
                val py = (inverse[3] * u + inverse[4] * v + inverse[5]) / denom
                if (!(px >= 0 && px < token.width && py >= 0 && py < token.height)) continue
                val ix = px.toInt(); val iy = py.toInt()
                val key = iy * token.width + ix
                if (used.get(key)) continue
                used.set(key)
                points.add(Pixel(ix, iy, ((px - intr.cx()) * z / intr.fx()).toFloat(),
                    ((py - intr.cy()) * z / intr.fy()).toFloat(), z))
            }
        }
        return points
    }
}
