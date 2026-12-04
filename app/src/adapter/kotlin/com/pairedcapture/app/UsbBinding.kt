package com.pairedcapture.app

import android.graphics.Rect
import android.graphics.YuvImage
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.app.PendingIntent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IDeviceConnectCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.usb.USBMonitor
import com.streaming.capture.api.*
import java.util.UUID
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun createUsbSource(context: Context): E8Source = AusbcE8Source(context)
private const val UVC_FIRST_FRAME_TIMEOUT_MILLIS = 8_000L

/** AUSBC is the sole USB owner: it handles discovery, permission, UVC negotiation and native streaming. */
private class AusbcE8Source(context: Context) : E8Source, SourceDiagnostics, PhoneCameraSession, SourceShutdown,
    DiagnosticPreflight, CapturePairCurrentness, UsbForegroundSession, UsbAttachSession {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val configuredVendor = BuildConfig.FLIR_E8_VENDOR_ID
    private val configuredProduct = BuildConfig.FLIR_E8_PRODUCT_ID
    private data class PendingConnection(val session: String, val generation: Long, val deviceId: Int,
        val requestedAtElapsedMillis: Long)
    private val pendingConnections = java.util.concurrent.ConcurrentHashMap<Int, PendingConnection>()
    private val permissionAttempts = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private val deniedPermissionDevices = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val usbPermissionAction = "${appContext.packageName}.USB_PERMISSION.${UUID.randomUUID()}"
    @Volatile private var permissionReceiverRegistered = false
    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != usbPermissionAction) return
            val device = usbDeviceFromPermissionIntent(intent)
            val id = device?.deviceId ?: return
            val pending = pendingConnections[id] ?: return
            if (pending.session != session || pending.generation != generation.get() || stopped) return
            if (!intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || !usbManager.hasPermission(device)) {
                pendingConnections.remove(id, pending)
                callbackDeduplicator.clear(id)
                deniedPermissionDevices.add(id)
                publishState(Stage.PERMISSION, usb = state.value.usb.copy(permission = "Denied"))
                emit(Stage.PERMISSION, Code.USB_PERMISSION_DENIED,
                    "Android USB access was denied for UVC device $id. Allow the USB prompt, then use Retry.")
                return
            }
            // AUSBC remains the sole UVC owner. Since Android has granted access, AUSBC takes its
            // direct hasPermission path and creates the control block without its API-34 immutable PI.
            try {
                client.requestPermission(device)
            } catch (error: Exception) {
                pendingConnections.remove(id, pending)
                callbackDeduplicator.clear(id)
                emit(Stage.PERMISSION, Code.USB_PERMISSION_REQUEST_FAILED,
                    "AUSBC could not continue after Android granted USB access: ${error.message ?: error.javaClass.simpleName}", cause = error)
            }
        }
    }
    private val callbackDeduplicator = UsbCallbackDeduplicator()
    private val connectionHandler = Handler(Looper.getMainLooper())
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var automaticFrameRecoveries = 0
    private var scheduledSelection: Runnable? = null
    @Volatile private var healthPoll: Runnable? = null
    @Volatile private var lastNoDeviceDiagnosticMillis = -15_000L
    @Volatile private var firstFrameTimeout: Runnable? = null
    private var openTimeout: Runnable? = null
    @Volatile private var candidateInventory: List<String> = emptyList()
    private val lastPhoneAnalysisFailure = AtomicLong(0L)
    private val phone = PhoneCameraRgbSource(appContext) { error ->
        val now = SystemClock.elapsedRealtime()
        val previous = lastPhoneAnalysisFailure.get()
        if (now - previous >= 5_000 && lastPhoneAnalysisFailure.compareAndSet(previous, now)) {
            emit(Stage.STREAMING, Code.FRAME_FORMAT_UNSUPPORTED,
                "CameraX analysis frame rejected: ${error.message ?: error.javaClass.simpleName}", Feed.VISIBLE, error)
        }
    }
    private val mutableState = MutableStateFlow(E8State(SourceMode.USB, usb = UsbInfo(adapter = "AUSBC / libuvc")))
    override val state = mutableState.asStateFlow()
    private val diagnostics = MutableSharedFlow<DiagnosticEvent>(extraBufferCapacity = 32)
    override val events = diagnostics.asSharedFlow()
    private val thermalFrames = MutableSharedFlow<PreviewFrame>(extraBufferCapacity = 4)
    private val visibleFrames = phone.frames.onEach { frame ->
        val currentState = state.value
        if (frame.session == session && !stopped && !currentState.capabilities.visibleLive) {
            val capabilities = currentState.capabilities.copy(visibleLive = true,
                observedModes = currentState.capabilities.observedModes + "Android rear CameraX live preview")
            val stage = if (capabilities.thermalLive) Stage.STREAMING else currentState.stage
            publishState(stage, capabilities = capabilities)
        }
    }
    private var phonePreviewTimeout: Runnable? = null
    override val thermalPreview = thermalFrames.asSharedFlow()
    override val visiblePreview = visibleFrames
    private val generation = AtomicLong(0L)
    private val resumeInProgress = java.util.concurrent.atomic.AtomicBoolean(false)
    private val callbackGate = UvcCallbackGate()
    private val sequence = AtomicLong(0L)
    @Volatile private var session: String? = null
    @Volatile private var latestThermal: PreviewFrame? = null
    @Volatile private var activeDeviceId: Int? = null
    @Volatile private var selectedDeviceId: Int? = null
    @Volatile private var attachIntentDevice: UsbDevice? = null
    @Volatile private var camera: MultiCameraClient.ICamera? = null
    @Volatile private var opened = false
    @Volatile private var stopped = false
    @Volatile private var thermalProvenanceReported = false
    @Volatile private var connectionStartedNanos: Long = 0L
    @Volatile private var streamReadiness: UvcStreamReadiness? = null
    @Volatile private var requestedMode = UvcPreviewMode("MJPEG", 640, 480)
    @Volatile private var modeEvidence = ""
    private fun createCameraStateCallback(
        expectedCamera: MultiCameraClient.ICamera,
        expectedDeviceId: Int,
        callbackSession: String,
        callbackGeneration: Long
    ) = object : ICameraStateCallBack {
        override fun onCameraState(self: MultiCameraClient.ICamera, code: ICameraStateCallBack.State, msg: String?) {
            if (self !== expectedCamera || camera !== expectedCamera || stopped ||
                session != callbackSession || generation.get() != callbackGeneration || activeDeviceId != expectedDeviceId) return
            openTimeout?.let(connectionHandler::removeCallbacks)
            openTimeout = null
            when (code) {
                ICameraStateCallBack.State.OPENED -> {
                    opened = true
                    callbackGate.opened(callbackSession, callbackGeneration)
                    val sizes = self.getAllPreviewSizes().map { "UVC supported size ${it.width}x${it.height}" }
                    publishState(Stage.OPEN, capabilities = state.value.capabilities.copy(thermalLive = false,
                        observedModes = listOf("UVC opened; awaiting valid NV21 callback; requested $requestedMode", modeEvidence) + sizes))
                    firstFrameTimeout?.let(connectionHandler::removeCallbacks)
                    val timeout = Runnable {
                        if (camera === expectedCamera && session == callbackSession && generation.get() == callbackGeneration &&
                            streamReadiness?.firstFrame == null) {
                            firstFrameTimeout = null
                            emit(Stage.START, Code.STREAM_FIRST_FRAME_TIMEOUT,
                                "AUSBC opened but no valid NV21 frame arrived within ${UVC_FIRST_FRAME_TIMEOUT_MILLIS} ms. Requested $requestedMode. $modeEvidence")
                            val selected = selectedDeviceId?.let { id -> enumerateDevices().firstOrNull { it.deviceId == id } }
                            if (selected?.let(usbManager::hasPermission) == true &&
                                UsbResumePolicy.mayRetryFirstFrame(automaticFrameRecoveries)) {
                                automaticFrameRecoveries++
                                recoveryScope.launch {
                                    delay(250L)
                                    if (!stopped && session == callbackSession && generation.get() == callbackGeneration &&
                                        camera === expectedCamera && streamReadiness?.firstFrame == null) {
                                        emit(Stage.START, Code.STREAM_START_FAILED,
                                            "Retrying USB stream startup automatically (${automaticFrameRecoveries}/${UsbResumePolicy.MAX_AUTOMATIC_FRAME_RECOVERIES}).")
                                        resumeUsbConnection()
                                    }
                                }
                            }
                        }
                    }
                    firstFrameTimeout = timeout
                    connectionHandler.postDelayed(timeout, UVC_FIRST_FRAME_TIMEOUT_MILLIS)
                }
                ICameraStateCallBack.State.CLOSED -> {
                    // A UVC stream can close without a reliable USB detach callback. Release
                    // every reference that would otherwise make discovery think this camera
                    // is still active when the OTG device is re-attached.
                    opened = false
                    latestThermal = null
                    streamReadiness = null
                    callbackDeduplicator.finishConnection(expectedDeviceId)
                    firstFrameTimeout?.let(connectionHandler::removeCallbacks)
                    firstFrameTimeout = null
                    openTimeout?.let(connectionHandler::removeCallbacks)
                    openTimeout = null
                    callbackGate.stopped(callbackSession, callbackGeneration)
                    if (camera === expectedCamera && activeDeviceId == expectedDeviceId) {
                        camera = null
                        activeDeviceId = null
                        latestThermal = null
                        streamReadiness = null
                        generation.incrementAndGet()
                    }
                    publishState(Stage.DISCONNECTED, capabilities = state.value.capabilities.copy(thermalLive = false))
                    scheduleDeviceSelection(750L)
                }
                ICameraStateCallBack.State.ERROR -> {
                    opened = false
                    latestThermal = null
                    streamReadiness = null
                    callbackDeduplicator.finishConnection(expectedDeviceId)
                    firstFrameTimeout?.let(connectionHandler::removeCallbacks)
                    firstFrameTimeout = null
                    openTimeout?.let(connectionHandler::removeCallbacks)
                    openTimeout = null
                    callbackGate.stopped(callbackSession, callbackGeneration)
                    val failedCamera = expectedCamera
                    if (camera === expectedCamera && activeDeviceId == expectedDeviceId) {
                        camera = null
                        activeDeviceId = null
                        latestThermal = null
                        streamReadiness = null
                        generation.incrementAndGet()
                    }
                    emit(Stage.START, Code.STREAM_START_FAILED, msg ?: "AUSBC camera open failed")
                    // Close the failed native camera outside its state callback, then retry
                    // discovery after libuvc has had time to release the USB interface.
                    connectionHandler.postDelayed({
                        try { failedCamera.closeCamera() } catch (_: Exception) { }
                        scheduleDeviceSelection(750L)
                    }, 250L)
                }
            }
        }
    }
    private val deviceCallback = object : IDeviceConnectCallBack {
        override fun onAttachDev(device: UsbDevice?) {
            if (device == null || stopped) return
            scheduleDeviceSelection()
        }
        override fun onDetachDec(device: UsbDevice?) {
            val id = device?.deviceId ?: return
            if (attachIntentDevice?.deviceId == id) attachIntentDevice = null
            callbackDeduplicator.clear(id)
            pendingConnections.remove(id)
            permissionAttempts.remove(id)
            deniedPermissionDevices.remove(id)
            if (selectedDeviceId == id) selectedDeviceId = null
            if (id == activeDeviceId) {
                val oldCamera = camera
                generation.incrementAndGet()
                camera = null
                activeDeviceId = null
                opened = false
                firstFrameTimeout?.let(connectionHandler::removeCallbacks)
                firstFrameTimeout = null
                callbackGate.invalidate()
                streamReadiness = null
                latestThermal = null
                oldCamera?.closeCamera()
                emit(Stage.DISCONNECTED, Code.USB_DISCONNECTED, "UVC device detached")
                publishState(Stage.DISCONNECTED, capabilities = state.value.capabilities.copy(thermalLive = false),
                    usb = state.value.usb.copy(selectedDeviceId = selectedDeviceId, permission = "Unknown"))
            }
            if (!stopped && session != null) scheduleDeviceSelection(500L)
        }
        override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            val selected = device?.takeIf(::isVideoDevice) ?: return
            val pending = pendingConnections.remove(selected.deviceId) ?: return
            callbackDeduplicator.permissionResolved(selected.deviceId)
            if (pending.session != session || pending.generation != generation.get() ||
                selected.deviceId != selectedDeviceId || selected.deviceId != pending.deviceId) return
            permissionAttempts.remove(selected.deviceId)
            deniedPermissionDevices.remove(selected.deviceId)
            if (camera != null || !callbackDeduplicator.beginConnection(selected.deviceId)) return
            try {
                callbackGate.begin(pending.session, pending.generation)
                val control = checkNotNull(ctrlBlock) { "Missing USB control block for device ${selected.deviceId}" }
                val modes = advertisedPreviewModes(control.rawDescriptors ?: byteArrayOf())
                val facilityE8 = selected.vendorId == 0x09cb && selected.productId == 0x1007
                val preferred = if (facilityE8) UvcPreviewMode("YUY2", 320, 240) else UvcPreviewMode("MJPEG", 640, 480)
                val compatible = modes.filter { it.encoding in setOf("YUY2", "YUYV", "MJPEG") }
                modeEvidence = if (modes.isEmpty()) "USB mode descriptors unavailable; trying $preferred"
                    else "Advertised UVC modes: ${modes.joinToString()}"
                if (modes.isNotEmpty() && compatible.isEmpty()) {
                    callbackDeduplicator.finishConnection(selected.deviceId)
                    emit(Stage.NEGOTIATION, Code.STREAM_MODE_UNAVAILABLE,
                        "$modeEvidence. This decoder requires YUY2/YUYV or MJPEG.")
                    return
                }
                requestedMode = compatible.firstOrNull { it == preferred }
                    ?: compatible.firstOrNull { it.width == preferred.width && it.height == preferred.height }
                    ?: compatible.firstOrNull() ?: preferred
                val instance = CameraUVC(appContext, selected)
                activeDeviceId = selected.deviceId
                camera = instance
                connectionStartedNanos = SystemClock.elapsedRealtimeNanos()
                streamReadiness = UvcStreamReadiness(connectionStartedNanos)
                instance.setUsbControlBlock(control)
                instance.setCameraStateCallBack(createCameraStateCallback(instance, selected.deviceId,
                    pending.session, pending.generation))
                instance.addPreviewDataCallBack(createThermalCallback(instance, selected.deviceId,
                    pending.generation, pending.session, checkNotNull(streamReadiness)))
                publishState(Stage.NEGOTIATION, usb = state.value.usb.copy(
                    vendorId = selected.vendorId, productId = selected.productId, permission = "Granted",
                    interfaces = (0 until selected.interfaceCount).map { index ->
                        val usbInterface = selected.getInterface(index)
                        "#${usbInterface.id}; class ${usbInterface.interfaceClass}; subclass ${usbInterface.interfaceSubclass}"
                    }
                ))
                // AUSBC/libuvc owns interface claim, negotiation and native stream lifecycle.
                val timeout = Runnable {
                    if (!stopped && camera === instance && generation.get() == pending.generation && !opened) {
                        openTimeout = null
                        emit(Stage.OPEN, Code.USB_OPEN_FAILED, "No AUSBC open-state callback within 10 seconds for device ${selected.deviceId}; requested $requestedMode. Retry the USB connection.")
                    }
                }
                openTimeout = timeout
                connectionHandler.postDelayed(timeout, 10_000L)
                instance.openCamera(null, CameraRequest.Builder().setPreviewWidth(requestedMode.width).setPreviewHeight(requestedMode.height)
                    .setPreviewFormat(if (requestedMode.encoding == "MJPEG") CameraRequest.PreviewFormat.FORMAT_MJPEG
                        else CameraRequest.PreviewFormat.FORMAT_YUYV)
                    .setRawPreviewData(true).setAudioSource(CameraRequest.AudioSource.NONE).create())
            } catch (error: Exception) {
                callbackDeduplicator.finishConnection(selected.deviceId)
                activeDeviceId = null
                camera = null
                emit(Stage.NEGOTIATION, Code.STREAM_START_FAILED, "Opening UVC device ${selected.deviceId} ($modeEvidence): ${error.message ?: error.javaClass.simpleName}", cause = error)
            }
        }
        override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            if (device?.deviceId != null) onDetachDec(device)
        }
        override fun onCancelDev(device: UsbDevice?) {
            val id = device?.deviceId ?: return
            val pending = pendingConnections.remove(id)
            callbackDeduplicator.permissionResolved(id)
            if (pending != null && pending.session == session && pending.generation == generation.get()) {
                deniedPermissionDevices.add(id)
                publishState(Stage.PERMISSION, permission = "Cancelled")
                emit(Stage.PERMISSION, Code.USB_PERMISSION_DENIED, "AUSBC permission request cancelled for USB device $id. Retry and respond to the Android prompt.")
            }
        }
    }
    private val client: MultiCameraClient = MultiCameraClient(appContext, deviceCallback)
    private fun createThermalCallback(
        expectedCamera: MultiCameraClient.ICamera,
        expectedDeviceId: Int,
        callbackGeneration: Long,
        callbackSession: String,
        readiness: UvcStreamReadiness
    ): IPreviewDataCallBack = object : IPreviewDataCallBack {
        override fun onPreviewData(data: ByteArray?, width: Int, height: Int, format: IPreviewDataCallBack.DataFormat) {
            if (stopped || camera !== expectedCamera || activeDeviceId != expectedDeviceId ||
                !callbackGate.accepts(callbackSession, callbackGeneration) || session != callbackSession ||
                generation.get() != callbackGeneration) return
            val encoding = if (format == IPreviewDataCallBack.DataFormat.NV21) "NV21" else format.name
            val arrivalNanos = SystemClock.elapsedRealtimeNanos()
            val isFirstFrame = readiness.firstFrame == null
            val metadata = readiness.accept(encoding, width, height, data, arrivalNanos)
            if (metadata == null) {
                emit(Stage.STREAMING, Code.FRAME_FORMAT_UNSUPPORTED,
                    "Rejected AUSBC callback format=$format dimensions=${width}x$height bytes=${data?.size ?: 0}")
                return
            }
            val firstFrame = checkNotNull(readiness.firstFrame)
            firstFrameTimeout?.let(connectionHandler::removeCallbacks)
            firstFrameTimeout = null
            val frame = PreviewFrame(OwnedBytes(checkNotNull(data)), Feed.THERMAL,
                ImageFormat(metadata.encoding, metadata.width, metadata.height, 0),
                FrameTiming(metadata.arrivalNanos, ANDROID_ARRIVAL_CLOCK), callbackSession,
                sequence.incrementAndGet(), PhysicalSourceId.FLIR_E8_THERMAL_UVC, callbackGeneration,
                AcquisitionType.UVC_CALLBACK_PAYLOAD)
            val prior = state.value.capabilities
            publishState(Stage.STREAMING, capabilities = prior.copy(thermalLive = true,
                observedModes = listOf("Requested UVC $requestedMode; callback actual ${metadata.encoding} " +
                    "${metadata.width}x${metadata.height}; firstFrameAfterNanos=${firstFrame.delayNanos}") +
                    prior.observedModes.filterNot { it.startsWith("Requested UVC") || it.startsWith("UVC callback actual") }))
            if (isFirstFrame) emit(Stage.STREAMING, Code.UVC_FIRST_FRAME,
                "First valid UVC callback: ${metadata.encoding} ${metadata.width}x${metadata.height}, " +
                    "${metadata.byteCount} bytes after ${metadata.delayNanos} ns")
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
        automaticFrameRecoveries = 0
        permissionAttempts.clear()
        deniedPermissionDevices.clear()
        session = activeSession
        val activeGeneration = generation.incrementAndGet()
        connectionStartedNanos = SystemClock.elapsedRealtimeNanos()
        callbackGate.begin(activeSession, activeGeneration)
        latestThermal = null
        streamReadiness = null
        thermalProvenanceReported = false
        opened = false
        mutableState.value = E8State(SourceMode.USB, Stage.ENUMERATION, activeSession,
            Capabilities(pairedStill = false), state.value.usb.copy(adapter = "AUSBC / libuvc"))
        if (!appContext.packageManager.hasSystemFeature("android.hardware.usb.host")) {
            emit(Stage.ENUMERATION, Code.USB_HOST_UNAVAILABLE, "This Android device does not declare USB host support")
        }
        ensurePermissionReceiverRegistered()
        client.register()
        scheduleUsbHealthPoll()
        if (phone.hasCameraPermission()) {
            startPhoneCamera(activeSession)
            discoverAndRequestDevice()
        } else {
            publishState(Stage.PERMISSION, usb = state.value.usb.copy(permission = "Waiting for CAMERA permission"))
            emit(Stage.PERMISSION, Code.PHONE_CAMERA_PERMISSION_REQUIRED,
                "Android Camera permission is required for rear RGB and before Android can grant USB camera access", Feed.VISIBLE)
        }
    }

    private fun ensurePermissionReceiverRegistered() {
        if (permissionReceiverRegistered) return
        val filter = IntentFilter(usbPermissionAction)
        if (Build.VERSION.SDK_INT >= 33) appContext.registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") appContext.registerReceiver(usbPermissionReceiver, filter)
        permissionReceiverRegistered = true
    }

    @Suppress("DEPRECATION")
    private fun usbDeviceFromPermissionIntent(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice

    private fun enumerateDevices(): List<UsbDevice> = (client.getDeviceList().orEmpty() + usbManager.deviceList.values +
        listOfNotNull(attachIntentDevice))
        .distinctBy { it.deviceId }

    private fun updateInventory(devices: List<UsbDevice>) {
        val candidates = devices.map { device ->
            "deviceId=${device.deviceId} VID=0x%04X PID=0x%04X UVC=%s".format(
                device.vendorId, device.productId, if (isVideoDevice(device)) "yes" else "no")
        }
        candidateInventory = candidates
        val selected = selectedDeviceId?.let { id -> devices.firstOrNull { it.deviceId == id } }
        publishState(state.value.stage, usb = state.value.usb.copy(inventory = candidates,
            selectedDeviceId = selectedDeviceId, vendorId = selected?.vendorId ?: state.value.usb.vendorId,
            productId = selected?.productId ?: state.value.usb.productId))
    }

    private fun scheduleDeviceSelection(delayMillis: Long = 250L) {
        if (stopped || session == null) return
        scheduledSelection?.let(connectionHandler::removeCallbacks)
        val task = Runnable { if (!stopped) discoverAndRequestDevice() }
        scheduledSelection = task
        connectionHandler.postDelayed(task, delayMillis)
    }

    override fun onUsbAttachObserved(device: UsbDevice?) {
        if (device != null) attachIntentDevice = device
        if (!stopped && session != null) scheduleDeviceSelection(0L)
    }

    /** Keep startup discovery alive if Android/AUSBC attach callbacks arrive late or are missed. */
    private fun scheduleUsbHealthPoll() {
        if (stopped || session == null) return
        healthPoll?.let(connectionHandler::removeCallbacks)
        val task = Runnable {
            healthPoll = null
            if (stopped || session == null) return@Runnable
            val now = SystemClock.elapsedRealtimeNanos()
            val frame = latestThermal
            val frameAgeMillis = frame?.timing?.ageAt(now)?.div(1_000_000L)
            val connectionAgeMillis = if (connectionStartedNanos == 0L) 0L
                else (now - connectionStartedNanos).coerceAtLeast(0L) / 1_000_000L
            val deviceVisible = runCatching { enumerateDevices().any(::isVideoDevice) }.getOrDefault(false)
            if (!phone.hasCameraPermission()) {
                scheduleUsbHealthPoll()
                return@Runnable
            }
            when (UsbHealthPolicy.action(deviceVisible, camera != null, opened,
                    pendingConnections.isNotEmpty(), connectionAgeMillis, frameAgeMillis,
                    retryPermission = selectedDeviceId?.let { id -> id !in deniedPermissionDevices &&
                        (permissionAttempts[id] ?: 0) < MAX_USB_PERMISSION_ATTEMPTS } ?: true)) {
                UsbHealthAction.NONE -> Unit
                UsbHealthAction.DISCOVER -> discoverAndRequestDevice()
                UsbHealthAction.RESTART_STREAM -> {
                    val failedCamera = camera
                    val failedId = activeDeviceId
                    val callbackSession = session
                    val callbackGeneration = generation.get()
                    generation.incrementAndGet()
                    callbackGate.invalidate()
                    camera = null
                    activeDeviceId = null
                    opened = false
                    latestThermal = null
                    streamReadiness = null
                    firstFrameTimeout?.let(connectionHandler::removeCallbacks)
                    firstFrameTimeout = null
                    openTimeout?.let(connectionHandler::removeCallbacks)
                    openTimeout = null
                    failedId?.let { callbackDeduplicator.clear(it); pendingConnections.remove(it) }
                    publishState(Stage.DISCONNECTED,
                        capabilities = state.value.capabilities.copy(thermalLive = false),
                        usb = state.value.usb.copy(permission = "Unknown"))
                    emit(Stage.DISCONNECTED, Code.USB_DISCONNECTED,
                        "USB health check: no current NV21 callback or camera-open state became stale; releasing UVC and rediscovering.")
                    runCatching { failedCamera?.closeCamera() }
                    if (callbackSession != null) {
                        // Defer discovery so libuvc can release the interface first.
                        scheduleDeviceSelection(750L)
                    }
                }
            }
            scheduleUsbHealthPoll()
        }
        healthPoll = task
        connectionHandler.postDelayed(task, 1_500L)
    }

    private fun discoverAndRequestDevice() {
        if (!phone.hasCameraPermission()) return
        val devices = try { enumerateDevices() } catch (error: Exception) {
            emit(Stage.ENUMERATION, Code.USB_ENUMERATION_FAILED,
                "Reading the Android/AUSBC USB inventory failed: ${error.message ?: error.javaClass.simpleName}", cause = error)
            return
        }
        updateInventory(devices)
        val candidates = devices.map { UvcDeviceCandidate(it.deviceId, it.vendorId, it.productId, isVideoDevice(it)) }
        when (val selection = UvcDeviceSelector.select(candidates, configuredVendor, configuredProduct)) {
            is UvcSelection.Selected -> {
                val device = devices.first { it.deviceId == selection.candidate.deviceId }
                if (selectedDeviceId != null && selectedDeviceId != device.deviceId) clearPendingPermissions()
                selectedDeviceId = device.deviceId
                publishState(state.value.stage, usb = state.value.usb.copy(selectedDeviceId = device.deviceId,
                    vendorId = device.vendorId, productId = device.productId))
                if (device.deviceId in deniedPermissionDevices ||
                    (permissionAttempts[device.deviceId] ?: 0) >= MAX_USB_PERMISSION_ATTEMPTS ||
                    camera?.let { activeDeviceId == device.deviceId } == true ||
                    !callbackDeduplicator.beginPermission(device.deviceId)) return
                val activeSession = session ?: run { callbackDeduplicator.clear(device.deviceId); return }
                val activeGeneration = generation.get()
                val pending = PendingConnection(activeSession, activeGeneration, device.deviceId,
                    SystemClock.elapsedRealtime())
                pendingConnections[device.deviceId] = pending
                permissionAttempts.merge(device.deviceId, 1) { attempts, one -> attempts + one }
                publishState(Stage.PERMISSION, usb = state.value.usb.copy(vendorId = device.vendorId,
                    productId = device.productId, permission = if (usbManager.hasPermission(device)) "Granted" else "Requesting Android USB permission"))
                try {
                    if (usbManager.hasPermission(device)) client.requestPermission(device)
                    else {
                        val permissionIntent = Intent(usbPermissionAction).setPackage(appContext.packageName)
                        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                        val pendingIntent = PendingIntent.getBroadcast(appContext, device.deviceId, permissionIntent, flags)
                        usbManager.requestPermission(device, pendingIntent)
                    }
                    connectionHandler.postDelayed({
                        if (pendingConnections[device.deviceId] == pending && generation.get() == activeGeneration &&
                            session == activeSession && !stopped) {
                            pendingConnections.remove(device.deviceId, pending)
                            callbackDeduplicator.clear(device.deviceId)
                            if (usbManager.hasPermission(device)) {
                                // A granted permission with no connect callback is an AUSBC startup
                                // timeout; health polling may make one bounded fresh attempt.
                                emit(Stage.PERMISSION, Code.USB_PERMISSION_PENDING,
                                    "Android USB permission is granted, but AUSBC did not connect within 15 seconds for ${selection.candidate.diagnosticLabel()}; retrying once.")
                            } else emit(Stage.PERMISSION, Code.USB_PERMISSION_PENDING,
                                "Android USB permission did not resolve within 15 seconds for ${selection.candidate.diagnosticLabel()}; request lock released for one retry.")
                        }
                    }, 15_000L)
                } catch (error: Exception) {
                    pendingConnections.remove(device.deviceId, pending)
                    callbackDeduplicator.clear(device.deviceId)
                    emit(Stage.PERMISSION, Code.USB_PERMISSION_REQUEST_FAILED,
                        "AUSBC permission request for device ${device.deviceId} failed: ${error.message ?: error.javaClass.simpleName}", cause = error)
                }
            }
            is UvcSelection.Ambiguous -> {
                clearPendingPermissions()
                selectedDeviceId = null
                publishState(Stage.ENUMERATION, usb = state.value.usb.copy(selectedDeviceId = null, permission = "Not requested"))
                emit(Stage.ENUMERATION, Code.USB_DEVICE_AMBIGUOUS,
                    "Multiple UVC devices match selection rules; refusing automatic selection: " +
                        selection.candidates.joinToString { it.diagnosticLabel() })
            }
            is UvcSelection.Missing -> {
                clearPendingPermissions()
                selectedDeviceId = null
                publishState(Stage.ENUMERATION, usb = state.value.usb.copy(selectedDeviceId = null, permission = "Not requested"))
                val hasUsbDevices = devices.isNotEmpty()
                val nowMillis = SystemClock.elapsedRealtime()
                if (hasUsbDevices || nowMillis - lastNoDeviceDiagnosticMillis >= 15_000L) {
                    emit(Stage.ENUMERATION, if (hasUsbDevices) Code.USB_DEVICE_UNRECOGNIZED else Code.USB_NO_DEVICE,
                        "${selection.reason}; candidates=${candidateInventory.joinToString()}")
                    lastNoDeviceDiagnosticMillis = nowMillis
                }
            }
        }
    }

    private fun clearPendingPermissions() {
        pendingConnections.keys.toList().forEach { id ->
            pendingConnections.remove(id)
            callbackDeduplicator.clear(id)
        }
    }

    private companion object {
        const val MAX_USB_PERMISSION_ATTEMPTS = 2
        const val THERMAL_JPEG_QUALITY = 95
    }

    override suspend fun startPhoneCamera(sessionId: String) {
        if (sessionId != session) return
        try {
            phone.start(sessionId)
            phonePreviewTimeout?.let(connectionHandler::removeCallbacks)
            val timeout = Runnable {
                if (!stopped && session == sessionId && !state.value.capabilities.visibleLive)
                    emit(Stage.START, Code.STREAM_FIRST_FRAME_TIMEOUT,
                        "Rear CameraX bound successfully but no valid RGB preview arrived in 8 seconds.", Feed.VISIBLE)
            }
            phonePreviewTimeout = timeout
            connectionHandler.postDelayed(timeout, UVC_FIRST_FRAME_TIMEOUT_MILLIS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            emit(Stage.PERMISSION, Code.PHONE_CAMERA_PERMISSION_REQUIRED, e.message ?: "CAMERA permission is required", Feed.VISIBLE, e)
        } catch (e: Exception) {
            emit(Stage.START, Code.PHONE_CAMERA_START_FAILED, "Starting rear camera preview and still capture: ${e.message ?: e.javaClass.simpleName}", Feed.VISIBLE, e)
        }
    }

    override suspend fun focus(frame: PreviewFrame, x: Float, y: Float) = phone.focus(frame, x, y)

    override suspend fun resumeUsbConnection() {
        if (stopped || session == null || !resumeInProgress.compareAndSet(false, true)) return
        try {
            if (!phone.hasCameraPermission()) return
            if (camera == null && pendingConnections.isEmpty()) {
                discoverAndRequestDevice()
                return
            }
            val nowMillis = SystemClock.elapsedRealtime()
            val pending = selectedDeviceId?.let(pendingConnections::get)
            val permissionAge = pending?.let { (nowMillis - it.requestedAtElapsedMillis).coerceAtLeast(0L) }
            val selectedDevice = selectedDeviceId?.let { id -> enumerateDevices().firstOrNull { it.deviceId == id } }
            val permissionGranted = selectedDevice?.let(usbManager::hasPermission) == true
            if (state.value.usb.permission == "Cancelled" && !permissionGranted) return
            val connectionAge = if (connectionStartedNanos == 0L) 0L
                else ((SystemClock.elapsedRealtimeNanos() - connectionStartedNanos).coerceAtLeast(0L) / 1_000_000L)
            if (!UsbResumePolicy.shouldRetry(cameraPresent = camera != null, cameraOpened = opened,
                    firstFrameReceived = streamReadiness?.firstFrame != null, connectionAgeMillis = connectionAge,
                    permissionAgeMillis = permissionAge, permissionGranted = permissionGranted)) return

            pending?.let {
                pendingConnections.remove(it.deviceId, it)
                callbackDeduplicator.permissionResolved(it.deviceId)
            }
            if (camera != null || activeDeviceId != null) {
                generation.incrementAndGet()
                camera?.closeCamera()
                camera = null
                activeDeviceId = null
                opened = false
                latestThermal = null
                streamReadiness = null
                callbackGate.invalidate()
                firstFrameTimeout?.let(connectionHandler::removeCallbacks)
                firstFrameTimeout = null
                openTimeout?.let(connectionHandler::removeCallbacks)
                openTimeout = null
                selectedDeviceId?.let(callbackDeduplicator::clear)
                publishState(Stage.DISCONNECTED, capabilities = state.value.capabilities.copy(thermalLive = false))
            }
            discoverAndRequestDevice()
        } finally {
            resumeInProgress.set(false)
        }
    }

    override suspend fun stopPhoneCamera() {
        phonePreviewTimeout?.let(connectionHandler::removeCallbacks)
        phonePreviewTimeout = null
        phone.stop()
        publishState(state.value.stage, capabilities = state.value.capabilities.copy(visibleLive = false))
    }

    override suspend fun runDiagnosticPreflight(): List<PreflightCheck> {
        val checks = mutableListOf<PreflightCheck>()
        val activeSession = session
        val activeGeneration = generation.get()
        suspend fun recordCheck(name: String, action: suspend () -> String) {
            checks += runPreflightCheck(name, action)
        }
        recordCheck("usbHostSupport") {
            check(appContext.packageManager.hasSystemFeature("android.hardware.usb.host")) { "USB host feature is unavailable" }
            "USB host feature is present"
        }
        var selected: UsbDevice? = null
        recordCheck("usbDeviceSelection") {
            val devices = enumerateDevices()
            val choice = UvcDeviceSelector.select(devices.map {
                UvcDeviceCandidate(it.deviceId, it.vendorId, it.productId, isVideoDevice(it))
            }, configuredVendor, configuredProduct)
            selected = (choice as? UvcSelection.Selected)?.candidate?.let { candidate -> devices.first { it.deviceId == candidate.deviceId } }
            checkNotNull(selected) {
                when (choice) {
                    is UvcSelection.Ambiguous -> "Ambiguous UVC candidates: ${choice.candidates.joinToString { it.diagnosticLabel() }}"
                    is UvcSelection.Missing -> choice.reason
                    is UvcSelection.Selected -> "Selected USB device disappeared"
                }
            }
            check(selected?.deviceId == selectedDeviceId) { "Selected ID ${selectedDeviceId ?: "none"} differs from current UVC selection" }
            "Candidates=${candidateInventory.joinToString()}; selected=${selected!!.deviceId}; " +
                "VID=0x%04X PID=0x%04X".format(selected!!.vendorId, selected!!.productId)
        }
        var permissionVerified = false
        recordCheck("usbPermission") {
            val device = checkNotNull(selected) { "No unambiguous UVC device selected" }
            check(usbManager.hasPermission(device)) { "USB permission is not granted for deviceId=${device.deviceId}" }
            permissionVerified = true
            "USB permission granted for deviceId=${device.deviceId}"
        }
        var validThermal: PreviewFrame? = null
        if (permissionVerified) recordCheck("uvcFrameArrival") {
            check(activeSession != null) { "No active application session" }
            check(activeSession == session && activeGeneration == generation.get()) { "UVC generation changed during preflight" }
            val latest = latestThermal?.takeIf { frame ->
                frame.session == activeSession && frame.sourceGeneration == activeGeneration &&
                    frame.timing.ageAt(SystemClock.elapsedRealtimeNanos())?.let { it <= 600_000_000L } == true
            }
            val frame = latest ?: withCameraDeadline(10_000, "Waiting for a fresh USB NV21 callback from device $selectedDeviceId") {
                thermalFrames.first { candidate ->
                    candidate.session == activeSession && candidate.sourceGeneration == activeGeneration &&
                        candidate.timing.ageAt(SystemClock.elapsedRealtimeNanos())?.let { it <= 600_000_000L } == true
                }
            }
            check(frame.sourceIdentity == PhysicalSourceId.FLIR_E8_THERMAL_UVC &&
                frame.acquisitionType == AcquisitionType.UVC_CALLBACK_PAYLOAD && frame.format.encoding == "NV21") {
                "UVC callback source identity, acquisition type or NV21 format is invalid"
            }
            validThermal = frame
            "${frame.format.encoding} ${frame.format.width}x${frame.format.height}, ${frame.pixels.size} bytes, " +
                "sequence=${frame.sequence}, age=${frame.timing.ageAt(SystemClock.elapsedRealtimeNanos())} ns, " +
                "generation=${frame.sourceGeneration}; ${state.value.capabilities.observedModes.firstOrNull { it.startsWith("Requested UVC") } ?: "negotiated mode unknown"}"
        } else checks += PreflightCheck("uvcFrameArrival", false, "Not run: USB selection and permission are required", skipped = true)
        val phonePermission = runPreflightCheck("cameraPermission") {
            check(phone.hasCameraPermission()) { "Android CAMERA permission is not granted" }
            "Android CAMERA permission granted"
        }.also(checks::add)
        var visiblePreview: PreviewFrame? = null
        if (phonePermission.passed) {
            recordCheck("cameraXRearPreview") {
                check(activeSession != null && activeSession == session) { "Application session changed" }
                phone.start(activeSession!!)
                val frame = withCameraDeadline(10_000, "Waiting for the first current rear camera RGB frame") {
                    phone.frames.first { candidate -> phone.isCurrent(candidate) && candidate.session == activeSession }
                }
                check(frame.sourceIdentity == PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB &&
                    frame.acquisitionType == AcquisitionType.CAMERAX_PREVIEW_FRAME) { "Rear CameraX preview provenance is invalid" }
                visiblePreview = frame
                "Rear CameraX preview ${frame.format.encoding} ${frame.format.width}x${frame.format.height}, " +
                    "sequence=${frame.sequence}, rotation=${frame.format.orientationDegrees}°, " +
                    "generation=${frame.sourceGeneration}, age=${frame.timing.ageAt(SystemClock.elapsedRealtimeNanos())} ns"
            }
        } else checks += PreflightCheck("cameraXRearPreview", false, "Not run: CAMERA permission check failed", skipped = true)

        if (permissionVerified && validThermal != null && visiblePreview != null) {
            recordCheck("disposablePairedAcquisition") {
                val pair = withCameraDeadline(10_000, "Acquiring a disposable USB thermal and phone RGB pair") { capturePair() }
                val validated = PairedCaptureValidation.validate(pair, checkNotNull(activeSession), SourceMode.USB,
                    SystemClock.elapsedRealtimeNanos())
                check(session == activeSession && generation.get() == activeGeneration) { "Source generation changed during paired acquisition" }
                val (visibleWidth, visibleHeight) = validated.visible.format.orientedDimensions()
                "Genuine source frames acquired; NV21 thermal callback converted to a disposable JPEG; " +
                    "request=${validated.captureRequestId}; " +
                    "thermal=${validated.thermal.format.encoding} ${validated.thermal.format.width}x${validated.thermal.format.height} " +
                    "age=${validated.thermalAgeNanos} ns; visible=${validated.visible.format.encoding} encoded=" +
                    "${validated.visible.format.width}x${validated.visible.format.height}, " +
                    "rotation=${validated.visible.format.orientationDegrees}Â°, oriented=${visibleWidth}x${visibleHeight}, " +
                    "age=${validated.visibleAgeNanos} ns; " +
                    "arrivalOffset=${validated.differenceNanos} ns; hardware synchronized=false"
            }
        } else checks += PreflightCheck("disposablePairedAcquisition", false,
            "Not run: a valid UVC frame and rear CameraX preview are both required", skipped = true)
        return checks
    }

    override suspend fun capturePair(): CapturePair {
        val activeSession = session ?: throw captureError(Code.SESSION_CHANGED, "No active application session")
        val activeCamera = camera ?: throw captureError(Code.PAIR_UNAVAILABLE, "UVC camera is not connected")
        if (!opened || !state.value.capabilities.thermalLive || !activeCamera.isCameraOpened())
            throw captureError(Code.PAIR_UNAVAILABLE, "UVC stream has not delivered a valid thermal callback frame")
        if (latestThermal == null) throw captureError(Code.PAIR_UNAVAILABLE, "No UVC thermal callback frame is available")
        val requestId = UUID.randomUUID().toString()
        val visible = try { phone.captureStillFrame(activeSession) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { throw CaptureException(DiagnosticEvent(Stage.CAPTURE, Code.PHONE_STILL_CAPTURE_FAILED,
            activeSession, null, "CameraX still capture failed: ${e.message ?: e.javaClass.simpleName}", Feed.VISIBLE), e) }
        val thermal = latestThermal ?: throw captureError(Code.PAIR_UNAVAILABLE, "No UVC thermal callback frame is available")
        if (session != activeSession || visible.session != activeSession || thermal.session != activeSession ||
            thermal.sourceGeneration != generation.get() || !phone.isCurrent(visible))
            throw captureError(Code.SESSION_CHANGED, "A source generation ended during capture")
        val capturedAt = SystemClock.elapsedRealtimeNanos()
        val thermalAge = thermal.timing.ageAt(capturedAt) ?: throw captureError(Code.PAIR_UNAVAILABLE, "UVC frame clock is invalid")
        val visibleAge = visible.timing.ageAt(capturedAt) ?: throw captureError(Code.PAIR_UNAVAILABLE, "CameraX still clock is invalid")
        if (thermalAge > 600_000_000L || visibleAge > 600_000_000L)
            throw captureError(Code.PAIR_UNAVAILABLE, "Stale shutter pair: USB frame age=${thermalAge.millis()}, phone still age=${visibleAge.millis()}, maximum=600 ms")
        val offset = kotlin.math.abs(thermalAge - visibleAge)
        if (offset > 100_000_000L) throw captureError(Code.PAIR_TOO_FAR_APART, "Frame arrival times differ by ${offset / 1_000_000} ms")
        val thermalJpeg = try { thermal.asThermalJpegDerivative() }
        catch (error: Exception) {
            throw CaptureException(DiagnosticEvent(Stage.CAPTURE, Code.FRAME_DECODE_FAILED, activeSession, null,
                "Could not convert the genuine NV21 thermal callback into a JPEG for storage/sharing: " +
                    (error.message ?: error.javaClass.simpleName), Feed.THERMAL).withTrace(error), error)
        }
        return CapturePair(thermalJpeg,
            visible.original("CameraX ImageCapture - JPEG", AcquisitionType.CAMERAX_STILL), activeSession,
            java.time.Instant.now(), PairMethod.NEAREST_FRESH, offset, thermalAge, visibleAge,
            captureRequestId = requestId)
    }

    private fun PreviewFrame.asThermalJpegDerivative(): OriginalImage {
        check(feed == Feed.THERMAL && format.encoding.equals("NV21", ignoreCase = true)) {
            "Thermal capture must originate from an NV21 UVC callback"
        }
        val width = format.width
        val height = format.height
        check(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) { "Invalid NV21 dimensions ${width}x${height}" }
        val sourceBytes = pixels.copy()
        check(sourceBytes.size.toLong() == width.toLong() * height * 3 / 2) {
            "NV21 callback length ${sourceBytes.size} does not match ${width}x${height}"
        }
        val output = ByteArrayOutputStream()
        check(YuvImage(sourceBytes, android.graphics.ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), THERMAL_JPEG_QUALITY, output)) {
            "Android YuvImage refused the NV21 thermal frame"
        }
        val jpeg = output.toByteArray()
        check(jpeg.size > 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) {
            "Thermal conversion returned malformed JPEG data"
        }
        return original("AUSBC UVC callback NV21 converted to JPEG (quality=$THERMAL_JPEG_QUALITY)")
            .copy(bytes = OwnedBytes(jpeg), format = ImageFormat("JPEG", width, height, format.orientationDegrees),
                filename = "thermal.jpg", acquisitionType = AcquisitionType.DISPLAY_DERIVATIVE)
    }

    override fun isCapturePairCurrent(pair: CapturePair): Boolean =
        session == pair.session && pair.thermal.sessionId == pair.session && pair.visible.sessionId == pair.session &&
            pair.thermal.sourceGeneration == generation.get() && phone.isCurrent(pair.visible)

    override suspend fun disconnect() {
        stopped = true
        generation.incrementAndGet()
        callbackGate.invalidate()
        session = null
        latestThermal = null
        streamReadiness = null
        connectionHandler.removeCallbacksAndMessages(null)
        scheduledSelection = null
        healthPoll = null
        firstFrameTimeout = null
        clearPendingPermissions()
        permissionAttempts.clear()
        deniedPermissionDevices.clear()
        callbackDeduplicator.clearAll()
        selectedDeviceId = null
        attachIntentDevice = null
        phone.stop()
        camera?.closeCamera()
        camera = null
        activeDeviceId = null
        opened = false
        client.unRegister()
        unregisterPermissionReceiver()
        mutableState.value = E8State(SourceMode.USB, usb = state.value.usb.copy(permission = "Unknown", selectedDeviceId = null))
    }

    override fun shutdown() {
        connectionHandler.removeCallbacksAndMessages(null)
        recoveryScope.cancel()
        unregisterPermissionReceiver()
        phone.shutdown()
        client.destroy()
    }

    private fun unregisterPermissionReceiver() {
        if (!permissionReceiverRegistered) return
        runCatching { appContext.unregisterReceiver(usbPermissionReceiver) }
        permissionReceiverRegistered = false
    }

    private fun isVideoDevice(device: UsbDevice): Boolean =
        (0 until device.interfaceCount).any { device.getInterface(it).interfaceClass == 14 }

    private fun publishState(stage: Stage, session: String? = this.session,
        capabilities: Capabilities = state.value.capabilities, usb: UsbInfo = state.value.usb, permission: String? = usb.permission) {
        mutableState.value = E8State(SourceMode.USB, stage, session, capabilities, usb.copy(permission = permission))
    }

    private fun emit(stage: Stage, code: Code, detail: String, feed: Feed = Feed.THERMAL, cause: Throwable? = null) {
        val caller = Throwable().stackTrace.firstOrNull { it.methodName != "emit" && !it.methodName.startsWith("emit$") }
        val event = DiagnosticEvent(stage, code, session, null, detail, feed, reportedAt = caller?.toString())
        diagnostics.tryEmit(cause?.let { event.withTrace(it) } ?: event)
    }

    private fun captureError(code: Code, message: String) = CaptureException(
        DiagnosticEvent(Stage.CAPTURE, code, session, null, message))
}
