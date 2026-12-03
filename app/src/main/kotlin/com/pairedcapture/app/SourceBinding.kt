package com.pairedcapture.app

import android.content.Context
import com.streaming.capture.api.*

internal val DEFAULT_SOURCE_MODE = SourceMode.USB

internal interface PhoneCameraSession {
    suspend fun startPhoneCamera(sessionId: String)
    suspend fun focus(frame: PreviewFrame, x: Float, y: Float)
    suspend fun stopPhoneCamera()
}

internal interface UsbForegroundSession {
    suspend fun resumeUsbConnection()
}

internal interface SourceShutdown { fun shutdown() }

internal interface DiagnosticPreflight {
    suspend fun runDiagnosticPreflight(): List<PreflightCheck>
}

internal interface CapturePairCurrentness {
    fun isCapturePairCurrent(pair: CapturePair): Boolean
}

internal class SourceBinding {
    fun create(context: Context, mode: SourceMode): E8Source = when (mode) {
        SourceMode.SIMULATED, SourceMode.REPLAY -> {
            check(BuildConfig.DEBUG)
            SimulatedE8Source(mode)
        }
        SourceMode.USB -> createUsbSource(context)
    }
}
