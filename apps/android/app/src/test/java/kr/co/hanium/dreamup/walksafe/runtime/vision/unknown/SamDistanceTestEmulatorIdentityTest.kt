package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SamDistanceTestEmulatorIdentityTest {
    @Test fun supportsBothExplicitRanchuX86EmulatorProducts() {
        assertTrue(isSamDistanceTestEmulator("ranchu", "sdk_gphone16k_x86_64", "x86_64"))
        assertTrue(isSamDistanceTestEmulator("ranchu", "sdk_gphone64_x86_64", "x86_64"))
    }

    @Test fun rejectsSimilarProductsAndMismatchedHardwareOrAbi() {
        val product = "sdk_gphone16k_x86_64"
        assertFalse(isSamDistanceTestEmulator("ranchu", "${product}_other", "x86_64"))
        assertFalse(isSamDistanceTestEmulator("physical", product, "x86_64"))
        assertFalse(isSamDistanceTestEmulator("ranchu", product, "arm64-v8a"))
        assertFalse(isSamDistanceTestEmulator("ranchu", product, null))
    }
}
