package com.streaming.flir.e8.diagnostics

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

enum class DiagnosticStage {
    HOST_CHECK,
    ENUMERATION,
    DEVICE_INSPECTION,
    PERMISSION,
    OPEN,
    INTERFACE_CLAIM,
    CAPABILITY_NEGOTIATION,
    STREAM_START,
    STREAM_READ,
    FRAME_DECODE,
    PAIR_CAPTURE,
    DISCONNECT,
    SESSION
}

enum class DiagnosticCode {
    USB_HOST_UNAVAILABLE,
    USB_NO_DEVICE,
    USB_DEVICE_UNRECOGNIZED,
    USB_PERMISSION_PENDING,
    USB_PERMISSION_DENIED,
    USB_OPEN_FAILED,
    USB_CLAIM_FAILED,
    STREAM_MODE_UNAVAILABLE,
    STREAM_START_FAILED,
    STREAM_FIRST_FRAME_TIMEOUT,
    USB_DISCONNECTED,
    SESSION_CHANGED,
    FRAME_FORMAT_UNSUPPORTED,
    FRAME_DECODE_FAILED,
    STREAM_STALLED,
    PAIR_UNAVAILABLE,
    PAIR_TOO_FAR_APART,
    CAPTURE_WRITE_FAILED,
    UNEXPECTED_FAILURE
}

enum class DiagnosticSource {
    USB_TRANSPORT,
    PROTOCOL_ADAPTER,
    THERMAL_STREAM,
    VISIBLE_STREAM,
    PAIR_CAPTURE,
    SESSION_MANAGER
}

data class UsbDiagnosticContext(
    val deviceName: String? = null,
    val vendorId: Int? = null,
    val productId: Int? = null,
    val interfaceId: Int? = null,
    val interfaceClass: Int? = null,
    val interfaceSubclass: Int? = null,
    val interfaceProtocol: Int? = null
)

data class E8DiagnosticEvent(
    val stage: DiagnosticStage,
    val code: DiagnosticCode,
    val source: DiagnosticSource,
    val sessionId: String?,
    val elapsedMs: Long,
    val message: String,
    val cause: Throwable? = null,
    val usbContext: UsbDiagnosticContext? = null
)

interface E8DiagnosticSink {
    val events: Flow<E8DiagnosticEvent>
    fun emit(event: E8DiagnosticEvent)
}

class InMemoryDiagnosticSink(
    replay: Int = 64,
    extraBufferCapacity: Int = 64
) : E8DiagnosticSink {
    private val _events = MutableSharedFlow<E8DiagnosticEvent>(
        replay = replay,
        extraBufferCapacity = extraBufferCapacity
    )
    override val events: Flow<E8DiagnosticEvent> = _events.asSharedFlow()

    override fun emit(event: E8DiagnosticEvent) {
        _events.tryEmit(event)
    }
}
