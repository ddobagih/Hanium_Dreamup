package kr.co.hanium.dreamup.walksafe.device

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraLumaMeasurementPolicyTest {
    @Test fun cropBrightnessIgnoresDarkPixelsOutsideTheRecognitionRegion() {
        val width = 8; val height = 6; val rowStride = 20; val pixelStride = 2
        val buffer = ByteBuffer.allocate(rowStride * height + 3).apply { position(3) }
        for (y in 2 until 4) for (x in 2 until 6) buffer.put(3 + y * rowStride + x * pixelStride, 255.toByte())
        val cropped = requireNotNull(CameraLumaMeasurementPolicy.croppedPlane(buffer, width, height,
            rowStride, pixelStride, 2, 2, 6, 4))
        val reading = requireNotNull(CameraLumaMeasurementPolicy.measure(cropped, 4, 2, rowStride, pixelStride))
        assertEquals(1.0, reading.normalizedBrightness, .00001)
        assertEquals(0.0, reading.nearBlackFraction, .00001)
        assertEquals(3, buffer.position())
    }
    @Test fun brightOutsidePixelsCannotHideADarkRecognitionCrop() {
        val pixels = ByteArray(8 * 6) { 255.toByte() }
        for (y in 2 until 4) for (x in 2 until 6) pixels[y * 8 + x] = 0
        val cropped = requireNotNull(CameraLumaMeasurementPolicy.croppedPlane(ByteBuffer.wrap(pixels), 8, 6, 8, 1, 2, 2, 6, 4))
        assertEquals(0.0, CameraLumaMeasurementPolicy.measure(cropped, 4, 2, 8, 1)!!.normalizedBrightness, .00001)
    }
    @Test fun invalidCropAndTruncatedPlaneRemainUnknown() {
        assertNull(CameraLumaMeasurementPolicy.croppedPlane(ByteBuffer.allocate(48), 8, 6, 8, 1, -1, 0, 4, 4))
        assertNull(CameraLumaMeasurementPolicy.croppedPlane(ByteBuffer.allocate(10), 8, 6, 8, 1, 2, 2, 6, 4))
    }
    @Test
    fun `measures brightness and near-black fraction from packed plane`() {
        val result = CameraLumaMeasurementPolicy.measure(
            buffer = ByteBuffer.wrap(byteArrayOf(0, 10, 100, 255.toByte())),
            width = 2,
            height = 2,
            rowStride = 2,
            pixelStride = 1,
        )

        requireNotNull(result)
        assertEquals(365.0 / (4.0 * 255.0), result.normalizedBrightness, 0.000_001)
        assertEquals(0.5, result.darkOrOccludedFraction, 0.000_001)
    }

    @Test
    fun `honors row and pixel stride without reading padding`() {
        val plane = byteArrayOf(
            51, 99, 102, 99, 0, 0,
            153.toByte(), 99, 204.toByte(), 99, 0, 0,
        )

        val result = CameraLumaMeasurementPolicy.measure(
            buffer = ByteBuffer.wrap(plane),
            width = 2,
            height = 2,
            rowStride = 6,
            pixelStride = 2,
        )

        requireNotNull(result)
        assertEquals(0.5, result.normalizedBrightness, 0.000_001)
        assertEquals(0.0, result.darkOrOccludedFraction, 0.000_001)
    }

    @Test
    fun `respects a non-zero buffer position`() {
        val buffer = ByteBuffer.wrap(byteArrayOf(99, 99, 0, 255.toByte()))
        buffer.position(2)

        val result = CameraLumaMeasurementPolicy.measure(
            buffer = buffer,
            width = 2,
            height = 1,
            rowStride = 2,
            pixelStride = 1,
        )

        requireNotNull(result)
        assertEquals(0.5, result.normalizedBrightness, 0.000_001)
        assertEquals(0.5, result.darkOrOccludedFraction, 0.000_001)
    }

    @Test
    fun `rejects invalid geometry or a truncated plane`() {
        assertNull(
            CameraLumaMeasurementPolicy.measure(
                buffer = ByteBuffer.allocate(1),
                width = 0,
                height = 1,
                rowStride = 1,
                pixelStride = 1,
            ),
        )
        assertNull(
            CameraLumaMeasurementPolicy.measure(
                buffer = ByteBuffer.allocate(3),
                width = 2,
                height = 2,
                rowStride = 2,
                pixelStride = 1,
            ),
        )
    }
}

