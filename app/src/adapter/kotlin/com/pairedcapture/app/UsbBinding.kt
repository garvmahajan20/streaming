package com.pairedcapture.app

import android.content.Context
import android.os.SystemClock
import com.streaming.capture.api.*
import com.streaming.flir.e8.E8SourceImpl
import com.streaming.flir.e8.diagnostics.DiagnosticSource
import com.streaming.flir.e8.diagnostics.DiagnosticStage
import com.streaming.flir.e8.diagnostics.E8DiagnosticEvent
import com.streaming.flir.e8.diagnostics.E8DiagnosticSink
import com.streaming.flir.e8.diagnostics.InMemoryDiagnosticSink
import com.streaming.flir.e8.protocol.E8Capabilities
import com.streaming.flir.e8.protocol.E8ProtocolAdapter
import com.streaming.flir.e8.protocol.FlirUsbProtocolRouter
import com.streaming.flir.e8.protocol.ProtocolNegotiationResult
import com.streaming.flir.e8.session.MonotonicClock
import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.usb.UsbTransport
import com.streaming.flir.e8.usb.UsbPermissionResult
import com.streaming.flir.e8.usb.AndroidUsbTransport
import com.streaming.flir.e8.usb.UsbConnection
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal fun createUsbSource(context: Context): E8Source {
    val vendor = BuildConfig.FLIR_E8_VENDOR_ID.takeIf { it >= 0 }
    val product = BuildConfig.FLIR_E8_PRODUCT_ID.takeIf { it >= 0 }
    val protocol = FlirUsbProtocolRouter(vendor, product)
    return UsbSource(context, protocol)
}

/** Relays the adapter's observed state and diagnostics to the app's full capture model. */
private class UsbSource(context: Context, protocol: E8ProtocolAdapter) : E8Source, SourceDiagnostics {
    private val disconnected = E8State(SourceMode.USB, usb = UsbInfo(adapter = "FLIR E8 USB"))
    private val status = MutableStateFlow(disconnected)
    override val state = status.asStateFlow()
    private val diagnosticEvents = MutableSharedFlow<DiagnosticEvent>(extraBufferCapacity = 64)
    override val events = diagnosticEvents.asSharedFlow()
    private val retired = LinkedHashSet<String>()
    @Volatile private var captureFailure: DiagnosticEvent? = null

    @Volatile private var permissionRequestFailed = false
    private val transport = AndroidUsbTransport(context)
    private val adapter = E8SourceImpl(
        usbTransport = object : UsbTransport by transport {
            override fun enumerateDevices(): List<UsbDeviceInfo> {
                val devices = transport.enumerateDevices()
                val inventory = devices.map(UsbDiscoveryReport::describeDevice)
                status.update { it.copy(usb = it.usb.copy(inventory = inventory)) }
                return devices
            }

            override fun openDevice(device: UsbDeviceInfo): UsbConnection? {
                status.update { it.copy(stage = Stage.OPEN, usb = it.usb.copy(
                    vendorId = device.vendorId, productId = device.productId, permission = "Granted"
                )) }
                return transport.openDevice(device)
            }

            override suspend fun requestPermission(device: UsbDeviceInfo): UsbPermissionResult {
                val result = transport.requestPermission(device)
                permissionRequestFailed = result is UsbPermissionResult.Error
                return result
            }
        },
        protocolAdapter = object : E8ProtocolAdapter by protocol {
            override suspend fun negotiateCapabilities(
                connection: UsbConnection,
                claimedInterface: UsbInterfaceInfo
            ): ProtocolNegotiationResult {
                status.update { it.copy(stage = Stage.NEGOTIATION) }
                val result = protocol.negotiateCapabilities(connection, claimedInterface)
                if (result is ProtocolNegotiationResult.Supported) {
                    status.update { it.copy(stage = Stage.START, capabilities = result.capabilities.model()) }
                }
                return result
            }
        },
        diagnosticSink = object : E8DiagnosticSink {
            private val stored = InMemoryDiagnosticSink()
            override val events = stored.events
            override fun emit(event: E8DiagnosticEvent) {
                stored.emit(event)
                translate(event)
            }
        },
        clock = MonotonicClock { SystemClock.elapsedRealtimeNanos() }
    )
    private val phoneRgb = PhoneCameraRgbSource(context)
    override val thermalPreview = adapter.thermalPreview.filter(::currentFrame)
    override val visiblePreview = phoneRgb.frames.filter(::currentFrame)

    override suspend fun connect() {
        permissionRequestFailed = false
        status.value = disconnected.copy(stage = Stage.ENUMERATION)
        val sessionId = status.value.session ?: "usb-${System.nanoTime()}"
        phoneRgb.start(sessionId)
        withContext(Dispatchers.IO) { adapter.connect() }
        if (adapter.state.value is E8State.Error) {
            phoneRgb.stop()
            retire()
        }
    }

    override suspend fun disconnect() {
        retire()
        phoneRgb.stop()
        withContext(Dispatchers.IO) { adapter.disconnect() }
        status.value = disconnected
    }

