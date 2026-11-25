package kr.co.hanium.dreamup.walksafe.voice

/** One capture belongs to one input device; invalidation survives the device returning. */
internal class VoiceInputRouteGuard {
    private var deviceId: Int? = null
    private var changed = false

    @Synchronized
    fun observe(currentDeviceId: Int?): Boolean {
        if (changed) return true
        val known = deviceId
        if (known == null) deviceId = currentDeviceId
        else if (known != currentDeviceId) changed = true
        return changed
    }
}

internal enum class VoiceInputFailure(val guidance: String) {
    NO_SPEECH("말씀을 듣지 못했습니다. 다시 말씀해 주세요."),
    CAPTURE_FAILED("음성 입력을 처리하지 못했습니다. 다시 시도해 주세요."),
    VAD_UNAVAILABLE("말이 끝났는지 확인할 음성 감지기를 사용할 수 없습니다. 다시 시도하거나 화면 버튼을 사용해 주세요."),
    SILENCED("휴대전화가 마이크 입력을 차단해 음성을 들을 수 없습니다. 마이크 사용 설정을 확인하고, 통화나 다른 앱의 녹음을 마친 뒤 다시 시도해 주세요."),
    ROUTE_CHANGED("마이크 연결이 바뀌어 음성 입력을 중단했습니다. 음성 명령 버튼을 눌러 처음부터 다시 말씀해 주세요."),
}
internal const val SPEECH_ERROR_INPUT_SILENCED = -10_001
internal const val SPEECH_ERROR_INPUT_ROUTE_CHANGED = -10_002
internal const val PCM_INPUT_ROUTE_CHANGED_CODE = Int.MIN_VALUE + 1
