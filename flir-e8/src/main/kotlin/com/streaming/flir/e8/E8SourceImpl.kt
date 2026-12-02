package com.streaming.flir.e8

import com.streaming.capture.api.CapturePair
import com.streaming.capture.api.E8Source
import com.streaming.capture.api.E8State
import com.streaming.capture.api.PreviewFrame
import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.diagnostics.DiagnosticSource
import com.streaming.flir.e8.diagnostics.DiagnosticStage
import com.streaming.flir.e8.diagnostics.E8DiagnosticEvent
import com.streaming.flir.e8.diagnostics.E8DiagnosticSink
import com.streaming.flir.e8.diagnostics.InMemoryDiagnosticSink
import com.streaming.flir.e8.diagnostics.UsbDiagnosticContext
import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.protocol.DecodedE8Frame
import com.streaming.flir.e8.protocol.E8Capabilities
import com.streaming.flir.e8.protocol.E8ProtocolAdapter
import com.streaming.flir.e8.protocol.E8StreamChannel
import com.streaming.flir.e8.protocol.ProtocolNegotiationResult
import com.streaming.flir.e8.protocol.ProtocolPairResult
import com.streaming.flir.e8.protocol.ProtocolReadResult
import com.streaming.flir.e8.protocol.ProtocolStreamStartResult
import com.streaming.flir.e8.session.E8SessionManager
import com.streaming.flir.e8.session.MonotonicClock
import com.streaming.flir.e8.session.OwnedFrameBuffer
import com.streaming.flir.e8.session.SessionToken
import com.streaming.flir.e8.session.SystemMonotonicClock
import com.streaming.flir.e8.usb.UsbConnection
import com.streaming.flir.e8.usb.UsbDeviceEvent
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import com.streaming.flir.e8.usb.UsbPermissionResult
import com.streaming.flir.e8.usb.UsbTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay

data class E8SourceConfig(
    val firstFrameTimeoutMs: Long = 3_000L,
    val streamStallTimeoutMs: Long = 5_000L,
    val readTimeoutMs: Int = 500,
    val maxPairSkewMs: Long = 250L
)