    override suspend fun capturePair(): CapturePair {
        captureFailure = null
        return try {
            withContext(Dispatchers.IO) { adapter.capturePair() }
        } catch (e: IllegalStateException) {
            val event = captureFailure ?: DiagnosticEvent(Stage.CAPTURE, Code.PAIR_UNAVAILABLE,
                state.value.session, null, e.message ?: "Adapter did not provide a paired still")
            throw CaptureException(event, e)
        }
    }

    private fun currentFrame(frame: PreviewFrame): Boolean = synchronized(retired) {
        val current = status.value
        if (adapter.state.value != E8State.Streaming || frame.session in retired ||
            current.session?.let { it != frame.session } == true
        ) return@synchronized false
        status.update { it.copy(stage = Stage.STREAMING, session = frame.session) }
        true
    }

    private fun retire() = synchronized(retired) {
        status.value.session?.let(retired::add)
        if (retired.size > 64) retired.remove(retired.first())
        status.update { it.copy(session = null, capabilities = Capabilities()) }
    }

    private fun translate(event: E8DiagnosticEvent) {
        val stage = when (event.stage) {
            DiagnosticStage.HOST_CHECK, DiagnosticStage.ENUMERATION, DiagnosticStage.DEVICE_INSPECTION -> Stage.ENUMERATION
            DiagnosticStage.PERMISSION -> Stage.PERMISSION
            DiagnosticStage.OPEN -> Stage.OPEN
            DiagnosticStage.INTERFACE_CLAIM -> Stage.CLAIM
            DiagnosticStage.CAPABILITY_NEGOTIATION -> Stage.NEGOTIATION
            DiagnosticStage.STREAM_START -> Stage.START
            DiagnosticStage.STREAM_READ, DiagnosticStage.FRAME_DECODE -> Stage.STREAMING
            DiagnosticStage.PAIR_CAPTURE -> Stage.CAPTURE
            DiagnosticStage.DISCONNECT, DiagnosticStage.SESSION -> Stage.DISCONNECTED
        }
        val code = if (event.code.name == "USB_PERMISSION_DENIED" && permissionRequestFailed)
            Code.USB_PERMISSION_REQUEST_FAILED else Code.valueOf(event.code.name)
        val source = when (event.source) {
            DiagnosticSource.THERMAL_STREAM -> Feed.THERMAL
            DiagnosticSource.VISIBLE_STREAM -> Feed.VISIBLE
            else -> null
        }
        val cause = event.cause?.let { " · ${it.javaClass.simpleName} · ${it.message ?: "unknown result"}" }.orEmpty()
        val diagnostic = DiagnosticEvent(stage, code, event.sessionId, event.elapsedMs * 1_000_000L, event.message + cause, source)
        val translated = event.cause?.let { diagnostic.withTrace(it) } ?: diagnostic
        synchronized(retired) {
            if (event.sessionId in retired && code != Code.USB_DISCONNECTED && code != Code.SESSION_CHANGED) return
            status.update { current ->
                val usb = event.usbContext
                val interfaces = usb?.interfaceId?.let {
                    listOf("#$it · class ${usb.interfaceClass} · subclass ${usb.interfaceSubclass} · protocol ${usb.interfaceProtocol}")
                } ?: current.usb.interfaces
                val permission = when (code) {
                    Code.USB_PERMISSION_PENDING -> "Pending"
                    Code.USB_PERMISSION_DENIED -> "Denied"
                    Code.USB_PERMISSION_REQUEST_FAILED -> "Unknown (request failed)"
                    Code.USB_OPEN_FAILED, Code.USB_CLAIM_FAILED, Code.STREAM_MODE_UNAVAILABLE -> "Granted"
                    else -> current.usb.permission
                }
                current.copy(
                    stage = if (stage == Stage.CAPTURE) current.stage else stage,
                    session = current.session ?: event.sessionId?.takeUnless { it in retired },
                    usb = current.usb.copy(vendorId = usb?.vendorId ?: current.usb.vendorId,
                        productId = usb?.productId ?: current.usb.productId, interfaces = interfaces,
                        permission = permission)
                )
            }
            if (stage == Stage.CAPTURE) captureFailure = translated
            if (code in listOf(Code.SESSION_CHANGED, Code.USB_DISCONNECTED, Code.STREAM_STALLED,
                    Code.STREAM_FIRST_FRAME_TIMEOUT, Code.FRAME_DECODE_FAILED, Code.FRAME_FORMAT_UNSUPPORTED)
            ) retire()
        }
        diagnosticEvents.tryEmit(translated)
    }

    private fun E8Capabilities.model() = Capabilities(
        supportsThermalLive, supportsVisibleLive, supportsPairedStill,
        buildList {
            if (supportsThermalLive) add("Thermal live · ${thermalEncoding ?: "unknown"}")
            if (supportsVisibleLive) add("Visible RGB live · ${visibleEncoding ?: "unknown"}")
            if (supportsPairedStill) add("Device-associated paired still")
            if (supportsRadiometricData) add("Radiometric data")
        }
    )
}
