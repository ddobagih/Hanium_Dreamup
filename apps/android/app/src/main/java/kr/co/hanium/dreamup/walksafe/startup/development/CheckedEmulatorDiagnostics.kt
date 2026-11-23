package kr.co.hanium.dreamup.walksafe.startup.development

import android.os.Build
import kr.co.hanium.dreamup.walksafe.BuildConfig

/** Opt-in debug scope; a checked APK installed on a phone still uses the normal gates. */
internal object CheckedEmulatorDiagnostics {
    const val APPLICATION_ID = "kr.co.hanium.dreamup.walksafe.devicecheckreview"

    val enabled: Boolean = BuildConfig.DEBUG && !BuildConfig.WALKSAFE_POST_LOGIN_DEVICE_CHECK_REQUIRED &&
        BuildConfig.APPLICATION_ID == APPLICATION_ID && (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish")
}
