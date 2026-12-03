package com.streaming.capture.api

import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface E8Source {
    val state: StateFlow<E8State>
    val thermalPreview: Flow<PreviewFrame>
    val visiblePreview: Flow<PreviewFrame>
    suspend fun connect()
    suspend fun capturePair(): CapturePair
    suspend fun disconnect()
}

enum class Feed { THERMAL, VISIBLE, MSX }
enum class PhysicalSourceId { FLIR_E8_THERMAL_UVC, ANDROID_PHONE_REAR_CAMERA_RGB, UNKNOWN }
enum class AcquisitionType { UVC_CALLBACK_PAYLOAD, CAMERAX_PREVIEW_FRAME, CAMERAX_STILL, IMPORTED_ORIGINAL, DISPLAY_DERIVATIVE }
enum class SourceMode { SIMULATED, REPLAY, USB }
enum class Stage { DISCONNECTED, ENUMERATION, PERMISSION, OPEN, CLAIM, NEGOTIATION, START, STREAMING, CAPTURE, STORAGE }
enum class PairMethod { DEVICE_ASSOCIATED, NEAREST_FRESH }
enum class Code {
    USB_ENUMERATION_FAILED, MEDIA_ACTION_FAILED, USB_HOST_UNAVAILABLE, USB_NO_DEVICE, USB_DEVICE_UNRECOGNIZED, USB_DEVICE_AMBIGUOUS, USB_PERMISSION_PENDING,
    USB_PERMISSION_DENIED, USB_PERMISSION_REQUEST_FAILED, USB_OPEN_FAILED, USB_CLAIM_FAILED, STREAM_MODE_UNAVAILABLE,
    STREAM_START_FAILED, STREAM_FIRST_FRAME_TIMEOUT, USB_DISCONNECTED, SESSION_CHANGED,
    FRAME_FORMAT_UNSUPPORTED, FRAME_DECODE_FAILED, STREAM_STALLED, PREVIEW_RENDER_FAILED,
    PAIR_UNAVAILABLE, PAIR_TOO_FAR_APART, CAPTURE_WRITE_FAILED, UNEXPECTED_FAILURE,
    THERMAL_RENDERED_ONLY, UVC_FIRST_FRAME, MSX_MODE_ACTIVE, PHONE_CAMERA_PERMISSION_REQUIRED,
    PHONE_CAMERA_START_FAILED, PHONE_STILL_CAPTURE_FAILED
}

data class Capabilities(
    val thermalLive: Boolean = false,
    val visibleLive: Boolean = false,
    val pairedStill: Boolean = false,
    val observedModes: List<String> = emptyList()
)

data class UsbInfo(
    val vendorId: Int? = null,
    val productId: Int? = null,
    val interfaces: List<String> = emptyList(),
    val permission: String? = null,
    val adapter: String? = null,
    val inventory: List<String>? = null,
    val selectedDeviceId: Int? = null
)

sealed interface E8State {
    val mode: SourceMode
    val stage: Stage
    val session: String?
    val capabilities: Capabilities
    val usb: UsbInfo

    data class Status(
        override val mode: SourceMode,
        override val stage: Stage = Stage.DISCONNECTED,
        override val session: String? = null,
        override val capabilities: Capabilities = Capabilities(),
        override val usb: UsbInfo = UsbInfo()
    ) : E8State

    data object Disconnected : E8State by Status(SourceMode.USB)
    data object Connecting : E8State by Status(SourceMode.USB, Stage.ENUMERATION)
    data object Streaming : E8State by Status(SourceMode.USB, Stage.STREAMING)
    data class Error(val message: String) : E8State by Status(SourceMode.USB)

    companion object {
        operator fun invoke(
            mode: SourceMode,
            stage: Stage = Stage.DISCONNECTED,
            session: String? = null,
            capabilities: Capabilities = Capabilities(),
            usb: UsbInfo = UsbInfo()
        ): Status = Status(mode, stage, session, capabilities, usb)
    }
}

data class DiagnosticEvent(
    val stage: Stage,
    val code: Code,
    val session: String?,
    val elapsedNanos: Long?,
    val result: String,
    val source: Feed? = null,
    val reportedAt: String? = Throwable().stackTrace.firstOrNull {
        it.className != DiagnosticEvent::class.java.name
    }?.toString(),
    val exceptionFrames: List<String> = emptyList()
)

/** Optional source telemetry. The app owns presentation and report storage. */
interface SourceDiagnostics {
    val events: Flow<DiagnosticEvent>
}

class CaptureException(val event: DiagnosticEvent, cause: Throwable? = null) :
    Exception(event.result, cause)

