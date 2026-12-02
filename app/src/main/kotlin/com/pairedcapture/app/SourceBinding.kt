package com.pairedcapture.app

import android.content.Context
import com.streaming.capture.api.*

internal interface PhoneCameraSession {
    suspend fun startPhoneCamera(sessionId: String)
    suspend fun stopPhoneCamera()
}

internal interface SourceShutdown { fun shutdown() }

internal class SourceBinding {
    fun create(context: Context, mode: SourceMode): E8Source = when (mode) {
        SourceMode.SIMULATED, SourceMode.REPLAY -> {
            check(BuildConfig.DEBUG)
            SimulatedE8Source(mode)
        }
        SourceMode.USB -> createUsbSource(context)
    }
}
