package com.pairedcapture.app

import com.streaming.capture.api.*
import android.os.SystemClock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap

/** Session/generation fence shared by USB callback lifecycle events. */
internal class UvcCallbackGate {
    @Volatile private var session: String? = null
    @Volatile private var generation: Long = -1L
    @Volatile private var streaming = false

    @Synchronized fun begin(sessionId: String, sourceGeneration: Long) {
        session = sessionId
        generation = sourceGeneration
        streaming = false
    }

    @Synchronized fun opened(sessionId: String?, sourceGeneration: Long) {
        if (matches(sessionId, sourceGeneration)) streaming = true
    }

    @Synchronized fun stopped(sessionId: String?, sourceGeneration: Long) {
        if (matches(sessionId, sourceGeneration)) streaming = false
    }

    @Synchronized fun invalidate() {
        session = null
        generation = -1L
        streaming = false
    }

    @Synchronized fun accepts(sessionId: String?, sourceGeneration: Long): Boolean =
        streaming && matches(sessionId, sourceGeneration)

    private fun matches(sessionId: String?, sourceGeneration: Long) =
        sessionId != null && session == sessionId && generation == sourceGeneration
}

internal data class UvcDeviceCandidate(val deviceId: Int, val vendorId: Int, val productId: Int,
    val hasVideoInterface: Boolean) {
    fun diagnosticLabel() = "deviceId=$deviceId VID=0x%04X PID=0x%04X".format(vendorId, productId)
}

internal sealed interface UvcSelection {
    data class Selected(val candidate: UvcDeviceCandidate) : UvcSelection
    data class Ambiguous(val candidates: List<UvcDeviceCandidate>) : UvcSelection
    data class Missing(val reason: String) : UvcSelection
}

internal object UvcDeviceSelector {
    fun select(candidates: List<UvcDeviceCandidate>, configuredVendor: Int, configuredProduct: Int): UvcSelection {
        val video = candidates.distinctBy { it.deviceId }.filter { it.hasVideoInterface }
        if (configuredVendor >= 0 || configuredProduct >= 0) {
            val match = video.filter { (configuredVendor < 0 || it.vendorId == configuredVendor) &&
                (configuredProduct < 0 || it.productId == configuredProduct) }
            return when (match.size) {
                1 -> UvcSelection.Selected(match.single())
                0 -> UvcSelection.Missing("No UVC device matches configured FLIR VID/PID")
                else -> UvcSelection.Ambiguous(match)
            }
        }
        return when (video.size) {
            0 -> UvcSelection.Missing("No UVC Video device detected")
            1 -> UvcSelection.Selected(video.single())
            else -> UvcSelection.Ambiguous(video)
        }
    }
}

internal class UsbCallbackDeduplicator {
    private val permission = ConcurrentHashMap.newKeySet<Int>()
    private val connecting = ConcurrentHashMap.newKeySet<Int>()

    fun beginPermission(deviceId: Int): Boolean = permission.add(deviceId)
    fun permissionResolved(deviceId: Int): Boolean = permission.remove(deviceId)
    fun beginConnection(deviceId: Int): Boolean = connecting.add(deviceId)
    fun finishConnection(deviceId: Int) { connecting.remove(deviceId) }
    fun clear(deviceId: Int) {
        permission.remove(deviceId)
        connecting.remove(deviceId)
    }
    fun clearAll() {
        permission.clear()
        connecting.clear()
    }
}

internal object UsbResumePolicy {
    const val PERMISSION_CALLBACK_TIMEOUT_MILLIS = 15_000L
    const val CAMERA_OPEN_TIMEOUT_MILLIS = 10_000L
    const val FIRST_FRAME_TIMEOUT_MILLIS = 8_000L
    const val MAX_AUTOMATIC_FRAME_RECOVERIES = 2

    fun mayRetryFirstFrame(attempts: Int): Boolean = attempts in 0 until MAX_AUTOMATIC_FRAME_RECOVERIES

