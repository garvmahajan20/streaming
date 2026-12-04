package com.pairedcapture.app

import android.os.Build
import android.os.SystemClock
import com.streaming.capture.api.*
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

internal data class ReportEvent(
    val at: Instant,
    val stage: Stage,
    val code: String,
    val session: String?,
    val elapsedNanos: Long,
    val result: String,
    val source: Feed? = null,
    val reportedAt: String? = null,
    val exceptionFrames: List<String> = emptyList()
) {
    fun detail() = (listOfNotNull(result, reportedAt) + exceptionFrames).joinToString("\n")
}
internal data class PreflightCheck(
    val name: String,
    val passed: Boolean,
    val detail: String,
    val exceptionFrames: List<String> = emptyList(),
    val at: Instant = Instant.now(),
    val skipped: Boolean = false
) {
    val status get() = if (skipped) "SKIPPED" else if (passed) "PASS" else "FAIL"
}

internal enum class E8BatteryLevelObserved { LOW, NORMAL, UNKNOWN }
internal enum class E8ChargingObserved { CHARGING_FROM_PHONE, NOT_CHARGING, UNKNOWN }

/** The Android UVC/USB APIs in this app do not expose E8 battery telemetry. */
internal object E8PowerDiagnostics {
    fun telemetryUnavailable() = PreflightCheck(
        name = "e8BatteryTelemetry",
        passed = false,
        skipped = true,
        detail = "Not readable through this app's Android USB-host/UVC interface. Check the E8 battery icon directly; a missing UVC frame cannot establish low battery."
    )

    fun streamEvidence(permission: String?, selectedDeviceId: Int?, stage: Stage,
        validUvcFrames: Long, latestFrameAgeNanos: Long?): PreflightCheck = PreflightCheck(
        name = "e8PowerAndStreamEvidence",
        passed = validUvcFrames > 0,
        detail = "USB permission=${permission ?: "unknown"}; selectedDeviceId=${selectedDeviceId ?: "unknown"}; " +
            "appStage=$stage; validUvcFrames=$validUvcFrames; latestFrameAgeNanos=${latestFrameAgeNanos ?: "unknown"}. " +
            if (validUvcFrames > 0) "UVC delivery is evidenced; this does not report battery health."
            else "No valid UVC frame was observed. Power, camera, cable, USB transport, or app streaming failure remain possible; battery cause is unconfirmed."
    )

    fun userObservation(level: E8BatteryLevelObserved, charging: E8ChargingObserved,
        permission: String?, selectedDeviceId: Int?, stage: Stage, validUvcFrames: Long,
        latestFrameAgeNanos: Long?): PreflightCheck {
        val interpretation = when {
            level == E8BatteryLevelObserved.LOW && validUvcFrames == 0L ->
                "Low battery was observed while no UVC frames were received; a power-related interruption is plausible, not proven."
            level == E8BatteryLevelObserved.LOW ->
                "Low battery was observed, but UVC frames were received; low battery has not been shown to stop this stream."
            level == E8BatteryLevelObserved.NORMAL && validUvcFrames == 0L ->
                "Battery was reported normal while no UVC frames were received; low battery was not observed, but other power, USB, camera, or app causes remain possible."
            else -> "Observation is inconclusive; the E8 battery value is not available to the app over UVC."
        }
        return PreflightCheck(
            name = "e8PowerUserObservation",
            passed = false,
            skipped = true,
            detail = "Manual observation from E8 display (not device telemetry): battery=${level.name}; " +
                "charging=${charging.name}; USB permission=${permission ?: "unknown"}; " +
                "selectedDeviceId=${selectedDeviceId ?: "unknown"}; appStage=$stage; validUvcFrames=$validUvcFrames; " +
                "latestFrameAgeNanos=${latestFrameAgeNanos ?: "unknown"}. $interpretation"
        )
    }
}

internal fun preflightChecksJson(checks: List<PreflightCheck>): JSONArray = JSONArray(checks.map { check ->
    JSONObject().apply {
        put("name", check.name)
        put("passed", check.passed)
        put("status", check.status)
        put("detail", check.detail)
        put("at", check.at.toString())
        put("exceptionFrames", JSONArray(check.exceptionFrames))
    }
})

