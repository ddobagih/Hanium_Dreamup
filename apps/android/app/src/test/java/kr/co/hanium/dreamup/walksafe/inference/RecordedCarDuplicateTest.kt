package kr.co.hanium.dreamup.walksafe.inference

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordedCarDuplicateTest {
    private val parser = YoloEndToEndOutputParser(768, mapOf(1 to "person", 2 to "passenger_car", 3 to "truck", 4 to "bus")::get,
        { .1f })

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
            .11f,.10f,.52f,.50f,.4f,1f)
        assertEquals(listOf(.5f,.7f,.8f,.4f), parser.parse(rows, rows=4).map { it.detectionConfidence })
    }

    @Test fun theRecordedCyclistRetainsOnePersonBox() {
        // Same rider, KITTI drive 0005 frame 27. The bike is a separate class.
        val rows = floatArrayOf(
            .5700129f, .43289876f, .635256f, .82888067f, .57269627f, 1f,
            .56978136f, .43288392f, .6363838f, .8274206f, .5934391f, 1f,
        )
        assertEquals(listOf(.5934391f), parser.parse(rows, rows = 2).map { it.detectionConfidence })
        assertEquals(2, parser.parseRaw(rows, rows = 2).size)
    }

    @Test fun oneTruckAndOneBusEachKeepTheirStrongerRecordedBox() {
        // COCO 154000 and 226802, respectively. The first row in each pair has the lower score.
        val truck = floatArrayOf(
            .041440006f, .2022724f, .86742955f, .9068296f, .36689064f, 3f,
            .03978439f, .20409288f, .8615021f, .90113187f, .90402025f, 3f,
        )
        val bus = floatArrayOf(
            .37716073f, .48841885f, .5019508f, .57146525f, .16191465f, 4f,
            .37707916f, .4883993f, .50197923f, .57109606f, .87223953f, 4f,
        )
        val rows = truck + bus
        assertEquals(listOf(.90402025f, .87223953f), parser.parse(rows, rows = 4).map { it.detectionConfidence })
        assertEquals(4, parser.parseRaw(rows, rows = 4).size)
    }

    @Test fun identicalVehicleRowsRetainBothPossibleClassifications() {
        // The lower-score truck candidate is correct in COCO image 9769.
        val rows = floatArrayOf(
            .22985283f, .39133653f, .7250586f, .7638868f, .45978642f, 3f,
            .22985283f, .39133653f, .7250586f, .7638868f, .5769887f, 2f,
            .22985283f, .39133653f, .7250586f, .7638868f, .8f, 1f,
        )
        assertEquals(listOf("truck", "passenger_car", "person"), parser.parse(rows, rows = 3).map { it.className })
        assertEquals(3, parser.parseRaw(rows, rows = 3).size)
    }

    @Test fun twoVehiclesThatBecomeIdenticalOnlyAfterClippingRemainSeparate() {
        val rows = floatArrayOf(
            -.01f, .38f, .34f, .55f, .4f, 3f,
            -.02f, .38f, .34f, .55f, .6f, 2f,
        )
        assertEquals(listOf("truck", "passenger_car"), parser.parse(rows, rows = 2).map { it.className })
    }
}