    fun shouldRetry(cameraPresent: Boolean, cameraOpened: Boolean, firstFrameReceived: Boolean,
        connectionAgeMillis: Long, permissionAgeMillis: Long?, permissionGranted: Boolean = false): Boolean {
        if (firstFrameReceived) return false
        // Android can grant USB permission while AUSBC's permission broadcast is missed during
        // activity launch/chooser handoff. On resume, retry immediately when permission is real.
        if (permissionGranted && (!cameraPresent || permissionAgeMillis != null)) return true
        if (permissionAgeMillis != null) return permissionAgeMillis >= PERMISSION_CALLBACK_TIMEOUT_MILLIS
        if (!cameraPresent) return true
        return if (cameraOpened) connectionAgeMillis >= FIRST_FRAME_TIMEOUT_MILLIS
        else connectionAgeMillis >= CAMERA_OPEN_TIMEOUT_MILLIS
    }
}

/** Actions for periodic USB health checks; permission requests remain callback driven. */
internal enum class UsbHealthAction { NONE, DISCOVER, RESTART_STREAM }

internal object UsbHealthPolicy {
    const val FRAME_STALL_TIMEOUT_MILLIS = 5_000L
    const val OPEN_CALLBACK_GRACE_MILLIS = UsbResumePolicy.CAMERA_OPEN_TIMEOUT_MILLIS + 3_000L
    const val NO_FRAME_GRACE_MILLIS = UsbResumePolicy.FIRST_FRAME_TIMEOUT_MILLIS * 2

    fun action(deviceVisible: Boolean, cameraPresent: Boolean, cameraOpened: Boolean,
        permissionPending: Boolean, connectionAgeMillis: Long, lastFrameAgeMillis: Long?,
        retryPermission: Boolean = false): UsbHealthAction {
        if (permissionPending) return UsbHealthAction.NONE
        if (!cameraPresent) return if (!deviceVisible || retryPermission) UsbHealthAction.DISCOVER else UsbHealthAction.NONE
        if (cameraOpened) {
            if (lastFrameAgeMillis == null) return if (connectionAgeMillis >= NO_FRAME_GRACE_MILLIS)
                UsbHealthAction.RESTART_STREAM else UsbHealthAction.NONE
            return if (lastFrameAgeMillis >= FRAME_STALL_TIMEOUT_MILLIS) UsbHealthAction.RESTART_STREAM
                else UsbHealthAction.NONE
        }
        return if (connectionAgeMillis >= OPEN_CALLBACK_GRACE_MILLIS) UsbHealthAction.RESTART_STREAM
            else UsbHealthAction.NONE
    }
}

internal interface UsbAttachSession {
    fun onUsbAttachObserved(device: android.hardware.usb.UsbDevice? = null)
}

internal data class PendingUsbAttach<T>(val device: T?)

internal class UsbAttachRescanState<T> {
    private var pending: PendingUsbAttach<T>? = null
    @Synchronized fun markPending(device: T? = null) {
        pending = PendingUsbAttach(device ?: pending?.device)
    }
    @Synchronized fun consumePending(): PendingUsbAttach<T>? {
        val result = pending
        pending = null
        return result
    }
}

/** Retains Activity foreground transitions that can arrive before asynchronous source startup. */
internal class ForegroundLifecycleState {
    @Volatile private var foreground = false
    fun update(isForeground: Boolean) { foreground = isForeground }
    fun shouldResumeAfterSourceAttach(): Boolean = foreground
}

internal data class UvcFirstFrame(val encoding: String, val width: Int, val height: Int,
    val byteCount: Int, val arrivalNanos: Long, val delayNanos: Long)

internal class UvcStreamReadiness(private val sessionStartedNanos: Long) {
    @Volatile var firstFrame: UvcFirstFrame? = null
        private set

    @Synchronized fun accept(encoding: String, width: Int, height: Int, bytes: ByteArray?, arrivalNanos: Long): UvcFirstFrame? {
        if (encoding != "NV21" || width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0 ||
            bytes == null || bytes.size.toLong() != width.toLong() * height * 3 / 2) return null
        val frame = UvcFirstFrame(encoding, width, height, bytes.size, arrivalNanos,
            (arrivalNanos - sessionStartedNanos).coerceAtLeast(0L))
        if (firstFrame == null) firstFrame = frame
        return frame
    }
}

internal class CameraOperationTimeoutException(operation: String, timeoutMillis: Long) :
    Exception("$operation timed out after ${timeoutMillis} ms")

internal suspend fun <T> withCameraDeadline(timeoutMillis: Long, operation: String, action: suspend () -> T): T =
    try { withTimeout(timeoutMillis) { action() } }
    catch (timeout: TimeoutCancellationException) { throw CameraOperationTimeoutException(operation, timeoutMillis) }

