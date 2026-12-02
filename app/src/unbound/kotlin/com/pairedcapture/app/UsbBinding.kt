package com.pairedcapture.app

import android.content.Context
import com.streaming.capture.api.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

internal fun createUsbSource(context: Context): E8Source = UnboundUsbSource()

private class UnboundUsbSource : E8Source, SourceDiagnostics {
    private val connection = MutableStateFlow(E8State(SourceMode.USB))
    override val state = connection.asStateFlow()
    override val events = MutableSharedFlow<DiagnosticEvent>(extraBufferCapacity = 1)
    override val thermalPreview = emptyFlow<PreviewFrame>()
    override val visiblePreview = emptyFlow<PreviewFrame>()

    override suspend fun connect() {
        connection.value = E8State(SourceMode.USB, Stage.NEGOTIATION)
        events.emit(DiagnosticEvent(Stage.NEGOTIATION, Code.STREAM_MODE_UNAVAILABLE, null, null,
            "The FLIR E8 adapter is awaiting integration. USB was not opened."))
    }

    override suspend fun disconnect() {
        connection.value = E8State(SourceMode.USB)
    }

    override suspend fun capturePair(): CapturePair = throw CaptureException(
        DiagnosticEvent(Stage.CAPTURE, Code.PAIR_UNAVAILABLE, null, null, "USB adapter unavailable")
    )
}