/** Snapshots bytes at the boundary. Reading yields a copy, so adapters may reuse their buffers. */
class OwnedBytes(bytes: ByteArray) {
    private val data = bytes.copyOf()
    val size: Int get() = data.size
    fun copy(): ByteArray = data.copyOf()
}

data class FrameTiming(
    val arrivalNanos: Long,
    val arrivalClock: String,
    val deviceTime: Long? = null,
    val deviceClock: String? = null,
    val synthetic: Boolean = false
)

data class ImageFormat(
    val encoding: String,
    val width: Int,
    val height: Int,
    val orientationDegrees: Int
)

const val ANDROID_ARRIVAL_CLOCK = "Android elapsedRealtimeNanos"

data class PreviewFrame(
    val pixels: OwnedBytes,
    val feed: Feed,
    val format: ImageFormat,
    val timing: FrameTiming,
    val session: String,
    val sequence: Long,
    val sourceIdentity: PhysicalSourceId = if (feed == Feed.VISIBLE) PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB else PhysicalSourceId.FLIR_E8_THERMAL_UVC,
    val sourceGeneration: Long = 0L,
    val acquisitionType: AcquisitionType = if (feed == Feed.VISIBLE) AcquisitionType.CAMERAX_PREVIEW_FRAME else AcquisitionType.UVC_CALLBACK_PAYLOAD
) {
    /** The transport branch uses the channel name and the session identifier directly. */
    val source: String get() = feed.name
    val sessionId: String get() = session

    constructor(
        source: String, width: Int, height: Int, encoding: String, orientationDegrees: Int,
        timestampMonotonicNanos: Long, sessionId: String, bytes: ByteArray
    ) : this(
        OwnedBytes(bytes), Feed.valueOf(source), ImageFormat(encoding, width, height, orientationDegrees),
        FrameTiming(timestampMonotonicNanos, ANDROID_ARRIVAL_CLOCK), sessionId, timestampMonotonicNanos
    )
}

data class OriginalImage(
    val bytes: OwnedBytes,
    val source: Feed,
    val format: ImageFormat,
    val timing: FrameTiming,
    val filename: String,
    val cameraMode: String,
    val calibration: Map<String, String> = emptyMap(),
    val units: String? = null,
    val sourceIdentity: PhysicalSourceId = if (source == Feed.VISIBLE) PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB else PhysicalSourceId.FLIR_E8_THERMAL_UVC,
    val acquisitionType: AcquisitionType = AcquisitionType.IMPORTED_ORIGINAL,
    val sourceGeneration: Long = 0L,
    val sessionId: String? = null
)

data class CameraContainer(val filename: String, val bytes: OwnedBytes)

data class CapturePair(
    val thermal: OriginalImage,
    val visible: OriginalImage,
    val session: String,
    val acquiredAt: Instant,
    val method: PairMethod,
    val differenceNanos: Long?,
    val thermalAgeNanos: Long?,
    val visibleAgeNanos: Long?,
    val container: CameraContainer? = null,
    val fixtureOrigin: String? = null,
    val captureRequestId: String = java.util.UUID.randomUUID().toString()
) {
    constructor(thermal: PreviewFrame, visible: PreviewFrame, capturedAtMonotonicNanos: Long) : this(
        thermal = thermal.original("E8 thermal"),
        visible = visible.original("E8 visible RGB"),
        session = thermal.session,
        acquiredAt = Instant.now(),
        method = PairMethod.DEVICE_ASSOCIATED,
        differenceNanos = kotlin.math.abs(thermal.timing.arrivalNanos - visible.timing.arrivalNanos),
        thermalAgeNanos = (capturedAtMonotonicNanos - thermal.timing.arrivalNanos).coerceAtLeast(0),
        visibleAgeNanos = (capturedAtMonotonicNanos - visible.timing.arrivalNanos).coerceAtLeast(0)
    ) {
        require(thermal.session == visible.session)
    }
}

fun PreviewFrame.original(cameraMode: String, type: AcquisitionType = acquisitionType): OriginalImage {
    val extension = when (format.encoding.uppercase(java.util.Locale.ROOT)) {
        "JPEG", "JPG" -> "jpg"
        "PNG" -> "png"
        "WEBP" -> "webp"
        "BMP" -> "bmp"
        "TIFF", "TIF" -> "tif"
        else -> "bin"
    }
    return OriginalImage(pixels, feed, format, timing, "${feed.name.lowercase(java.util.Locale.ROOT)}.$extension", cameraMode,
        sourceIdentity = sourceIdentity, acquisitionType = type, sourceGeneration = sourceGeneration, sessionId = session)
}
