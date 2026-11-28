package kr.co.hanium.dreamup.walksafe.ui

import android.graphics.Rect
import android.os.SystemClock
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import kr.co.hanium.dreamup.walksafe.device.RuntimeCalibrationTestHostActivity
import kr.co.hanium.dreamup.walksafe.device.PostLoginDeviceCheckSignal
import kr.co.hanium.dreamup.walksafe.device.PostLoginDeviceCheckState
import kr.co.hanium.dreamup.walksafe.device.WalkSafeStartupCapabilityTier
import kr.co.hanium.dreamup.walksafe.device.postlogin.PostLoginWakeTerminalFailure
import kr.co.hanium.dreamup.walksafe.session.FirstRunOnboardingStage
import kr.co.hanium.dreamup.walksafe.session.WalkSessionState
import kr.co.hanium.dreamup.walksafe.ui.workflow.NativeWorkflowController.NativeUiPage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** 실제 카드의 접근성 노드와 활성화 동작을 확인한다. Main·음성·계정은 열지 않는다. */
@RunWith(AndroidJUnit4::class)
class HomePanelCardAvailabilityAndroidTest {
    @Test(timeout = 30_000L)
    fun accessibleCardsFollowEntryAvailabilityAcrossRuntimeChanges() {
        ActivityScenario.launch(RuntimeCalibrationTestHostActivity::class.java).use { scenario ->
            lateinit var panel: HomePanel
            lateinit var voice: Button
            lateinit var search: Button
            var voiceOpens = 0
            var searchOpens = 0
            scenario.onActivity { host ->
                panel = HomePanel(host, WalkSafeViewStyle(host),
                    HomePanel.Props(showCameraTest = true, initialRouteStatus = ""),
                    HomePanel.Actions(onCamera = {}, onVoice = { voiceOpens++ },
                        onDestinationSearch = { searchOpens++ }, onSettings = {}))
                host.setContentView(panel.homeCardGrid, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val cards = (0 until panel.homeCardGrid.childCount).map {
                    panel.homeCardGrid.getChildAt(it) as Button
                }
                voice = cards.single { it.text == "음성 명령" }
                search = cards.single { it.text == "길라잡이" }
            }
            val deadline = SystemClock.elapsedRealtime() + 5_000L
            var visible = false
            while (SystemClock.elapsedRealtime() < deadline) {
                scenario.onActivity { host ->
                    visible = host.hasWindowFocus() && voice.getGlobalVisibleRect(Rect()) &&
                        search.getGlobalVisibleRect(Rect())
                }
                if (visible) break
                SystemClock.sleep(20L)
            }
            assertTrue("카드가 실제 창에 표시되어야 합니다", visible)
            scenario.onActivity {
                panel.renderAvailability(runtimeActive = false, voiceAvailable = false, searchAvailable = false)
                assertAccessibleCard(voice, "음성 명령. 음성으로 앱 기능을 사용합니다", enabled = true)
                assertAccessibleCard(search, "길라잡이. 목적지를 찾고 경로 안내를 시작합니다", enabled = true)
                assertTrue(voice.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertTrue(search.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(1, voiceOpens)
                assertEquals(1, searchOpens)

                panel.renderAvailability(runtimeActive = true, voiceAvailable = false, searchAvailable = false)
                assertAccessibleCard(voice, "음성 명령. 음성으로 앱 기능을 사용합니다. 잠김. 앱 내의 기능 사용 제한. 기기 장착 상태와 기기 상태를 확인해주세요.", enabled = false)
                assertAccessibleCard(search, "길라잡이. 목적지를 찾고 경로 안내를 시작합니다. 잠김. 앱 내의 기능 사용 제한. 기기 장착 상태와 기기 상태를 확인해주세요.", enabled = false)
                assertFalse(voice.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertFalse(search.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(1, voiceOpens)
                assertEquals(1, searchOpens)

                panel.renderAvailability(runtimeActive = true, voiceAvailable = true, searchAvailable = true)
                assertAccessibleCard(voice, "음성 명령. 음성으로 앱 기능을 사용합니다", enabled = true)
                assertAccessibleCard(search, "길라잡이. 목적지를 찾고 경로 안내를 시작합니다", enabled = true)
                assertTrue(voice.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertTrue(search.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(2, voiceOpens)
                assertEquals(2, searchOpens)
            }
        }
    }

    @Test(timeout = 30_000L)
    fun returningHomeWithLostLiveDeviceProofShowsHomeAndAnActionableRetry() {
        ActivityScenario.launch(RuntimeCalibrationTestHostActivity::class.java).use { scenario ->
            val unused = {}
            var requestedChecks = 0
            lateinit var retry: Button
            lateinit var home: HomePanel
            lateinit var render: (Boolean, Boolean) -> Unit
            scenario.onActivity { host ->
                val style = WalkSafeViewStyle(host)
                val account = AccountAccessPanel(host, style, AccountAccessPanel.Actions(
                    unused, unused, {}, unused, unused, unused, unused, unused, unused, unused))
                val readiness = OnboardingReadinessPanel(host, style,
                    OnboardingReadinessPanel.Props(1, "", "", emptyMap(), "", "확인"),
                    OnboardingReadinessPanel.Actions(
                        OnboardingReadinessPanel.RegistrationActions(unused, unused, {}, unused, {}, unused, unused),
                        OnboardingReadinessPanel.EducationActions({}, unused, unused, {}, unused, unused, unused),
                        OnboardingReadinessPanel.ReadinessActions(unused, unused, unused, unused,
                            { requestedChecks++ }, unused, unused, unused, {}, unused, unused, unused, unused)))
                val settings = SettingsPrivacyPanel(host, style, SettingsPrivacyPanel.Actions(
                    unused, unused, unused, unused, unused, unused, unused, unused, unused, unused, unused, unused, unused),
                    SettingsPrivacyPanel.Props(""))
                val destination = DestinationGuidancePanel(host, style, DestinationGuidancePanel.Actions(
                    unused, unused, unused, unused, unused, unused, unused, unused, unused, unused, unused))
                home = HomePanel(host, style, HomePanel.Props(showCameraTest = false, initialRouteStatus = ""),
                    HomePanel.Actions(unused, unused, unused, unused))
                val presenter = NativeScreenPresenter(style)
                presenter.bindPanels(NativeScreenPresenter.Panels(account, readiness, settings, destination, home))
                presenter.bindRuntimeViews(NativeScreenPresenter.RuntimeViews(Button(host), Button(host), LinearLayout(host), null))
                retry = readiness.startupMetricPreflightButton
                val content = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(readiness.walkReadinessControls)
                    addView(home.homeCardGrid)
                }
                host.setContentView(ScrollView(host).apply { addView(content) })
                val waiting = "기기 점검에서 검증한 인식 모델을 연결하고 있습니다."
                content.addView(destination.runtimeControls)
                val confirmation = NativeScreenPresenter.FrameFacts(
                    NativeUiPage.DESTINATION_CONFIRM.name, true, false, false, true, false, false)
                presenter.beginFrame(confirmation)
                presenter.renderDestinationConfirmationMessage("테스트 편의점")
                destination.gatewayVoiceStatusText.text = "듣는 중입니다. 안내 시작 또는 안내 취소라고 말씀해 주세요."
                assertTrue(destination.gatewayVoiceStatusText.isShown)
                assertTrue(destination.nativeDestinationStartButton.isShown)
                assertTrue(destination.nativeDestinationCancelButton.isShown)
                presenter.beginFrame(confirmation.copy(pageName = NativeUiPage.GUIDANCE.name))
                assertFalse(destination.gatewayVoiceStatusText.isShown)
                assertFalse((0 until destination.runtimeControls.childCount).any { index ->
                    val message = destination.runtimeControls.getChildAt(index) as? android.widget.TextView
                    message?.isShown == true && message.text.contains("도보 경로 시험용")
                })
                presenter.applyVoiceFirstPresentation(true, NativeUiPage.GUIDANCE.name, null, waiting)
                assertTrue(destination.nativeGuidanceStatusText.isShown)
                assertEquals(waiting, destination.nativeGuidanceStatusText.contentDescription)
                presenter.applyVoiceFirstPresentation(true, NativeUiPage.GUIDANCE.name, null)
                assertFalse("Readiness removes the waiting notice", destination.nativeGuidanceStatusText.isShown)
                presenter.beginFrame(confirmation.copy(pageName = NativeUiPage.HOME.name, featureVisible = false))
                render = { active, livePass ->
                    val facts = NativePreviewPresentationPolicy.project(NativePreviewPresentationPolicy.Input(
                        homeAvailable = true, homeVisible = !active, settingsVisible = false, forceSettings = false,
                        stage = FirstRunOnboardingStage.COMPLETE, accountPanelVisible = false, training = false,
                        deviceState = PostLoginDeviceCheckState.FULL, page = if (active) NativeUiPage.GUIDANCE else NativeUiPage.HOME,
                        pendingPage = null, runtimeActive = active, devicePassesFeatureGate = livePass,
                        prewalkPending = false, developmentBypass = false))
                    presenter.beginPreview(facts)
                    presenter.renderPreviewAccountAndPreparation(facts, NativeScreenPresenter.AccountPreviewFacts(false, null))
                    presenter.renderPreviewReadiness(facts, NativeScreenPresenter.ReadinessPreviewFacts(
                        "", false, null, emptyMap(), false, false, false, true, true, false, "", ""))
                    presenter.finishPreview(facts, durableDeletionConfirmationRecovery = false, overlay = content)
                    assertFalse("Do not replace Home with the saved result screen", readiness.nativeDeviceCheckPanel.isShown)
                }
                render(true, true)
                assertFalse(home.homeCardGrid.isShown)
                render(false, false)
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity {
                assertTrue(home.homeCardGrid.isShown)
                assertTrue(retry.getGlobalVisibleRect(Rect()))
                assertAccessibleCard(retry, "기기 점검 다시 시도", enabled = true)
                assertTrue(retry.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(1, requestedChecks)
                render(false, true)
                assertTrue(home.homeCardGrid.isShown)
                assertFalse("Successful live recheck removes recovery action", retry.isShown)
            }
        }
    }

    @Test fun wakePromptTellsTheUserExactlyWhenToSpeakAndWhenTheMicStops() {
        ActivityScenario.launch(RuntimeCalibrationTestHostActivity::class.java).use { scenario ->
            scenario.onActivity { host ->
                val noop = {}
                val style = WalkSafeViewStyle(host)
                var wakeStarts = 0
                val panel = OnboardingReadinessPanel(host, style,
                    OnboardingReadinessPanel.Props(1, "", "", emptyMap(), "", ""),
                    OnboardingReadinessPanel.Actions(
                        OnboardingReadinessPanel.RegistrationActions(noop, noop, {}, noop, {}, noop, noop),
                        OnboardingReadinessPanel.EducationActions({}, noop, noop, {}, noop, noop, noop),
                        OnboardingReadinessPanel.ReadinessActions(noop, noop, noop, noop, noop, noop,
                            noop, { wakeStarts++ }, {}, noop, noop, noop, noop)))
                host.setContentView(ScrollView(host).apply { addView(panel.walkReadinessControls) })
                val presenter = DeviceCheckPresenter(panel, style)
                val facts = DeviceCheckPresenter.StartupFacts(
                    DeviceCheckPresenter.CapabilityFacts("", WalkSafeStartupCapabilityTier.FULL, false,
                        false, false, emptyList(), "", false, false, false),
                    DeviceCheckPresenter.CheckFacts(PostLoginDeviceCheckState.RUNNING, null, false, false,
                        "", "", "", true, FirstRunOnboardingStage.DEVICE_CHECK, false, false),
                    DeviceCheckPresenter.SettingsFacts(false, true, false, null, null),
                    DeviceCheckPresenter.WakeFacts(PostLoginDeviceCheckSignal.PENDING, true, false, false),
                    DeviceCheckPresenter.ConfirmationFacts(WalkSessionState.READY, null, false, false, false,
                        false, false, false, false))
                val hint = panel.postLoginDeviceCheckWakePhraseInstructionText
                val start = panel.postLoginDeviceCheckWakePhraseStartButton
                presenter.renderStartupCapability(facts)
                assertTrue(hint.isShown && start.isEnabled)
                assertTrue(start.performClick())
                assertEquals(1, wakeStarts)
                presenter.renderStartupCapability(facts.copy(wake = facts.wake.copy(startScheduled = true)))
                assertTrue(hint.text.contains("아직 말하지 마세요"))
                assertFalse(start.isEnabled)
                presenter.renderStartupCapability(facts.copy(wake = facts.wake.copy(probeActive = true, probeListening = true)))
                assertTrue(hint.text.contains("지금 “길라잡이”라고 한 번"))
                assertEquals(hint.text.toString(), hint.contentDescription.toString())
                presenter.renderStartupCapability(facts.copy(wake = facts.wake.copy(
                    signal = PostLoginDeviceCheckSignal.UNAVAILABLE, failure = PostLoginWakeTerminalFailure.LISTENING_TIMEOUT)))
                assertTrue(hint.isShown)
                assertTrue(hint.text.contains("듣기 시간 초과"))
                assertFalse(hint.text.contains("지금은 듣지 않습니다"))
                assertFalse(start.isShown)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun assertAccessibleCard(card: Button, description: String, enabled: Boolean) {
        val node = card.createAccessibilityNodeInfo()
        try {
            assertEquals(enabled, node.isEnabled)
            assertEquals(description, node.contentDescription.toString())
            assertEquals(enabled, card.isEnabled)
        } finally { node.recycle() }
    }
}
