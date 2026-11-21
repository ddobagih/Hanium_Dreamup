package kr.co.hanium.dreamup.walksafe.session.consent

import kr.co.hanium.dreamup.walksafe.network.ActiveNetworkTransport
import kr.co.hanium.dreamup.walksafe.network.AndroidNetworkTransferPolicy

/** Owns network-policy change detection; the caller retains platform and voice interaction owners. */
internal class NetworkPreferenceController(
    private val ports: Ports,
) {
    interface Ports {
        fun isDestroyed(): Boolean
        fun isNetworkProbeReady(): Boolean
        fun currentTransport(): ActiveNetworkTransport
        fun isSurfaceInitialized(): Boolean
        fun isMainThread(): Boolean
        fun runOnUiThread(action: () -> Unit)
        fun markVoiceNetworkPolicyChanged()
        fun isUserReportControllerReady(): Boolean
        fun userReportNetworkPolicyChanged()
        fun cancelVoiceForNetworkPolicyIfNeeded()
        fun navigationStatus(message: String)
        fun speakInteraction(message: String)
    }

    private val gatewayFeatureNetworkLock = Any()
    private var lastTransport: ActiveNetworkTransport? = null

    private fun currentTransport() = if (ports.isNetworkProbeReady()) ports.currentTransport() else ActiveNetworkTransport.OFFLINE

    fun isGatewayFeatureNetworkAllowed(): Boolean = AndroidNetworkTransferPolicy.isAllowed(currentTransport())

    fun refreshGatewayFeatureNetworkPolicy() {
        if (ports.isDestroyed()) return
        val disconnected = synchronized(gatewayFeatureNetworkLock) {
            val transport = currentTransport()
            if (lastTransport == transport) return
            lastTransport = transport
            val offline = transport == ActiveNetworkTransport.OFFLINE
            if (offline) ports.markVoiceNetworkPolicyChanged()
            offline
        }
        if (ports.isUserReportControllerReady()) ports.userReportNetworkPolicyChanged()
        if (disconnected) ports.cancelVoiceForNetworkPolicyIfNeeded()
    }

    fun isGatewayNetworkAllowed(reason: String, announce: Boolean = true): Boolean {
        if (isGatewayFeatureNetworkAllowed()) return true
        val publishBlockedState = {
            ports.navigationStatus("network=blocked reason=$reason transport=offline")
            if (announce) ports.speakInteraction("인터넷 연결을 확인한 뒤 다시 시도하세요.")
        }
        if (!ports.isSurfaceInitialized() || ports.isMainThread()) {
            publishBlockedState()
        } else {
            ports.runOnUiThread { publishBlockedState() }
        }
        return false
    }
}