internal suspend fun runPreflightCheck(name: String, action: suspend () -> String): PreflightCheck = try {
    PreflightCheck(name, true, action())
} catch (timeout: TimeoutCancellationException) {
    PreflightCheck(name, false, "Timed out: ${timeout.message ?: "preflight deadline exceeded"}",
        listOf(timeout.javaClass.name) + timeout.stackTrace.take(16).map { it.toString() })
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    val frames = generateSequence<Throwable>(error) { it.cause }.take(6).flatMap { cause ->
        sequenceOf(cause.javaClass.name) + cause.stackTrace.take(16).asSequence().map { it.toString() }
    }.toList()
    PreflightCheck(name, false, "${error.javaClass.simpleName}: ${error.message ?: "check failed"}", frames)
}
internal data class FeedStatus(
    val requested: String? = null,
    val actual: String? = null,
    val bytes: Int? = null,
    val received: Long = 0,
    val decoded: Long = 0,
    val displayed: Long = 0,
    val decodeFailures: Long = 0,
    val firstDelay: Long? = null,
    val recentRate: Double? = null,
    val lastAge: Long? = null,
    val arrivalJitterMs: Double? = null
) {
    fun summary(): String = "Requested: ${requested ?: "unknown"} · Actual: ${actual ?: "unknown"}\n" +
        "Bytes: ${bytes ?: "unknown"} · Received: $received · Decoded: $decoded · Displayed: $displayed\n" +
        "First frame: ${firstDelay?.millis() ?: "unknown"} · Recent rate: " +
        "${recentRate?.let { String.format(java.util.Locale.ROOT, "%.1f fps", it) } ?: "unknown"}\n" +
        "Phone arrival jitter (SD): ${arrivalJitterMs?.let { String.format(java.util.Locale.ROOT, "%.2f ms", it) } ?: "unknown"}\n" +
        "Last frame age: ${lastAge?.millis() ?: "unknown"} · Decode failures: $decodeFailures"
}
internal data class DiagnosticReport(
    val id: String,
    val state: E8State,
    val thermal: FeedStatus,
    val visible: FeedStatus,
    val pair: String,
    val method: PairMethod?,
    val firstFailure: ReportEvent?,
    val events: List<ReportEvent>,
    val preflightChecks: List<PreflightCheck> = emptyList()
) {
    private val usb get() = state.usb
    private fun Int?.hex() = this?.let { "0x%04X".format(it) } ?: "unknown"
    val identity: String get() =
        "Report $id\nBuild ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE}) · " +
        "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
        "Mode: ${state.mode.label()} · Stage: ${state.stage} · Session: ${state.session ?: "unknown"}\n" +
        "USB vendor: ${usb.vendorId.hex()} · Product: ${usb.productId.hex()}\n" +
        "Selected USB device ID: ${usb.selectedDeviceId ?: "unknown"}\n" +
        "USB inventory: ${usb.inventory?.joinToString("\n")?.ifEmpty { "empty" } ?: "unknown"}\n" +
        "Interfaces: ${usb.interfaces.joinToString().ifBlank { "unknown" }}\n" +
        "Permission: ${usb.permission ?: "unknown"} · Adapter: ${usb.adapter ?: "unknown"}\n" +
        "Capabilities: ${state.capabilities.observedModes.joinToString().ifBlank { "unknown" }}"
    fun summary(): String = "$identity\n\nTHERMAL\n${thermal.summary()}\n\nVISIBLE\n" +
        "${visible.summary()}\n\nPairing method: ${method ?: "unknown"}\n$pair\n" +
        (if (preflightChecks.isEmpty()) "\nPreflight: not run\n" else "\nPreflight checks:\n" +
            preflightChecks.joinToString("\n") { "${it.status} ${it.name}: ${it.detail}" } + "\n") +
        "First failure: ${firstFailure?.let { "${it.stage} · ${it.code} · ${it.detail()}" } ?: "none"}" +
        "\nRecent failures (oldest first):\n" + events.filter { event ->
            event.code !in setOf("STAGE_REACHED", "PREFLIGHT_PASS", "PREFLIGHT_SKIPPED") && informationalCodes.none { it.name == event.code }
        }.takeLast(8).joinToString("\n\n") { event ->
            "${event.at} ${event.stage} / ${event.code} / ${event.source?.label() ?: "source unspecified"}" +
                "\nSession ${event.session ?: "unknown"} · ${event.elapsedNanos.millis()}\n${event.detail()}"
        }.ifEmpty { "none" }

    fun json(): String = JSONObject().apply {
        put("reportId", id)
        put("exportedAt", Instant.now().toString())
        put("build", "${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE})")
        put("phone", "${Build.MANUFACTURER} ${Build.MODEL}")
        put("android", "${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
        put("mode", state.mode.name)
        put("session", state.session ?: "unknown")
        put("stage", state.stage.name)
        put("usb", JSONObject().apply {
            put("inventory", usb.inventory?.let(::JSONArray) ?: JSONObject.NULL)
            put("vendor", usb.vendorId.hex())
            put("product", usb.productId.hex())
            put("selectedDeviceId", usb.selectedDeviceId ?: JSONObject.NULL)
            put("interfaces", usb.interfaces.ifEmpty { listOf("unknown") }.let(::JSONArray))
            put("permission", usb.permission ?: "unknown")
            put("adapter", usb.adapter ?: "unknown")
        })
        put("observedCapabilities", JSONArray(state.capabilities.observedModes.ifEmpty { listOf("unknown") }))
        put("thermal", thermal.json())
        put("visible", visible.json())
        put("pairingMethod", method?.name ?: "unknown")
        put("pairing", pair)
        put("preflightChecks", preflightChecksJson(preflightChecks))
        put("firstFailure", firstFailure?.json() ?: JSONObject.NULL)
        put("timeline", JSONArray(events.map { it.json() }))
    }.toString(2)

    private fun FeedStatus.json() = JSONObject().apply {
        put("requested", requested ?: "unknown")
        put("actual", actual ?: "unknown")
        put("bytes", bytes ?: JSONObject.NULL)
        put("received", received)
        put("decoded", decoded)
        put("displayed", displayed)
        put("decodeFailures", decodeFailures)
        put("firstFrameDelayNanos", firstDelay ?: JSONObject.NULL)
        put("recentPhoneArrivalIntervalStdDevMs", arrivalJitterMs ?: JSONObject.NULL)
        put("recentFps", recentRate ?: JSONObject.NULL)
        put("lastFrameAgeNanos", lastAge ?: JSONObject.NULL)
    }

    private fun ReportEvent.json() = JSONObject().apply {
        put("at", at.toString())
        put("stage", stage.name)
        put("code", code)
        put("source", source?.name ?: "unknown")
        put("session", session ?: "unknown")
        put("elapsedNanos", elapsedNanos)
        put("result", result)
        put("reportedAt", reportedAt ?: JSONObject.NULL)
        put("exceptionFrames", JSONArray(exceptionFrames))
    }
}

internal class Diagnostics {
    private var id = UUID.randomUUID().toString()
    private var started = SystemClock.elapsedRealtimeNanos()
    private val timeline = ArrayDeque<ReportEvent>()
    private var firstFailure: ReportEvent? = null
    private val preflight = ArrayDeque<PreflightCheck>()

    fun reset() {
        id = UUID.randomUUID().toString()
        started = SystemClock.elapsedRealtimeNanos()
        timeline.clear()
        preflight.clear()
        firstFailure = null
    }

    fun stage(state: E8State) {
        append(ReportEvent(Instant.now(), state.stage, "STAGE_REACHED", state.session,
            elapsed(), "Reached ${state.stage.name.lowercase()}"))
    }

    fun record(event: DiagnosticEvent) {
        val record = ReportEvent(Instant.now(), event.stage, event.code.name, event.session,
            event.elapsedNanos ?: elapsed(), event.result, event.source, event.reportedAt, event.exceptionFrames)
        if (firstFailure == null && event.code !in informationalCodes) firstFailure = record
        append(record)
    }

    fun recordPreflight(check: PreflightCheck, session: String?) {
        if (preflight.size == 100) preflight.removeFirst()
        preflight.addLast(check)
        val event = ReportEvent(check.at, Stage.CAPTURE, "PREFLIGHT_${check.status}",
            session, elapsed(), "${check.name}: ${check.detail}", null, null, check.exceptionFrames)
        if (!check.passed && !check.skipped && firstFailure == null) firstFailure = event
        append(event)
    }

    private fun elapsed() = SystemClock.elapsedRealtimeNanos() - started

    private fun append(record: ReportEvent) {
        if (timeline.size == 500) timeline.removeFirst()
        timeline.addLast(record)
    }

    fun report(state: E8State, thermal: FeedStatus, visible: FeedStatus, pair: String, method: PairMethod?) =
        DiagnosticReport(id, state, thermal, visible, pair, method, firstFailure, timeline.toList(), preflight.toList())
}

internal val informationalCodes = setOf(Code.USB_PERMISSION_PENDING, Code.THERMAL_RENDERED_ONLY,
    Code.UVC_FIRST_FRAME, Code.MSX_MODE_ACTIVE)

internal data class Notice(val observation: String, val action: String? = null)

internal fun Code.notice(feed: Feed?): Notice {
    val which = feed?.label() ?: "Preview"
    return when (this) {
        Code.USB_ENUMERATION_FAILED -> Notice("Android USB inventory could not be read.", "Retry and copy the diagnostic summary.")
        Code.MEDIA_ACTION_FAILED -> Notice("The selected file operation failed.", "Copy the diagnostic summary for the operation and cause.")
        Code.USB_HOST_UNAVAILABLE -> Notice("This phone does not report USB-host support.", "Use a USB-host capable phone and scan again.")
        Code.USB_NO_DEVICE -> Notice("Android sees no USB device.", "Check camera power, the data cable and the OTG adapter. Scan again.")
        Code.USB_DEVICE_UNRECOGNIZED -> Notice("USB device detected; no adapter matched.", "Export the USB inventory from Diagnostics.")
        Code.USB_DEVICE_AMBIGUOUS -> Notice("More than one UVC camera is connected.", "Configure the FLIR VID/PID or disconnect other UVC cameras.")
        Code.USB_PERMISSION_PENDING -> Notice("Waiting for USB permission", "Respond to the Android permission prompt.")
        Code.USB_PERMISSION_REQUEST_FAILED -> Notice("Android could not complete the USB permission request.", "Retry and check the underlying result in Diagnostics.")
        Code.USB_PERMISSION_DENIED -> Notice("USB access denied; tap Retry.")
        Code.USB_OPEN_FAILED -> Notice("Permission granted; opening device failed.", "Close FLIR Tools or any other viewer and retry.")
        Code.USB_CLAIM_FAILED -> Notice("Device opened; interface claim failed.", "Close FLIR Tools or any other viewer and retry.")
        Code.STREAM_MODE_UNAVAILABLE -> Notice("Separate thermal and visible live outputs have not been established.", "Check observed capabilities in Diagnostics.")
        Code.STREAM_START_FAILED -> Notice("$which stream failed to start.", "Check the requested format and adapter result in Diagnostics.")
        Code.STREAM_FIRST_FRAME_TIMEOUT -> Notice("$which stream requested; no first frame arrived.", "Check elapsed time, bytes and the last successful stage in Diagnostics.")
        Code.USB_DISCONNECTED, Code.SESSION_CHANGED -> Notice("Camera disconnected; capture cancelled.", "Reconnect and wait for fresh frames.")
        Code.FRAME_FORMAT_UNSUPPORTED -> Notice("$which preview encoding is unsupported.", "Check encoding and dimensions in Diagnostics.")
        Code.FRAME_DECODE_FAILED -> Notice("$which frame could not be decoded.", "Check the decode result and byte count in Diagnostics.")
        Code.STREAM_STALLED -> Notice("$which preview stopped updating.", "Check the connection and last-frame age.")
        Code.PREVIEW_RENDER_FAILED -> Notice("$which frames are decoding, but preview is not rendering.", "Check the received, decoded and displayed counters.")
        Code.PAIR_UNAVAILABLE -> Notice("A fresh thermal and visible pair is unavailable.", "Wait until both feeds update.")
        Code.PAIR_TOO_FAR_APART -> Notice("Thermal and visible frames are too far apart.", "Wait for the measured offset to return within the limit.")
        Code.CAPTURE_WRITE_FAILED -> Notice("Capture could not be saved.", "Check the failed write in Diagnostics and retry.")
        Code.UNEXPECTED_FAILURE -> Notice("The operation failed unexpectedly.", "Check the stage and report ID in Diagnostics.")
        Code.THERMAL_RENDERED_ONLY -> Notice("Rendered thermal image. Calibrated temperatures are unverified.")
        Code.UVC_FIRST_FRAME -> Notice("A valid decoded UVC callback frame arrived.")
        Code.MSX_MODE_ACTIVE -> Notice("MSX composite active.", "Use separate source modes for paired capture.")
        Code.PHONE_CAMERA_PERMISSION_REQUIRED -> Notice("Android Camera permission is required for rear RGB and USB camera access.", "Grant CAMERA access; the app will then retry USB discovery and request the E8 access it needs.")
        Code.PHONE_CAMERA_START_FAILED -> Notice("The Android rear camera did not start.", "Check CameraX diagnostics and retry.")
        Code.PHONE_STILL_CAPTURE_FAILED -> Notice("The Android rear camera still could not be captured.", "Wait for the RGB camera to become ready and retry.")
    }
}

internal fun SourceMode.label(): String = when (this) {
    SourceMode.SIMULATED -> "Simulated E8"
    SourceMode.REPLAY -> "Replay"
    SourceMode.USB -> "E8 USB"
}
internal fun Feed.label(): String = when (this) {
    Feed.THERMAL -> "Thermal"
    Feed.VISIBLE -> "Visible RGB"
    Feed.MSX -> "MSX composite"
}
