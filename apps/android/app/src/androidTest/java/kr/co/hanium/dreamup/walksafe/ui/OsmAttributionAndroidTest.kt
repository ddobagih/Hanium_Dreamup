package kr.co.hanium.dreamup.walksafe.ui

import android.graphics.Rect
import android.text.Spanned
import android.text.style.URLSpan
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kr.co.hanium.dreamup.walksafe.BuildConfig
import kr.co.hanium.dreamup.walksafe.device.RuntimeCalibrationTestHostActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OsmAttributionAndroidTest {
    @Test fun routeDataCreditIsAVisibleSettingsLinkAndNotAnInstruction() {
        val noAction = {}
        ActivityScenario.launch(RuntimeCalibrationTestHostActivity::class.java).use { scenario ->
            lateinit var scroll: ScrollView
            var credit: TextView? = null
            scenario.onActivity { host ->
                val style = WalkSafeViewStyle(host)
                val settings = SettingsPrivacyPanel(host, style, SettingsPrivacyPanel.Actions(
                    onReportConsent = noAction, onAutomaticConsent = noAction, onMobileNetworkPreference = noAction,
                    onTrainingReuseConsent = noAction, onPrivacyRights = noAction, onDeletionRequest = noAction,
                    onDeletionConfirm = noAction, onDeletionCancel = noAction, onDeletionRefresh = noAction,
                    onGatewaySession = noAction, onLogout = noAction, onHome = noAction, onVoiceDataSettings = noAction,
                ), SettingsPrivacyPanel.Props(""))
                val guidance = DestinationGuidancePanel(host, style, DestinationGuidancePanel.Actions(
                    onSearch = noAction, onLoadMore = noAction, onSearchCancel = noAction, onStart = noAction,
                    onGuidanceCancel = noAction, onVoiceStart = noAction, onVoiceCancel = noAction,
                    onRoute = noAction, onReroute = noAction, onRecheck = noAction, onEndDeviation = noAction,
                ))
                assertTrue(credits(guidance.nativeGuidanceControls).isEmpty())
                val links = credits(settings.privacyControls)
                if (!BuildConfig.WALKSAFE_KAKAO_OSM_ROUTING) {
                    assertTrue(links.isEmpty())
                    return@onActivity
                }
                val link = links.single()
                val text = link.text as Spanned
                assertEquals("https://www.openstreetmap.org/copyright",
                    text.getSpans(0, text.length, URLSpan::class.java).single().url)
                assertTrue(text.contains("ODbL"))
                credit = link
                style.applyAccessibleControlDefaults(settings.privacyControls)
                settings.privacyControls.visibility = View.VISIBLE
                scroll = ScrollView(host).apply { addView(settings.privacyControls) }
                host.setContentView(scroll)
            }
            if (BuildConfig.WALKSAFE_KAKAO_OSM_ROUTING) {
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity {
                    val link = requireNotNull(credit)
                    val area = Rect(0, 0, link.width, link.height)
                    scroll.offsetDescendantRectToMyCoords(link, area)
                    scroll.scrollTo(0, area.bottom - scroll.height)
                    assertTrue(link.isShown && link.getGlobalVisibleRect(Rect()))
                }
            }
        }
    }

    private fun credits(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view).filter { "OpenStreetMap" in it.text }
        is ViewGroup -> (0 until view.childCount).flatMap { credits(view.getChildAt(it)) }
        else -> emptyList()
    }
}
