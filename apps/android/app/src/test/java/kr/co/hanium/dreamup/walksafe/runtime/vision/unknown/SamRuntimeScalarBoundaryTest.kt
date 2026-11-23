package kr.co.hanium.dreamup.walksafe.runtime.vision.unknown

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SamRuntimeScalarBoundaryTest {
    @Test fun protectedControlIsExplicitFiniteBoundedAndReusesTheExistingCapability() {
        val receiver = File("src/debug/java/kr/co/hanium/dreamup/walksafe/runtime/vision/unknown/SamWalkingDiagnosticReceiver.kt").readText()
        assertTrue("Explicit emulator action missing", receiver.contains(".BEGIN_SAM_DISTANCE_TEST"))
        assertTrue(receiver.contains("TEST_ONLY_NOT_MEASURED"))
        val manifest = File("src/debug/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:permission=\"android.permission.DUMP\""))
        val main=File(root,"MainActivity.kt").readText()
        assertTrue(main.contains("claimControlledModelDistanceTestOwner() ?: return SamControlResult.OWNER_DECLINED"))
        assertTrue(main.contains("SamRuntimeDiagnostics.unregister(samRuntimeHost)"))
        assertFalse(receiver.contains("MessageLevel")); assertFalse(receiver.contains("detectionConfidence"))
    }
    private val root = File("src/main/java/kr/co/hanium/dreamup/walksafe")
    @Test fun explicitExportIncludesRuntimeSectionWithoutReadyOrNativeQueries() {
        val receiver = File("src/debug/java/kr/co/hanium/dreamup/walksafe/runtime/vision/unknown/SamWalkingDiagnosticReceiver.kt").readText()
        assertTrue("Runtime cut must be part of the same fixed export", receiver.contains("SamRuntimeDiagnostics"))
        val source = File(root, "inference/unknown/FastSamRuntimeService.java").readText()
        val cut = source.substringAfter("public RuntimeScalars runtimeScalars()").substringBefore("public Stats stats()")
        assertTrue("Read-only initialized service scalar API missing", cut.contains("new RuntimeScalars(this)"))
        for (forbidden in listOf("factory.", "isReady()", "runtimeIfReady()", "getNow(", ".toString()")) assertFalse(forbidden, cut.contains(forbidden))
        assertTrue(source.contains("nativeEntryNs"))
        assertTrue(source.contains("nativeReturnNs"))
    }
}
