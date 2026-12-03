package com.streaming.flir.e8

import com.streaming.capture.api.E8State
import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.diagnostics.E8DiagnosticEvent
import com.streaming.flir.e8.diagnostics.InMemoryDiagnosticSink
import com.streaming.flir.e8.protocol.DecodedE8Frame
import com.streaming.flir.e8.protocol.E8Capabilities
import com.streaming.flir.e8.protocol.E8ProtocolAdapter
import com.streaming.flir.e8.protocol.E8StreamChannel
import com.streaming.flir.e8.protocol.ProtocolNegotiationResult
import com.streaming.flir.e8.protocol.ProtocolPairResult
import com.streaming.flir.e8.protocol.ProtocolReadResult
import com.streaming.flir.e8.protocol.ProtocolStreamStartResult
import com.streaming.flir.e8.session.MonotonicClock
import com.streaming.flir.e8.session.OwnedFrameBuffer
import com.streaming.flir.e8.usb.UsbConnection
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import com.streaming.flir.e8.usb.UsbPermissionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class E8SourceTest {

    private val sampleDevice = UsbDeviceInfo(
        deviceName = "/dev/bus/usb/001/002",
        vendorId = 0x09CB,
        productId = 0x1007,
        deviceClass = 0,
        deviceSubclass = 0,
        deviceProtocol = 0,
        interfaces = listOf(
            UsbInterfaceInfo(
                id = 0,
                alternateSetting = 0,
                interfaceClass = 255,
                interfaceSubclass = 0,
                interfaceProtocol = 0,
                endpoints = emptyList()
            )
        )
    )

    private class FakeClock : MonotonicClock {
        var nowNanos: Long = 1_000_000_000L
        override fun elapsedRealtimeNanos(): Long = nowNanos
    }

    private class FakeProtocolAdapter(
        var matches: Boolean = true,
        var negotiationResult: ProtocolNegotiationResult = ProtocolNegotiationResult.Supported(
            E8Capabilities(
                supportsThermalLive = true,
                supportsVisibleLive = true,
                supportsPairedStill = true,
                supportsRadiometricData = false,
                thermalWidth = 320,
                thermalHeight = 240,
                visibleWidth = 640,
                visibleHeight = 480,
                thermalEncoding = "Y16",
                visibleEncoding = "RGB"
            )
        ),
        var startResult: ProtocolStreamStartResult = ProtocolStreamStartResult.Started,
        var onRead: suspend () -> ProtocolReadResult = { ProtocolReadResult.Timeout }
    ) : E8ProtocolAdapter {
        var stopCalledCount = 0

        override fun matchesDevice(device: UsbDeviceInfo): Boolean = matches

        override fun selectInterface(device: UsbDeviceInfo): UsbInterfaceInfo? =
            device.interfaces.firstOrNull()

        override suspend fun negotiateCapabilities(
            connection: UsbConnection,
            claimedInterface: UsbInterfaceInfo
        ): ProtocolNegotiationResult = negotiationResult

        override suspend fun startStreams(
            connection: UsbConnection,
            capabilities: E8Capabilities
        ): ProtocolStreamStartResult = startResult

        override suspend fun readNextFrame(
            connection: UsbConnection,
            capabilities: E8Capabilities,
            timeoutMs: Int
        ): ProtocolReadResult = onRead()

        override suspend fun stopStreams(connection: UsbConnection) {
            stopCalledCount++
        }

        override suspend fun capturePair(
            connection: UsbConnection,
            capabilities: E8Capabilities
        ): ProtocolPairResult =
            ProtocolPairResult.Failed(DiagnosticCode.PAIR_UNAVAILABLE, "Not configured")
    }

    @Test
    fun `01 usb host unavailable emits USB_HOST_UNAVAILABLE and Error state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { hostSupported = false }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertTrue(source.state.value is E8State.Error)
        assertEquals(DiagnosticCode.USB_HOST_UNAVAILABLE, sink.events.first().code)
        assertTrue(transport.openedConnections.isEmpty())
    }

    @Test
    fun `02 empty enumeration emits USB_NO_DEVICE and Error state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = emptyList() }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertTrue(source.state.value is E8State.Error)
        assertEquals(DiagnosticCode.USB_NO_DEVICE, sink.events.first().code)
    }

    @Test
    fun `03 unrecognized usb device emits USB_DEVICE_UNRECOGNIZED`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(matches = false), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertTrue(source.state.value is E8State.Error)
        assertEquals(DiagnosticCode.USB_DEVICE_UNRECOGNIZED, sink.events.first().code)
    }

    @Test
    fun `04 permission pending emits USB_PERMISSION_PENDING`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply {
            devices = listOf(sampleDevice)
            permissionGrantedByDefault = false
            permissionRequestResult = UsbPermissionResult.Denied
        }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        val events = mutableListOf<E8DiagnosticEvent>()
        val job = launch { sink.events.take(2).toList(events) }
        advanceUntilIdle()
        job.cancel()
        assertEquals(DiagnosticCode.USB_PERMISSION_PENDING, events[0].code)
    }

    @Test
    fun `05 permission granted proceeds to open and stream`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply {
            devices = listOf(sampleDevice)
            permissionGrantedByDefault = false
            permissionRequestResult = UsbPermissionResult.Granted
        }
        val adapter = FakeProtocolAdapter(
            onRead = {
                ProtocolReadResult.Frame(
                    DecodedE8Frame(E8StreamChannel.THERMAL, 320, 240, "Y16", 0, byteArrayOf(1))
                )
            }
        )
        val source = E8SourceImpl(transport, adapter, ioDispatcher = dispatcher)

        val frameResult = async(start = CoroutineStart.UNDISPATCHED) { source.thermalPreview.first() }
        source.connect()
        val frame = frameResult.await()
        assertEquals("THERMAL", frame.source)
        assertEquals(E8State.Streaming, source.state.value)
        source.disconnect()
    }

    @Test
    fun `06 permission denied emits USB_PERMISSION_DENIED and Error state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply {
            devices = listOf(sampleDevice)
            permissionGrantedByDefault = false
            permissionRequestResult = UsbPermissionResult.Denied
        }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        val events = mutableListOf<E8DiagnosticEvent>()
        val job = launch { sink.events.take(2).toList(events) }
        advanceUntilIdle()
        job.cancel()
        assertEquals(DiagnosticCode.USB_PERMISSION_DENIED, events[1].code)
        assertTrue(source.state.value is E8State.Error)
    }

    @Test
    fun `07 device open failure emits USB_OPEN_FAILED`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply {
            devices = listOf(sampleDevice)
            failOpen = true
        }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.USB_OPEN_FAILED, sink.events.first().code)
        assertTrue(source.state.value is E8State.Error)
    }

    @Test
    fun `08 interface claim failure emits USB_CLAIM_FAILED and closes connection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply {
            devices = listOf(sampleDevice)
            failClaim = true
        }
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.USB_CLAIM_FAILED, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `09 unsupported format emits FRAME_FORMAT_UNSUPPORTED and closes connection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            negotiationResult = ProtocolNegotiationResult.Unsupported(
                DiagnosticCode.FRAME_FORMAT_UNSUPPORTED,
                "Unsupported format"
            )
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, adapter, sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.FRAME_FORMAT_UNSUPPORTED, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `10 first frame timeout emits STREAM_FIRST_FRAME_TIMEOUT and closes connection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            onRead = {
                clock.nowNanos += 1_500_000_000L
                ProtocolReadResult.Timeout
            }
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(
            transport,
            adapter,
            sink,
            clock = clock,
            config = E8SourceConfig(firstFrameTimeoutMs = 2_000L),
            ioDispatcher = dispatcher
        )

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.STREAM_FIRST_FRAME_TIMEOUT, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `11 interrupted usb read emits STREAM_STALLED and closes connection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            onRead = { ProtocolReadResult.Error(DiagnosticCode.STREAM_STALLED, "USB read interrupted") }
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, adapter, sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.STREAM_STALLED, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `12 malformed frame emits FRAME_DECODE_FAILED and closes connection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            onRead = { ProtocolReadResult.Error(DiagnosticCode.FRAME_DECODE_FAILED, "Malformed frame") }
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, adapter, sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.FRAME_DECODE_FAILED, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `13 device removal during streaming emits USB_DISCONNECTED and cleans up`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            onRead = {
                ProtocolReadResult.Frame(
                    DecodedE8Frame(E8StreamChannel.THERMAL, 320, 240, "Y16", 0, byteArrayOf(1, 2))
                )
            }
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, adapter, sink, ioDispatcher = dispatcher)

        source.connect()
        runCurrent()
        transport.emitDetach(sampleDevice)
        advanceUntilIdle()

        assertEquals(DiagnosticCode.USB_DISCONNECTED, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `14 stream stall after first frame emits STREAM_STALLED and closes connection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val clock = FakeClock()
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        var sentFirst = false
        val adapter = FakeProtocolAdapter(
            onRead = {
                if (!sentFirst) {
                    sentFirst = true
                    ProtocolReadResult.Frame(
                        DecodedE8Frame(E8StreamChannel.THERMAL, 320, 240, "Y16", 0, byteArrayOf(1))
                    )
                } else {
                    clock.nowNanos += 3_000_000_000L
                    ProtocolReadResult.Timeout
                }
            }
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(
            transport,
            adapter,
            sink,
            clock = clock,
            config = E8SourceConfig(streamStallTimeoutMs = 5_000L),
            ioDispatcher = dispatcher
        )

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.STREAM_STALLED, sink.events.first().code)
        assertTrue(source.state.value is E8State.Error)
        assertFalse(transport.openedConnections.single().isOpen)
    }

    @Test
    fun `15 independent thermal and visible source handling never swaps channels`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        var toggle = true
        val adapter = FakeProtocolAdapter(
            onRead = {
                toggle = !toggle
                if (toggle) {
                    ProtocolReadResult.Frame(
                        DecodedE8Frame(E8StreamChannel.THERMAL, 320, 240, "Y16", 0, byteArrayOf(10))
                    )
                } else {
                    ProtocolReadResult.Frame(
                        DecodedE8Frame(E8StreamChannel.VISIBLE, 640, 480, "RGB", 90, byteArrayOf(20))
                    )
                }
            }
        )
        val source = E8SourceImpl(transport, adapter, ioDispatcher = dispatcher)

        val thermalResult = async(start = CoroutineStart.UNDISPATCHED) { source.thermalPreview.first() }
        val visibleResult = async(start = CoroutineStart.UNDISPATCHED) { source.visiblePreview.first() }
        source.connect()
        val t = thermalResult.await()
        val v = visibleResult.await()

        assertEquals("THERMAL", t.source)
        assertEquals(320, t.format.width)
        assertEquals("VISIBLE", v.source)
        assertEquals(640, v.format.width)
        source.disconnect()
    }

    @Test
    fun `16 old session callback cannot enter new session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val gate = CompletableDeferred<Unit>()
        var sessionCount = 0
        val adapter = FakeProtocolAdapter(
            onRead = {
                sessionCount++
                if (sessionCount == 2) {
                    gate.await()
                }
                ProtocolReadResult.Frame(
                    DecodedE8Frame(E8StreamChannel.THERMAL, 320, 240, "Y16", 0, byteArrayOf(sessionCount.toByte()))
                )
            }
        )
        val source = E8SourceImpl(transport, adapter, ioDispatcher = dispatcher)

        var frameResult = async(start = CoroutineStart.UNDISPATCHED) { source.thermalPreview.first() }
        source.connect()
        val firstSessionFrame = frameResult.await()
        frameResult = async(start = CoroutineStart.UNDISPATCHED) { source.thermalPreview.first() }
        // The second read is held while disconnect tears down the first session.
        testScheduler.runCurrent()
        source.disconnect()
        frameResult.cancel()
        frameResult = async(start = CoroutineStart.UNDISPATCHED) { source.thermalPreview.first() }
        source.connect()
        gate.complete(Unit)
        val secondSessionFrame = frameResult.await()

        assertNotEquals(firstSessionFrame.sessionId, secondSessionFrame.sessionId)
        source.disconnect()
    }

    @Test
    fun `17 repeated connect and disconnect closes prior connections and resets state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            onRead = {
                ProtocolReadResult.Frame(
                    DecodedE8Frame(E8StreamChannel.THERMAL, 320, 240, "Y16", 0, byteArrayOf(1))
                )
            }
        )
        val source = E8SourceImpl(transport, adapter, ioDispatcher = dispatcher)

        repeat(3) {
            val frameResult = async(start = CoroutineStart.UNDISPATCHED) { source.thermalPreview.first() }
            source.connect()
            frameResult.await()
            source.disconnect()
            assertEquals(E8State.Disconnected, source.state.value)
        }
        assertEquals(3, transport.openedConnections.size)
        assertTrue(transport.openedConnections.all { !it.isOpen && it.closedCount == 1 })
    }

    @Test
    fun `18 cancellation during permission request cleans up and resets state to Disconnected`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val permissionGate = CompletableDeferred<UsbPermissionResult>()
        val transport = object : FakeUsbTransport() {
            override suspend fun requestPermission(device: UsbDeviceInfo): UsbPermissionResult =
                permissionGate.await()
        }.apply {
            devices = listOf(sampleDevice)
            permissionGrantedByDefault = false
        }
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), ioDispatcher = dispatcher)

        val job = launch { source.connect() }
        advanceUntilIdle()
        job.cancel()
        advanceUntilIdle()

        assertEquals(E8State.Disconnected, source.state.value)
        assertTrue(transport.openedConnections.isEmpty())
    }

    @Test
    fun `19 cancellation during device opening resets state to Disconnected`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val source = E8SourceImpl(transport, FakeProtocolAdapter(), ioDispatcher = dispatcher)

        val job = launch { source.connect() }
        job.cancel()
        advanceUntilIdle()

        assertEquals(E8State.Disconnected, source.state.value)
    }

    @Test
    fun `20 buffer invalidation prevents reading after invalidation`() {
        val buffer = OwnedFrameBuffer("s1", byteArrayOf(1, 2, 3))
        assertTrue(buffer.isValid)
        assertArrayEquals(byteArrayOf(1, 2, 3), buffer.readBytesOrNull())
        buffer.invalidate()
        assertFalse(buffer.isValid)
        assertNull(buffer.readBytesOrNull())
    }

    @Test
    fun `21 resource cleanup after terminal stream start failure`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FakeUsbTransport().apply { devices = listOf(sampleDevice) }
        val adapter = FakeProtocolAdapter(
            startResult = ProtocolStreamStartResult.Failed(
                DiagnosticCode.STREAM_START_FAILED,
                "Start failed"
            )
        )
        val sink = InMemoryDiagnosticSink()
        val source = E8SourceImpl(transport, adapter, sink, ioDispatcher = dispatcher)

        source.connect()
        advanceUntilIdle()

        assertEquals(DiagnosticCode.STREAM_START_FAILED, sink.events.first().code)
        assertFalse(transport.openedConnections.single().isOpen)
    }
}
