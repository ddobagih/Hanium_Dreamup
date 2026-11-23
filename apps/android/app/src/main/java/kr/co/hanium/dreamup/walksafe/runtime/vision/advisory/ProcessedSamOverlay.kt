package kr.co.hanium.dreamup.walksafe.runtime.vision.advisory

import kr.co.hanium.dreamup.walksafe.depth.RectNorm

/** Already grouped RGB rows only. Never a metric/warning source or a raw mask overlay. */
internal object ProcessedSamOverlay {
    const val CLASS_NAME = "sam_processed_display"
    val ORANGE_ARGB = 0xffff9800.toInt()
    fun isSam(className: String?) = className == CLASS_NAME
    data class Box(val rect: RectNorm, val label: String)

    fun boxes(display: GroupedSamDisplay?, now: Long, map: (Long, RectNorm) -> RectNorm?): List<Box> {
        val source = display?.source ?: return emptyList()
        // Use the same capture deadline as the grouped lane, not the historical count window.
        if (now - source.capturedAtMs !in 0L..GroupedSamLane.MAX_CAPTURE_AGE_MS ||
            source.width <= 0 || source.height <= 0 || source.turns !in 0..3) return emptyList()
        val uw = if (source.turns % 2 == 0) source.width else source.height
        val uh = if (source.turns % 2 == 0) source.height else source.width
        return display.rows.take(3).mapNotNull { row ->
            // RGB grouping already rotated sensor masks into upright pixels. Undo that once
            // before applying the actual captured IMAGE_NORMALIZED -> VIEW mapping.
            val sensor = rotateSamBox(row.box, uw, uh, (4 - source.turns) % 4)
            val rect = RectNorm(sensor.l.toFloat()/source.width, sensor.t.toFloat()/source.height,
                (sensor.r-sensor.l).toFloat()/source.width, (sensor.b-sensor.t).toFloat()/source.height)
            map(source.frameId, rect)?.let {
                Box(it, "SAM 묶음 · 원본 촬영 영역 · 거리 미확인 (경고 아님)")
            }
        }
    }
}