internal object CameraStillPayload {
    fun validate(bytes: ByteArray, imageWidth: Int, imageHeight: Int, decodedWidth: Int, decodedHeight: Int,
        orientationDegrees: Int = 0, expectedWidth: Int = RGB_STILL_WIDTH,
        expectedHeight: Int = RGB_STILL_HEIGHT): ByteArray {
        require(bytes.size > 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            "ImageCapture JPEG payload is malformed"
        }
        require(imageWidth > 0 && imageHeight > 0 && decodedWidth == imageWidth && decodedHeight == imageHeight) {
            "ImageCapture dimensions do not match JPEG payload"
        }
        require(orientationDegrees in setOf(0, 90, 180, 270)) {
            "ImageCapture returned unsupported JPEG rotation $orientationDegrees degrees"
        }
        val orientedWidth = if (orientationDegrees == 90 || orientationDegrees == 270) imageHeight else imageWidth
        val orientedHeight = if (orientationDegrees == 90 || orientationDegrees == 270) imageWidth else imageHeight
        val matchesPairResolution = (orientedWidth == expectedWidth && orientedHeight == expectedHeight) ||
            (orientedWidth == expectedHeight && orientedHeight == expectedWidth)
        require(matchesPairResolution) {
            "ImageCapture returned encoded ${imageWidth}x${imageHeight} at ${orientationDegrees} degrees " +
                "(oriented ${orientedWidth}x${orientedHeight}); expected a ${expectedWidth}x${expectedHeight} " +
                "raster in the phone's current orientation"
        }
        return bytes.copyOf()
    }
}

internal fun ImageFormat.orientedDimensions(): Pair<Int, Int> =
    if (orientationDegrees == 90 || orientationDegrees == 270) height to width else width to height

internal object SourceFrameEligibility {
    fun matches(expectedSession: String, expectedGeneration: Long,
        callbackSession: String?, callbackGeneration: Long): Boolean =
        callbackSession == expectedSession && callbackGeneration == expectedGeneration
}

internal data class StillCaptureResult(val bytes: ByteArray, val width: Int, val height: Int,
    val decodedWidth: Int, val decodedHeight: Int, val orientationDegrees: Int)

/** Narrow seam around CameraX ImageCapture.takePicture; production wraps a real ImageCapture. */
internal fun interface StillCaptureRequester {
    fun request(callback: (Result<StillCaptureResult>) -> Unit)
}