class E8SourceImpl(
    private val usbTransport: UsbTransport,
    private val protocolAdapter: E8ProtocolAdapter,
    private val diagnosticSink: E8DiagnosticSink = InMemoryDiagnosticSink(),
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val config: E8SourceConfig = E8SourceConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : E8Source {

    private val sessionManager = E8SessionManager(clock)
    private val lifecycleMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _state = MutableStateFlow<E8State>(E8State.Disconnected)
    override val state: StateFlow<E8State> = _state.asStateFlow()

    private val _thermalPreview = MutableSharedFlow<PreviewFrame>(extraBufferCapacity = 4)
    override val thermalPreview: Flow<PreviewFrame> = _thermalPreview.asSharedFlow()

    private val _visiblePreview = MutableSharedFlow<PreviewFrame>(extraBufferCapacity = 4)
    override val visiblePreview: Flow<PreviewFrame> = _visiblePreview.asSharedFlow()

    val diagnostics: Flow<E8DiagnosticEvent> = diagnosticSink.events

    @Volatile
    private var activeConnection: UsbConnection? = null

    @Volatile
    private var activeInterface: UsbInterfaceInfo? = null

    @Volatile
    private var activeCapabilities: E8Capabilities? = null

    @Volatile
    private var streamJob: Job? = null

    @Volatile
    private var detachWatcherJob: Job? = null

    private val activeBuffers = mutableListOf<OwnedFrameBuffer>()

    override suspend fun connect() {
        lifecycleMutex.withLock {
            try {
                connectLocked()
            } catch (ce: CancellationException) {
                cleanupLocked(emitSessionChanged = false)
                _state.value = E8State.Disconnected
                throw ce
            }
        }
    }

    private suspend fun connectLocked() {
        cleanupLocked(emitSessionChanged = sessionManager.currentSession != null)

            val session = sessionManager.startNewSession()
            _state.value = E8State.Connecting

            if (!usbTransport.isUsbHostSupported()) {
                failConnectionLocked(
                    session = session,
                    stage = DiagnosticStage.HOST_CHECK,
                    code = DiagnosticCode.USB_HOST_UNAVAILABLE,
                    source = DiagnosticSource.USB_TRANSPORT,
                    message = "Android USB host feature is unavailable on this device"
                )
                return
            }

            val devices = usbTransport.enumerateDevices()
            if (devices.isEmpty()) {
                failConnectionLocked(
                    session = session,
                    stage = DiagnosticStage.ENUMERATION,
                    code = DiagnosticCode.USB_NO_DEVICE,
                    source = DiagnosticSource.USB_TRANSPORT,
                    message = "No USB devices detected"
                )
                return
            }

            val targetDevice = devices.firstOrNull { protocolAdapter.matchesDevice(it) }
            if (targetDevice == null) {
                val summary = devices.joinToString(" | ") { UsbDiscoveryReport.describeDevice(it) }
                failConnectionLocked(
                    session = session,
                    stage = DiagnosticStage.DEVICE_INSPECTION,
                    code = DiagnosticCode.USB_DEVICE_UNRECOGNIZED,
                    source = DiagnosticSource.USB_TRANSPORT,
                    message = "No recognized FLIR E8 USB device found among ${devices.size} device(s): $summary",
                    usbContext = devices.first().toDiagnosticContext()
                )
                return
            }

            if (!usbTransport.hasPermission(targetDevice)) {
                emitDiagnostic(
                    session = session,
                    stage = DiagnosticStage.PERMISSION,
                    code = DiagnosticCode.USB_PERMISSION_PENDING,
                    source = DiagnosticSource.USB_TRANSPORT,
                    message = "Requesting USB permission for ${targetDevice.deviceName}",
                    usbContext = targetDevice.toDiagnosticContext()
                )
                when (val perm = usbTransport.requestPermission(targetDevice)) {
                    UsbPermissionResult.Granted -> Unit
                    UsbPermissionResult.Denied -> {
                        failConnectionLocked(
                            session = session,
                            stage = DiagnosticStage.PERMISSION,
                            code = DiagnosticCode.USB_PERMISSION_DENIED,
                            source = DiagnosticSource.USB_TRANSPORT,
                            message = "USB permission denied for ${targetDevice.deviceName}",
                            usbContext = targetDevice.toDiagnosticContext()
                        )
                        return
                    }
                    is UsbPermissionResult.Error -> {
                        failConnectionLocked(
                            session = session,
                            stage = DiagnosticStage.PERMISSION,
                            code = DiagnosticCode.USB_PERMISSION_DENIED,
                            source = DiagnosticSource.USB_TRANSPORT,
                            message = perm.message,
                            cause = perm.cause,
                            usbContext = targetDevice.toDiagnosticContext()
                        )
                        return
                    }
                }
            }

            if (!sessionManager.isSessionActive(session.id)) return

            val connection = usbTransport.openDevice(targetDevice)
            if (connection == null || !connection.isOpen) {
                failConnectionLocked(
                    session = session,
                    stage = DiagnosticStage.OPEN,
                    code = DiagnosticCode.USB_OPEN_FAILED,
                    source = DiagnosticSource.USB_TRANSPORT,
                    message = "Failed to open USB device ${targetDevice.deviceName}",
                    usbContext = targetDevice.toDiagnosticContext()
                )
                return
            }
            activeConnection = connection

            val selectedInterface = protocolAdapter.selectInterface(targetDevice)
            if (selectedInterface == null || !connection.claimInterface(selectedInterface.id, force = true)) {
                failConnectionLocked(
                    session = session,
                    stage = DiagnosticStage.INTERFACE_CLAIM,
                    code = DiagnosticCode.USB_CLAIM_FAILED,
                    source = DiagnosticSource.USB_TRANSPORT,
                    message = "Failed to claim USB interface on ${targetDevice.deviceName}",
                    usbContext = targetDevice.toDiagnosticContext(selectedInterface)
                )
                return
            }
            activeInterface = selectedInterface

            val capabilities = when (val neg = protocolAdapter.negotiateCapabilities(connection, selectedInterface)) {
                is ProtocolNegotiationResult.Supported -> neg.capabilities
                is ProtocolNegotiationResult.Unsupported -> {
                    failConnectionLocked(
                        session = session,
                        stage = DiagnosticStage.CAPABILITY_NEGOTIATION,
                        code = neg.code,
                        source = DiagnosticSource.PROTOCOL_ADAPTER,
                        message = neg.reason,
                        usbContext = targetDevice.toDiagnosticContext(selectedInterface)
                    )
                    return
                }
            }
            activeCapabilities = capabilities

            when (val started = protocolAdapter.startStreams(connection, capabilities)) {
                ProtocolStreamStartResult.Started -> Unit
                is ProtocolStreamStartResult.Failed -> {
                    failConnectionLocked(
                        session = session,
                        stage = DiagnosticStage.STREAM_START,
                        code = started.code,
                        source = DiagnosticSource.PROTOCOL_ADAPTER,
                        message = started.reason,
                        cause = started.cause,
                        usbContext = targetDevice.toDiagnosticContext(selectedInterface)
                    )
                    return
                }
            }

            startDetachWatcherLocked(session, targetDevice)
            startStreamLoopLocked(session, connection, capabilities, targetDevice, selectedInterface)
    }

    override suspend fun capturePair(): CapturePair {
        val session = sessionManager.currentSession
            ?: throw IllegalStateException("Cannot capture pair while disconnected")
        val connection = activeConnection
            ?: throw IllegalStateException("No active USB connection")
        val capabilities = activeCapabilities
            ?: throw IllegalStateException("No negotiated E8 capabilities")

        if (!capabilities.supportsPairedStill) {
            emitDiagnostic(
                session = session,
                stage = DiagnosticStage.PAIR_CAPTURE,
                code = DiagnosticCode.PAIR_UNAVAILABLE,
                source = DiagnosticSource.PAIR_CAPTURE,
                message = "Paired still capture is not supported by negotiated capabilities"
            )
            throw IllegalStateException("Paired still capture unavailable")
        }

        return when (val result = protocolAdapter.capturePair(connection, capabilities)) {
            is ProtocolPairResult.Captured -> {
                if (!sessionManager.isSessionActive(session.id)) {
                    throw CancellationException("Session invalidated during pair capture")
                }
                val nowNanos = clock.elapsedRealtimeNanos()
                CapturePair(
                    thermal = toPreviewFrame(result.thermal, session.id, nowNanos),
                    visible = toPreviewFrame(result.visible, session.id, nowNanos),
                    capturedAtMonotonicNanos = nowNanos
                )
            }
            is ProtocolPairResult.Failed -> {
                emitDiagnostic(
                    session = session,
                    stage = DiagnosticStage.PAIR_CAPTURE,
                    code = result.code,
                    source = DiagnosticSource.PAIR_CAPTURE,
                    message = result.reason,
                    cause = result.cause
                )
                throw IllegalStateException(result.reason, result.cause)
            }
        }
    }

    override suspend fun disconnect() {
        lifecycleMutex.withLock {
            cleanupLocked(emitSessionChanged = false)
            _state.value = E8State.Disconnected
        }
    }

    private fun startDetachWatcherLocked(session: SessionToken, targetDevice: UsbDeviceInfo) {
        detachWatcherJob = scope.launch {
            usbTransport.deviceEvents.collect { event ->
                if (event is UsbDeviceEvent.Detached && event.device.deviceName == targetDevice.deviceName) {
                    if (sessionManager.isSessionActive(session.id)) {
                        emitDiagnostic(
                            session = session,
                            stage = DiagnosticStage.DISCONNECT,
                            code = DiagnosticCode.USB_DISCONNECTED,
                            source = DiagnosticSource.USB_TRANSPORT,
                            message = "USB device ${targetDevice.deviceName} detached during active session",
                            usbContext = targetDevice.toDiagnosticContext(activeInterface)
                        )
                        lifecycleMutex.withLock {
                            if (sessionManager.isSessionActive(session.id)) {
                                cleanupLocked(emitSessionChanged = false)
                                _state.value = E8State.Error(DiagnosticCode.USB_DISCONNECTED.name)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startStreamLoopLocked(
        session: SessionToken,
        connection: UsbConnection,
        capabilities: E8Capabilities,
        device: UsbDeviceInfo,
        iface: UsbInterfaceInfo
    ) {
        streamJob = scope.launch {
            var receivedFirstFrame = false
            val streamStartNanos = clock.elapsedRealtimeNanos()
            var lastFrameNanos = streamStartNanos
            var terminalErrorCode: DiagnosticCode? = null

            while (isActive && sessionManager.isSessionActive(session.id)) {
                when (val read = protocolAdapter.readNextFrame(connection, capabilities, config.readTimeoutMs)) {
                    is ProtocolReadResult.Frame -> {
                        if (!sessionManager.isSessionActive(session.id)) break
                        val nowNanos = clock.elapsedRealtimeNanos()
                        lastFrameNanos = nowNanos
                        if (!receivedFirstFrame) {
                            receivedFirstFrame = true
                            _state.value = E8State.Streaming
                        }
                        val frame = toPreviewFrame(read.frame, session.id, nowNanos)
                        when (read.frame.channel) {
                            E8StreamChannel.THERMAL -> _thermalPreview.tryEmit(frame)
                            E8StreamChannel.VISIBLE -> _visiblePreview.tryEmit(frame)
                        }
                    }
                    ProtocolReadResult.Timeout -> {
                        val nowNanos = clock.elapsedRealtimeNanos()
                        val elapsedSinceStartMs = (nowNanos - streamStartNanos) / 1_000_000L
                        val elapsedSinceLastFrameMs = (nowNanos - lastFrameNanos) / 1_000_000L
                        if (!receivedFirstFrame && elapsedSinceStartMs >= config.firstFrameTimeoutMs) {
                            emitDiagnostic(
                                session = session,
                                stage = DiagnosticStage.STREAM_READ,
                                code = DiagnosticCode.STREAM_FIRST_FRAME_TIMEOUT,
                                source = DiagnosticSource.PROTOCOL_ADAPTER,
                                message = "Timed out waiting for first frame after ${elapsedSinceStartMs}ms",
                                usbContext = device.toDiagnosticContext(iface)
                            )
                            terminalErrorCode = DiagnosticCode.STREAM_FIRST_FRAME_TIMEOUT
                            break
                        } else if (receivedFirstFrame && elapsedSinceLastFrameMs >= config.streamStallTimeoutMs) {
                            emitDiagnostic(
                                session = session,
                                stage = DiagnosticStage.STREAM_READ,
                                code = DiagnosticCode.STREAM_STALLED,
                                source = DiagnosticSource.PROTOCOL_ADAPTER,
                                message = "Stream stalled for ${elapsedSinceLastFrameMs}ms",
                                usbContext = device.toDiagnosticContext(iface)
                            )
                            terminalErrorCode = DiagnosticCode.STREAM_STALLED
                            break
                        }
                    }
                    is ProtocolReadResult.Error -> {
                        emitDiagnostic(
                            session = session,
                            stage = DiagnosticStage.STREAM_READ,
                            code = read.code,
                            source = DiagnosticSource.PROTOCOL_ADAPTER,
                            message = read.reason,
                            cause = read.cause,
                            usbContext = device.toDiagnosticContext(iface)
                        )
                        terminalErrorCode = read.code
                        break
                    }
                }
                // A protocol adapter may return immediately (e.g. a buffered frame or a test
                // transport). Yield so collectors, cancellation and lifecycle work can progress.
                if (isActive && sessionManager.isSessionActive(session.id)) delay(1)
            }

            if (terminalErrorCode != null && sessionManager.isSessionActive(session.id)) {
                lifecycleMutex.withLock {
                    if (sessionManager.isSessionActive(session.id)) {
                        cleanupLocked(emitSessionChanged = false)
                        _state.value = E8State.Error(terminalErrorCode.name)
                    }
                }
            }
        }
    }

    private fun toPreviewFrame(
        decoded: DecodedE8Frame,
        sessionId: String,
        timestampNanos: Long
    ): PreviewFrame {
        val owned = OwnedFrameBuffer(sessionId, decoded.payload)
        synchronized(activeBuffers) {
            activeBuffers.add(owned)
            while (activeBuffers.size > MAX_TRACKED_BUFFERS) {
                activeBuffers.removeAt(0).invalidate()
            }
        }
        return PreviewFrame(
            source = decoded.channel.name,
            width = decoded.width,
            height = decoded.height,
            encoding = decoded.encoding,
            orientationDegrees = decoded.orientationDegrees,
            timestampMonotonicNanos = timestampNanos,
            sessionId = sessionId,
            bytes = owned.readBytesOrNull() ?: ByteArray(0)
        )
    }

    private companion object {
        const val MAX_TRACKED_BUFFERS = 16
    }

    private suspend fun failConnectionLocked(
        session: SessionToken,
        stage: DiagnosticStage,
        code: DiagnosticCode,
        source: DiagnosticSource,
        message: String,
        cause: Throwable? = null,
        usbContext: UsbDiagnosticContext? = null
    ) {
        emitDiagnostic(
            session = session,
            stage = stage,
            code = code,
            source = source,
            message = message,
            cause = cause,
            usbContext = usbContext
        )
        cleanupLocked(emitSessionChanged = false)
        _state.value = E8State.Error(code.name)
    }

    private suspend fun cleanupLocked(emitSessionChanged: Boolean) {
        val previousSession = sessionManager.endSession()
        if (emitSessionChanged && previousSession != null) {
            emitDiagnostic(
                session = previousSession,
                stage = DiagnosticStage.SESSION,
                code = DiagnosticCode.SESSION_CHANGED,
                source = DiagnosticSource.SESSION_MANAGER,
                message = "Previous session ${previousSession.id} ended due to reconnection"
            )
        }

        val callerJob = currentCoroutineContext()[Job]
        streamJob?.let { job ->
            // Terminal stream errors run cleanup from the stream job itself. Cancelling that
            // same job makes the following suspending detach cleanup throw before USB close.
            if (job != callerJob) job.cancelAndJoin()
        }
        streamJob = null

        detachWatcherJob?.let { job ->
            if (job != callerJob) job.cancelAndJoin()
        }
        detachWatcherJob = null

        val conn = activeConnection
        if (conn != null) {
            runCatching { protocolAdapter.stopStreams(conn) }
            activeInterface?.let { iface ->
                runCatching { conn.releaseInterface(iface.id) }
            }
            runCatching { conn.close() }
        }
        activeConnection = null
        activeInterface = null
        activeCapabilities = null

        synchronized(activeBuffers) {
            activeBuffers.forEach { it.invalidate() }
            activeBuffers.clear()
        }
    }

    private fun emitDiagnostic(
        session: SessionToken?,
        stage: DiagnosticStage,
        code: DiagnosticCode,
        source: DiagnosticSource,
        message: String,
        cause: Throwable? = null,
        usbContext: UsbDiagnosticContext? = null
    ) {
        diagnosticSink.emit(
            E8DiagnosticEvent(
                stage = stage,
                code = code,
                source = source,
                sessionId = session?.id,
                elapsedMs = sessionManager.elapsedMs(session),
                message = message,
                cause = cause,
                usbContext = usbContext
            )
        )
    }
}
