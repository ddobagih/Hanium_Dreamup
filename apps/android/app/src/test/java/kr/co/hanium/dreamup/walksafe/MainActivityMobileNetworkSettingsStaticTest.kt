package kr.co.hanium.dreamup.walksafe

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainActivityMobileNetworkSettingsStaticTest {
    private val source =
        File("src/main/java/kr/co/hanium/dreamup/walksafe/MainActivity.kt").readText()
    private val panelSource =
        File("src/main/java/kr/co/hanium/dreamup/walksafe/ui/SettingsPrivacyPanel.kt").readText()

    private val presenterSource =
        File("src/main/java/kr/co/hanium/dreamup/walksafe/ui/SettingsPrivacyPresenter.kt").readText()

    @Test
    fun settingsExposesOnlyPurposeControls() {
        assertFalse(panelSource.contains("mobileNetworkPreferenceButton"))
        assertFalse(source.contains("onMobileNetworkPreferenceButtonClicked"))
        assertTrue(panelSource.contains("addView(automaticReportConsentButton)"))
        assertTrue(panelSource.contains("addView(reportPrivacyConsentButton)"))
        assertTrue(panelSource.contains("addView(trainingReuseConsentButton)"))
    }

    @Test
    fun speechRequestsAndLateCallbacksUseTheSameNetworkTicket() {
        for (name in listOf("submitGatewayVoiceRecording", "speakGatewayInteractionOrLocalFallback")) {
            val request = MainActivityRefactorSource.function(source, "private fun $name")
            assertTrue(request.contains("gatewaySpeechNetworkGate.bind("))
            assertTrue(request.contains("active.networkTicket"))
            assertTrue(request.contains("isGatewaySpeechInteractionCurrent(active)"))
        }
        val current = MainActivityRefactorSource.function(
            source,
            "private fun isGatewaySpeechInteractionCurrent",
        )
        assertTrue(current.contains("gatewaySpeechNetworkGate.isCurrent(active.networkTicket)"))
        val session = MainActivityRefactorSource.function(
            source,
            "private fun currentGatewaySpeechSessionOrNull",
        )
        assertTrue(session.contains("!gatewayEnvironment.sessionPrerequisitesAllowed()"))
        val voiceComposition = MainActivityRefactorSource.composition(source, "voiceInputController")
        assertTrue(voiceComposition.contains("override fun sessionPrerequisitesAllowed() ="))
        assertTrue(voiceComposition.contains("isGatewayFeatureNetworkAllowed() && isActivityForeground"))
        assertTrue(voiceComposition.contains("override fun networkAvailable() = isGatewayFeatureNetworkAllowed()"))
    }

    @Test
    fun networkChangesCancelServerWorkAndPreserveLocalSpeechEntry() {
        val changed = delegatedOwner("refreshGatewayFeatureNetworkPolicy", "networkPreferenceController", "session/consent/NetworkPreferenceController.kt", "refreshGatewayFeatureNetworkPolicy", "{ networkPreferenceController.refreshGatewayFeatureNetworkPolicy() refreshGuidanceDiagnosticAuthority() }")
        assertTrue(changed.contains("ports.markVoiceNetworkPolicyChanged()"))
        assertTrue(changed.contains("ports.userReportNetworkPolicyChanged()"))
        assertTrue(changed.contains("ports.cancelVoiceForNetworkPolicyIfNeeded()"))
        val wiring = MainActivityRefactorSource.composition(source, "networkPreferenceController")
        assertTrue(wiring.contains("voiceInputController.gateway.markNetworkPolicyChanged()"))
        assertTrue(wiring.contains("userReportController.onNetworkPolicyChanged()"))
        assertTrue(wiring.contains("voiceInputController.gateway.cancelForNetworkPolicyIfNeeded()"))
        val gatewayVoice = File("src/main/java/kr/co/hanium/dreamup/walksafe/voice/input/GatewayVoiceCaptureController.kt").readText()
        assertTrue(MainActivityRefactorSource.member(gatewayVoice, "markNetworkPolicyChanged").contains("gatewaySpeechNetworkGate.onNetworkPolicyChanged()"))
        assertTrue(MainActivityRefactorSource.member(gatewayVoice, "cancelForNetworkPolicyIfNeeded").contains("cancelGatewaySpeechInteraction("))
        val observer = MainActivityRefactorSource.function(source, "fun registerGatewayCapacityNetworkObserver(")
        assertTrue(observer.split("networkEffects.refreshFeatureNetworkPolicy()").size == 4)
        assertTrue(MainActivityRefactorSource.composition(source, "gatewaySessionController").contains("override fun refreshFeatureNetworkPolicy() = refreshGatewayFeatureNetworkPolicy()"))
        assertTrue(source.contains("networkAllowedProvider = ::isGatewayFeatureNetworkAllowed"))
        val localSpeech = MainActivityRefactorSource.function(
            source,
            "private fun startVoiceCommandRecognition",
        )
        assertFalse(localSpeech.contains("isGatewayFeatureNetworkAllowed("))
        assertFalse(localSpeech.contains("isGatewayNetworkAllowed("))
        val fallback = MainActivityRefactorSource.function(
            source,
            "private fun speakGatewayInteractionOrLocalFallback",
        )
        assertTrue(fallback.contains("output.speakInteraction(message)"))
    }

    @Test
    fun accountAndConsentControlCallsCanEnableCellularWithoutExistingCellularConsent() {
        val accountNetwork = source.substringAfter("private fun accountNetworkAvailable()")
            .substringBefore("private fun positionFieldAccountTransitionAllowed")
        assertTrue(accountNetwork.contains("ActiveNetworkTransport.OFFLINE"))
        assertFalse(accountNetwork.contains("mobileNetworkPreference"))

        listOf(
            "loginEmailAccount",
            "persistIntegratedConsentDraft",
            "refreshIntegratedConsentFromServer",
            "startIntegratedConsentBootstrap",
            "startIntegratedConsentRequest",
            "retryPendingIntegratedConsentMutation",
        ).forEach { name ->
            val function = if (name == "loginEmailAccount")
                MainActivityRefactorSource.function(source, "private fun $name")
            else MainActivityRefactorSource.function(source, "private fun $name")
            assertFalse(function.contains("isGatewayNetworkAllowed("))
            if (name == "loginEmailAccount") {
                assertTrue(function.contains("readers.networkAvailable()"))
                assertTrue(function.contains("readers.gatewayOrigin()"))
                val composition = MainActivityRefactorSource.member(source, "createEmailAccountController")
                assertTrue(composition.contains("networkAvailable = ::accountNetworkAvailable"))
                assertTrue(composition.contains("gatewayOrigin = ::configuredGatewayOriginOrNull"))
            }
        }
    }

    // Structural wiring and owner policy are checked separately; this does not execute Main.
    private fun delegatedOwner(name: String, owner: String, path: String, target: String, expectedBody: String): String {
        val caller = MainActivityRefactorSource.factory(source, name)
        // Match the whole caller, including additional effects; a guarded call or lambda is different.
        val declaration = caller.filterNot(Char::isWhitespace)
        val body = Regex.escape(expectedBody.filterNot(Char::isWhitespace))
        val expected = Regex("""^(?:private|internal|public|override)*fun$name\([^{}]*\)(?::[\w?<>]+)?$body$""")
        assertTrue("Main caller changed for $owner.$target: $caller", expected.matches(declaration))
        assertTrue(expectedBody.contains("$owner.$target("))
        MainActivityRefactorSource.composition(source, owner)
        return MainActivityRefactorSource.member(
            File("src/main/java/kr/co/hanium/dreamup/walksafe/$path").readText(), target,
        )
    }
}
