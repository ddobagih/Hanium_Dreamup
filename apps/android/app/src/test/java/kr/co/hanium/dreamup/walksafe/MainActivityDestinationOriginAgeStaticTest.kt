package kr.co.hanium.dreamup.walksafe

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The selected destination still discloses the age of its search distance.
 */
class MainActivityDestinationOriginAgeStaticTest {
    private val source = File("src/main/java/kr/co/hanium/dreamup/walksafe/MainActivity.kt").readText()

    @Test
    fun theConfirmationCarriesTheOriginAgeNotice() {
        assertTrue(MainActivityRefactorSource.member(source, "nativeDestinationConfirmationMessage")
            .contains("NativeGuidanceTextPresentation.destinationConfirmation(pendingUiDestination, { destinationSearchOrigin }, SystemClock::elapsedRealtime)"))
        val confirmation = File("src/main/java/kr/co/hanium/dreamup/walksafe/ui/NativeGuidanceTextPresentation.kt").readText()
        assertTrue(confirmation.contains("destinationOriginAgeNoticeKo(origin(), elapsedRealtime())"))
        assertTrue(confirmation.contains("distanceKind, originNotice, originAgeNotice)"))
    }
}
