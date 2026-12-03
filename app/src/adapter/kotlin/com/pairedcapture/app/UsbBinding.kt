package com.pairedcapture.app

import android.content.Context
import android.graphics.ImageFormat as AndroidImageFormat
import android.hardware.usb.UsbDevice
import android.os.SystemClock
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IDeviceConnectCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.usb.USBMonitor
import com.streaming.capture.api.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal fun createUsbSource(context: Context): E8Source = AusbcE8Source(context)

/** AUSBC is the sole USB owner: it handles discovery, permission, UVC negotiation and native streaming. */
private class AusbcE8Source(context: Context) : E8Source, SourceDiagnostics, PhoneCameraSession, SourceShutdown {
    private val appContext = context.applicationContext
    private val lastPhoneAnalysisFailure = AtomicLong(0L)
    private val phone = PhoneCameraRgbSource(appContext) { error ->
        val now = SystemClock.elapsedRealtime()
        val previous = lastPhoneAnalysisFailure.get()
        if (now - previous >= 5_000 && lastPhoneAnalysisFailure.compareAndSet(previous, now)) {
            emit(Stage.STREAMING, Code.FRAME_FORMAT_UNSUPPORTED,
                "CameraX analysis frame rejected: ${error.message ?: error.javaClass.simpleName}", Feed.VISIBLE)
        }
    }
    private val mutableState = MutableStateFlow(E8State(SourceMode.USB, usb = UsbInfo(adapter = "AUSBC / libuvc")))
    override val state = mutableState.asStateFlow()
    private val diagnostics = MutableSharedFlow<DiagnosticEvent>(extraBufferCapacity = 32)
    override val events = diagnostics.asSharedFlow()
    private val thermalFrames = MutableSharedFlow<PreviewFrame>(extraBufferCapacity = 4)
    private val visibleFrames = phone.frames.onEach { frame ->
        if (frame.session == session && !stopped) {
            publishState(Stage.STREAMING, capabilities = state.value.capabilities.copy(visibleLive = true,
                observedModes = state.value.capabilities.observedModes + "Android rear CameraX live preview"))
        }
    }
    override val thermalPreview = thermalFrames.asSharedFlow()
    override val visiblePreview = visibleFrames
    private val generation = AtomicLong(0L)
    private val callbackGate = UvcCallbackGate()
    private val sequence = AtomicLong(0L)
    @Volatile private var session: String? = null
    @Volatile private var latestThermal: PreviewFrame? = null
    @Volatile private var activeDeviceId: Int? = null
    @Volatile private var camera: MultiCameraClient.ICamera? = null
    @Volatile private var opened = false
    @Volatile private var stopped = false
    @Volatile private var thermalProvenanceReported = false
    private var openedSignal = CompletableDeferred<Boolean>()
    private val stateCallback = object : ICameraStateCallBack {
        override fun onCameraState(self: MultiCameraClient.ICamera, code: ICameraStateCallBack.State, msg: String?) {
            if (self !== camera || stopped) return
            when (code) {
                ICameraStateCallBack.State.OPENED -> {
                    opened = true
                    callbackGate.opened(session, generation.get())
                    openedSignal.complete(true)
                    val request = self.getCameraRequest()
                    val sizes = self.getAllPreviewSizes().map { "UVC supported size ${it.width}x${it.height}" }
                    publishState(Stage.STREAMING, capabilities = state.value.capabilities.copy(
                        thermalLive = true,
                        observedModes = listOf("AUSBC callback NV21 ${request?.previewWidth}x${request?.previewHeight}; requested UVC MJPEG") + sizes
                    ))
                }
                ICameraStateCallBack.State.CLOSED -> {
                    opened = false
                    callbackGate.stopped(session, generation.get())
                }
                ICameraStateCallBack.State.ERROR -> {
                    opened = false
                    callbackGate.stopped(session, generation.get())
                    openedSignal.complete(false)
                    emit(Stage.START, Code.STREAM_START_FAILED, msg ?: "AUSBC camera open failed")
                }
            }
        }
    }
    private val deviceCallback = object : IDeviceConnectCallBack {
        override fun onAttachDev(device: UsbDevice?) {
            val selected = device?.takeIf(::isVideoDevice) ?: return
            publishState(Stage.PERMISSION, usb = state.value.usb.copy(
                vendorId = selected.vendorId, productId = selected.productId,
                inventory = listOf("${selected.deviceName}; VID 0x${selected.vendorId.toString(16)} PID 0x${selected.productId.toString(16)}")
            ), permission = "Requesting AUSBC permission")
            client.requestPermission(selected)
        }
        override fun onDetachDec(device: UsbDevice?) {
            if (device?.deviceId == activeDeviceId) {
                camera?.closeCamera()
                camera = null
                activeDeviceId = null
                opened = false
                callbackGate.invalidate()
                latestThermal = null
                emit(Stage.DISCONNECTED, Code.USB_DISCONNECTED, "UVC device detached")
                publishState(Stage.DISCONNECTED, session = null, capabilities = Capabilities())
            }
        }
        override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            val selected = device?.takeIf(::isVideoDevice) ?: return
            if (camera != null && selected.deviceId != activeDeviceId) return
            val instance = CameraUVC(appContext, selected)
            activeDeviceId = selected.deviceId
            camera = instance
            openedSignal = CompletableDeferred()
            instance.setUsbControlBlock(ctrlBlock)
            instance.setCameraStateCallBack(stateCallback)
            val callbackGeneration = generation.get()
            val callbackSession = session
            instance.addPreviewDataCallBack(createThermalCallback(callbackGeneration, callbackSession))
            publishState(Stage.NEGOTIATION, usb = state.value.usb.copy(
                vendorId = selected.vendorId, productId = selected.productId, permission = "Granted",
                interfaces = (0 until selected.interfaceCount).map { index ->
                    val usbInterface = selected.getInterface(index)
                    "#${usbInterface.id}; class ${usbInterface.interfaceClass}; subclass ${usbInterface.interfaceSubclass}"
                }
            ))
            // The library enumerates formats/sizes, negotiates a UVC mode and starts native libuvc streaming.
            instance.openCamera(null, CameraRequest.Builder().setPreviewWidth(640).setPreviewHeight(480)
                .setPreviewFormat(CameraRequest.PreviewFormat.FORMAT_MJPEG)
                .setRawPreviewData(true).setAudioSource(CameraRequest.AudioSource.NONE).create())
        }
        override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            if (device?.deviceId == activeDeviceId) onDetachDec(device)
        }
        override fun onCancelDev(device: UsbDevice?) {
            if (device?.deviceId == activeDeviceId || activeDeviceId == null) {
                emit(Stage.PERMISSION, Code.USB_PERMISSION_DENIED, "AUSBC USB permission request was cancelled")
            }
        }
    }
    private val client: MultiCameraClient = MultiCameraClient(appContext, deviceCallback)
    private fun createThermalCallback(callbackGeneration: Long, callbackSession: String?): IPreviewDataCallBack = object : IPreviewDataCallBack {
        override fun onPreviewData(data: ByteArray?, width: Int, height: Int, format: IPreviewDataCallBack.DataFormat) {
            val activeSession = callbackSession ?: return
            if (stopped || !callbackGate.accepts(activeSession, callbackGeneration) || session != activeSession) return
            if (width <= 0 || height <= 0 || data == null || data.isEmpty()) {
                emit(Stage.STREAMING, Code.FRAME_FORMAT_UNSUPPORTED, "AUSBC returned an empty or dimensionless callback frame")
                return
            }
            val payload = data
            if (format != IPreviewDataCallBack.DataFormat.NV21 || payload.size != width * height * 3 / 2) {
                emit(Stage.STREAMING, Code.FRAME_FORMAT_UNSUPPORTED,
                    "AUSBC callback format=$format dimensions=${width}x$height bytes=${payload.size}")
                return
            }
            val frame = PreviewFrame(OwnedBytes(payload), Feed.THERMAL,
                ImageFormat("NV21", width, height, 0),
                FrameTiming(SystemClock.elapsedRealtimeNanos(), ANDROID_ARRIVAL_CLOCK), activeSession,
                sequence.incrementAndGet(), PhysicalSourceId.FLIR_E8_THERMAL_UVC, callbackGeneration,
                AcquisitionType.UVC_CALLBACK_PAYLOAD)
            if (!thermalProvenanceReported) {
                thermalProvenanceReported = true
                emit(Stage.STREAMING, Code.THERMAL_RENDERED_ONLY,
                    "AUSBC delivered decoded NV21 UVC callback bytes; radiometric samples and calibrated temperatures are not established")
            }
            latestThermal = frame
            thermalFrames.tryEmit(frame)
        }
    }

    override suspend fun connect() {
        stopped = false
        val activeSession = "capture-${UUID.randomUUID()}"
        session = activeSession
        val activeGeneration = generation.incrementAndGet()
        callbackGate.begin(activeSession, activeGeneration)
        latestThermal = null
        thermalProvenanceReported = false
        opened = false
        mutableState.value = E8State(SourceMode.USB, Stage.ENUMERATION, activeSession,
            Capabilities(pairedStill = false), state.value.usb.copy(adapter = "AUSBC / libuvc"))
        client.register()
        val devices = client.getDeviceList().orEmpty()
        val existing = devices.firstOrNull(::isVideoDevice)
        if (existing != null) deviceCallback.onAttachDev(existing)
        else if (devices.isEmpty()) emit(Stage.ENUMERATION, Code.USB_NO_DEVICE, "Android detected no USB devices")
        else emit(Stage.ENUMERATION, Code.USB_DEVICE_UNRECOGNIZED,
            "USB devices are present but none exposes a UVC Video interface")
        if (phone.hasCameraPermission()) startPhoneCamera(activeSession)
        else emit(Stage.PERMISSION, Code.PHONE_CAMERA_PERMISSION_REQUIRED, "Grant camera permission to start the Android rear RGB source")
    }

    override suspend fun startPhoneCamera(sessionId: String) {
        if (sessionId != session) return
        try {
            phone.start(sessionId)
        } catch (e: SecurityException) {
            emit(Stage.PERMISSION, Code.PHONE_CAMERA_PERMISSION_REQUIRED, e.message ?: "CAMERA permission is required")
        } catch (e: Exception) {
            emit(Stage.START, Code.PHONE_CAMERA_START_FAILED, "${e.javaClass.simpleName}: ${e.message ?: "CameraX failed"}")
        }
    }

    override suspend fun stopPhoneCamera() = phone.stop()

    override suspend fun capturePair(): CapturePair {
        val activeSession = session ?: throw captureError(Code.SESSION_CHANGED, "No active application session")
        val activeCamera = camera ?: throw captureError(Code.PAIR_UNAVAILABLE, "UVC camera is not connected")
        if (!opened || !activeCamera.isCameraOpened()) throw captureError(Code.PAIR_UNAVAILABLE, "UVC stream is not ready")
        if (latestThermal == null) throw captureError(Code.PAIR_UNAVAILABLE, "No UVC thermal callback frame is available")
        val requestId = UUID.randomUUID().toString()
        val visible = try { phone.captureStillFrame(activeSession) }
        catch (e: Exception) { throw CaptureException(DiagnosticEvent(Stage.CAPTURE, Code.PHONE_STILL_CAPTURE_FAILED,
            activeSession, null, "CameraX still capture failed: ${e.message ?: e.javaClass.simpleName}"), e) }
        val thermal = latestThermal ?: throw captureError(Code.PAIR_UNAVAILABLE, "No UVC thermal callback frame is available")
        if (session != activeSession || visible.session != activeSession || thermal.session != activeSession ||
            thermal.sourceGeneration != generation.get() || !phone.isCurrent(visible))
            throw captureError(Code.SESSION_CHANGED, "A source generation ended during capture")
        val capturedAt = SystemClock.elapsedRealtimeNanos()
        val thermalAge = thermal.timing.ageAt(capturedAt) ?: throw captureError(Code.PAIR_UNAVAILABLE, "UVC frame clock is invalid")
        val visibleAge = visible.timing.ageAt(capturedAt) ?: throw captureError(Code.PAIR_UNAVAILABLE, "CameraX still clock is invalid")
        if (thermalAge > 600_000_000L || visibleAge > 600_000_000L)
            throw captureError(Code.PAIR_UNAVAILABLE, "A source image is older than 600 ms")
        val offset = kotlin.math.abs(thermalAge - visibleAge)
        if (offset > 100_000_000L) throw captureError(Code.PAIR_TOO_FAR_APART, "Frame arrival times differ by ${offset / 1_000_000} ms")
        return CapturePair(thermal.original("AUSBC decoded UVC callback - NV21"),
            visible.original("CameraX ImageCapture - JPEG", AcquisitionType.CAMERAX_STILL), activeSession,
            java.time.Instant.now(), PairMethod.NEAREST_FRESH, offset, thermalAge, visibleAge,
            captureRequestId = requestId)
    }

    override suspend fun disconnect() {
        stopped = true
        generation.incrementAndGet()
        callbackGate.invalidate()
        session = null
        latestThermal = null
        phone.stop()
        camera?.closeCamera()
        camera = null
        activeDeviceId = null
        opened = false
        client.unRegister()
        mutableState.value = E8State(SourceMode.USB, usb = state.value.usb.copy(permission = "Unknown"))
    }

    override fun shutdown() {
        phone.shutdown()
        client.destroy()
    }

    private fun isVideoDevice(device: UsbDevice): Boolean =
        (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == 14 }

    private fun publishState(stage: Stage, session: String? = this.session,
        capabilities: Capabilities = state.value.capabilities, usb: UsbInfo = state.value.usb, permission: String? = usb.permission) {
        mutableState.value = E8State(SourceMode.USB, stage, session, capabilities, usb.copy(permission = permission))
    }

    private fun emit(stage: Stage, code: Code, detail: String, feed: Feed = Feed.THERMAL) {
        diagnostics.tryEmit(DiagnosticEvent(stage, code, session, null, detail, feed))
    }

    private fun captureError(code: Code, message: String) = CaptureException(
        DiagnosticEvent(Stage.CAPTURE, code, session, null, message))
}
