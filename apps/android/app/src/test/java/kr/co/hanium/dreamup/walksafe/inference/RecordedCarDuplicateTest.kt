package kr.co.hanium.dreamup.walksafe.inference

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordedCarDuplicateTest {
    private val parser = YoloEndToEndOutputParser(768, { if (it == 2) "passenger_car" else "person" }, { .1f })

    @Test fun bothRecordedCarsKeepOnlyTheStrongerBox() {
        // The two pairs come from separate KITTI recordings. Put the weaker row first.
        val drive9 = floatArrayOf(.7851754f,.4335367f,.8670514f,.5497536f,.2199243f,2f,
            .7848430f,.4334099f,.8676070f,.5499750f,.7771207f,2f)
        val drive5 = floatArrayOf(.3662095f,.4505200f,.3937176f,.5490650f,.4232381f,2f,
            .3662942f,.4501511f,.3934632f,.5486036f,.4321420f,2f)
        for (pair in listOf(drive9, drive5)) {
            val parsed = parser.parse(pair, rows = 2)
            assertEquals(1, parsed.size)
            assertEquals(pair[10], parsed.single().detectionConfidence, 0f)
            assertEquals(2, parser.parseRaw(pair, rows = 2).size)
        }
    }

    @Test fun separateCarsAndOverlappingPeopleKeepTheirInputOrder() {
        val rows = floatArrayOf(.10f,.10f,.50f,.50f,.5f,2f,
            .11f,.10f,.52f,.50f,.7f,2f, .10f,.10f,.50f,.50f,.8f,1f,
            .10f,.10f,.50f,.50f,.4f,1f)
        assertEquals(listOf(.5f,.7f,.8f,.4f), parser.parse(rows, rows=4).map { it.detectionConfidence })
    }
}
