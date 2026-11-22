package kr.co.hanium.dreamup.walksafe.inference.unknown.segmentation

import java.util.BitSet
import java.util.zip.ZipFile
import org.json.JSONArray

/** Restore recorded native pixel support without decoding boxes or constructing a filled rectangle. */
internal fun readWalkingInstanceMasks(archive: ZipFile, id: String, maskRows: JSONArray,
                                      width: Int, height: Int): List<InstanceMask> =
    (0 until maskRows.length()).map { index ->
        val row = maskRows.getJSONObject(index)
        val roi = row.getJSONArray("roi")
        val left = roi.getInt(0)
        val top = roi.getInt(1)
        val right = roi.getInt(2)
        val bottom = roi.getInt(3)
        require(left in 0 until right && right <= width && top in 0 until bottom && bottom <= height)
        val roiPixels = Math.multiplyExact(right - left, bottom - top)
        val entry = requireNotNull(archive.getEntry("$id/$index.bits"))
        require(entry.size == (roiPixels + 7L) / 8L)
        val bits = archive.getInputStream(entry).use { BitSet.valueOf(it.readBytes()) }
        val area = row.getInt("area")
        require(bits.length() <= roiPixels && bits.cardinality() == area)
        // The earlier archive retained the exact mask and score but omitted proposal metadata.
        // The walking depth pipeline reads only foreground pixels, measured ROI, and score.
        val box = row.optJSONArray("proposalBox")
        InstanceMask(width, height, left, top, right, bottom, area, row.optInt("anchor", -1),
            box?.getDouble(0)?.toFloat() ?: left.toFloat(), box?.getDouble(1)?.toFloat() ?: top.toFloat(),
            box?.getDouble(2)?.toFloat() ?: right.toFloat(), box?.getDouble(3)?.toFloat() ?: bottom.toFloat(),
            row.getDouble("score").toFloat(), bits)
    }