internal suspend fun requestCameraStill(session: String, sourceGeneration: Long,
    requester: StillCaptureRequester, currentSession: () -> String?, currentGeneration: () -> Long,
    nextSequence: () -> Long, arrivalNanos: () -> Long = { SystemClock.elapsedRealtimeNanos() }): PreviewFrame =
    suspendCancellableCoroutine { continuation ->
    try {
        requester.request { result ->
            if (!continuation.isActive) return@request
            if (!SourceFrameEligibility.matches(session, sourceGeneration, currentSession(), currentGeneration())) {
                continuation.resumeWithException(IllegalStateException("CameraX still belongs to a stale session or generation"))
                return@request
            }
            result.fold(onSuccess = { still ->
                try {
                    val bytes = CameraStillPayload.validate(still.bytes, still.width, still.height,
                        still.decodedWidth, still.decodedHeight, still.orientationDegrees)
                    continuation.resume(PreviewFrame(
                        pixels = OwnedBytes(bytes), feed = Feed.VISIBLE,
                        format = ImageFormat("JPEG", still.width, still.height, still.orientationDegrees),
                        timing = FrameTiming(arrivalNanos(), ANDROID_ARRIVAL_CLOCK),
                        session = session, sequence = nextSequence(),
                        sourceIdentity = PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB,
                        sourceGeneration = sourceGeneration, acquisitionType = AcquisitionType.CAMERAX_STILL
                    ))
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }, onFailure = { error ->
                if (continuation.isActive) continuation.resumeWithException(error)
            })
        }
    } catch (error: Exception) {
        if (continuation.isActive) continuation.resumeWithException(error)
    }
}

internal object PairedCaptureValidation {
    fun validate(pair: CapturePair, expectedSession: String, mode: SourceMode, nowNanos: Long): CapturePair {
        val thermalAge = pair.thermal.timing.ageAt(nowNanos)
        val visibleAge = pair.visible.timing.ageAt(nowNanos)
        val offset = if (thermalAge != null && visibleAge != null) abs(thermalAge - visibleAge) else null
        val usb = mode == SourceMode.USB
        val reason = when {
            pair.session != expectedSession -> "The capture belongs to an earlier session"
            pair.thermal.source != Feed.THERMAL || pair.visible.source != Feed.VISIBLE -> "Unexpected image channel"
            usb && pair.thermal.sourceIdentity != PhysicalSourceId.FLIR_E8_THERMAL_UVC -> "Unexpected USB thermal source"
            usb && pair.visible.sourceIdentity != PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB -> "Unexpected rear RGB source"
            usb && pair.thermal.acquisitionType != AcquisitionType.UVC_CALLBACK_PAYLOAD &&
                !(pair.thermal.acquisitionType == AcquisitionType.DISPLAY_DERIVATIVE &&
                    pair.thermal.format.encoding.equals("JPEG", ignoreCase = true) &&
                    pair.thermal.cameraMode.startsWith("AUSBC UVC callback NV21 converted to JPEG")) ->
                "Thermal image is neither a USB callback payload nor its recorded JPEG derivative"
            usb && pair.visible.acquisitionType != AcquisitionType.CAMERAX_STILL -> "RGB image is not a CameraX still"
            usb && (pair.thermal.sessionId != expectedSession || pair.visible.sessionId != expectedSession) -> "Image session mismatch"
            usb && (pair.thermal.sourceGeneration <= 0 || pair.visible.sourceGeneration <= 0) -> "Missing source generation"
            pair.captureRequestId.isBlank() -> "Missing shutter request ID"
            pair.thermal.bytes.size == 0 || pair.visible.bytes.size == 0 -> "Empty image payload"
            thermalAge == null || visibleAge == null -> "Invalid image arrival timestamp or clock"
            thermalAge > MAX_AGE_NANOS || visibleAge > MAX_AGE_NANOS -> "Image exceeds the freshness limit"
            else -> null
        }
        val skewExceeded = pair.method == PairMethod.NEAREST_FRESH && offset != null && offset > MAX_OFFSET_NANOS
        if (reason != null || skewExceeded) {
            val code = if (reason != null) Code.PAIR_UNAVAILABLE else Code.PAIR_TOO_FAR_APART
            throw CaptureException(DiagnosticEvent(Stage.CAPTURE, code, expectedSession, null,
                "${reason ?: "Frame arrival offset exceeds the limit"}: session=${pair.session}, expected=$expectedSession, requestId=${pair.captureRequestId}; " +
                    "thermal=${pair.thermal.source}/${pair.thermal.sourceIdentity}/${pair.thermal.acquisitionType}, " +
                    "session=${pair.thermal.sessionId}, generation=${pair.thermal.sourceGeneration}, bytes=${pair.thermal.bytes.size}, ageNs=$thermalAge; " +
                    "visible=${pair.visible.source}/${pair.visible.sourceIdentity}/${pair.visible.acquisitionType}, " +
                    "session=${pair.visible.sessionId}, generation=${pair.visible.sourceGeneration}, bytes=${pair.visible.bytes.size}, ageNs=$visibleAge; " +
                    "maxAgeNs=$MAX_AGE_NANOS, offsetNs=$offset, maxOffsetNs=$MAX_OFFSET_NANOS"))
        }
        return pair.copy(
            differenceNanos = if (pair.method == PairMethod.NEAREST_FRESH) offset else pair.differenceNanos ?: offset,
            thermalAgeNanos = thermalAge,
            visibleAgeNanos = visibleAge
        )
    }
}

/** A shutter transaction admits one caller and publishes a result only after save returns. */
internal class PairedCaptureTransaction {
    private val active = AtomicBoolean(false)

    suspend fun execute(
        acquire: suspend () -> CapturePair,
        validate: (CapturePair) -> CapturePair,
        commit: suspend (CapturePair) -> MediaEntry,
        onCommitted: (MediaEntry) -> Unit = {}
    ): MediaEntry? {
        if (!active.compareAndSet(false, true)) return null
        try {
            val pair = validate(acquire())
            val entry = commit(pair)
            runCatching { onCommitted(entry) }
            return entry
        } finally {
            active.set(false)
        }
    }
}
