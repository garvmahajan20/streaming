package com.pairedcapture.app

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import com.streaming.capture.api.*
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SimulationFaults(
    val freezeThermal: Boolean = false,
    val freezeVisible: Boolean = false,
    val delayVisible: Boolean = false,
    val separateTiming: Boolean = false,
    val malformedVisible: Boolean = false,
    val disconnectCapture: Boolean = false,
    val denyPermission: Boolean = false,
    val failSecondWrite: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class SimulatedE8Source(private val mode: SourceMode) : E8Source, SourceDiagnostics {
    init { require(mode == SourceMode.SIMULATED || mode == SourceMode.REPLAY) }
    private val connection = MutableStateFlow<E8State>(E8State(mode))
    override val state = connection.asStateFlow()
    override val events = MutableSharedFlow<DiagnosticEvent>(extraBufferCapacity = 16)
    val faults = MutableStateFlow(SimulationFaults())
    private val mutex = Mutex()
    private val window = PairWindow()
    private var lastThermal: PreviewFrame? = null
    private var lateThermal: PreviewFrame? = null
    override val thermalPreview = frames(Feed.THERMAL, if (mode == SourceMode.REPLAY) 110 else 95)
    override val visiblePreview = frames(Feed.VISIBLE, if (mode == SourceMode.REPLAY) 110 else 137)

    private fun frames(feed: Feed, period: Long) = connection.flatMapLatest { current ->
        flow {
            val id = current.session ?: return@flow
            if (feed == Feed.THERMAL) {
                val old = mutex.withLock { lateThermal.also { lateThermal = null } }
                if (old != null) emit(old)
            } else if (mode == SourceMode.REPLAY) {
                delay(26)
            }
            var sequence = 0L
            while (connection.value.session == id) {
                val fault = faults.value
                val isThermal = feed == Feed.THERMAL
                val frozen = if (isThermal) fault.freezeThermal else fault.freezeVisible
                if (!frozen) {
                    val frame = render(feed, id, ++sequence)
                    val malformed = !isThermal && fault.malformedVisible
                    if (!isThermal && fault.delayVisible) delay(350)
                    val timing = if (!isThermal && fault.separateTiming) {
                        frame.timing.copy(arrivalNanos = frame.timing.arrivalNanos - 270_000_000L)
                    } else {
                        frame.timing.copy(arrivalNanos = SystemClock.elapsedRealtimeNanos())
                    }
                    val output = frame.copy(
                        pixels = if (malformed) OwnedBytes(byteArrayOf(1, 2, 3)) else frame.pixels,
                        timing = timing
                    )
                    val accepted = mutex.withLock {
                        if (connection.value.session != id) false
                        else {
                            if (isThermal) lastThermal = output
                            if (!malformed) window.add(output)
                            true
                        }
                    }
                    if (accepted) emit(output)
                }
                delay(period)
            }
        }
    }.flowOn(Dispatchers.Default)

    override suspend fun connect() = mutex.withLock {
        if (connection.value.session != null) return@withLock
        if (faults.value.denyPermission) {
            connection.value = E8State(mode, Stage.PERMISSION, usb = UsbInfo(permission = "Simulated denial"))
            events.tryEmit(DiagnosticEvent(Stage.PERMISSION, Code.USB_PERMISSION_DENIED, null, 0, "Injected permission denial"))
            return@withLock
        }
        val id = UUID.randomUUID().toString()
        window.clear()
        connection.value = E8State(
            mode, Stage.STREAMING, id,
            Capabilities(true, true, observedModes = listOf("Separate thermal and visible fixture frames"))
        )
        events.tryEmit(DiagnosticEvent(Stage.STREAMING, Code.THERMAL_RENDERED_ONLY, id, 0, "Fixture stores rendered PNG", Feed.THERMAL))
        Unit
    }

    override suspend fun disconnect() = mutex.withLock {
        window.clear()
        lastThermal = null
        connection.value = E8State(mode)
    }

    override suspend fun capturePair(): CapturePair {
        val result = mutex.withLock {
            val id = connection.value.session
            val selected = window.assess(id, SystemClock.elapsedRealtimeNanos(), faults.value.separateTiming, preferRecent = true)
            val code = selected.problem
            if (code != null) {
                throw CaptureException(DiagnosticEvent(Stage.CAPTURE, code, id, null, selected.detail()))
            }
            CapturePair(
                checkNotNull(selected.thermal).fixtureOriginal(), checkNotNull(selected.visible).fixtureOriginal(),
                checkNotNull(id), Instant.now(), PairMethod.NEAREST_FRESH, selected.offset,
                selected.thermalAge, selected.visibleAge,
                fixtureOrigin = if (mode == SourceMode.REPLAY) "Built-in synthetic timestamped PNG sequence" else "Live generated PNG patterns"
            )
        }
        if (faults.value.disconnectCapture) {
            delay(200)
            mutex.withLock {
                lateThermal = lastThermal
                lastThermal = null
                window.clear()
                connection.value = E8State(mode)
                events.tryEmit(DiagnosticEvent(Stage.CAPTURE, Code.USB_DISCONNECTED, result.session, 200_000_000, "Injected removal"))
            }
        }
        if (connection.value.session != result.session) {
            throw CaptureException(DiagnosticEvent(Stage.CAPTURE, Code.SESSION_CHANGED, result.session, null, "Session changed during capture"))
        }
        return result
    }

    private fun PreviewFrame.fixtureOriginal(): OriginalImage =
        original(if (feed == Feed.THERMAL) "Rendered thermal fixture" else "Visible RGB fixture", AcquisitionType.DISPLAY_DERIVATIVE)
            .copy(sourceIdentity = PhysicalSourceId.UNKNOWN)

    private val replayFrames = mutableMapOf<Pair<Feed, Int>, OwnedBytes>()
    private fun render(feed: Feed, id: String, sequence: Long): PreviewFrame {
        val isThermal = feed == Feed.THERMAL
        val width = if (isThermal) 160 else 240
        val height = if (isThermal) 120 else 160
        val fixtureIndex = ((sequence - 1) % 16).toInt()
        val image = if (mode == SourceMode.REPLAY) synchronized(replayFrames) {
            replayFrames.getOrPut(feed to fixtureIndex) { renderPng(feed, width, height, fixtureIndex + 1L) }
        } else renderPng(feed, width, height, sequence)
        val previewTime = SystemClock.elapsedRealtimeNanos()
        val fixtureTime = if (mode == SourceMode.REPLAY) (sequence - 1) * 110_000_000L +
            if (isThermal) 0L else 26_000_000L else null
        return PreviewFrame(image, feed, ImageFormat("PNG", width, height, if (isThermal) 0 else 90),
            FrameTiming(previewTime, ARRIVAL_CLOCK, fixtureTime, fixtureTime?.let { "Synthetic fixture timeline (ns)" }, true), id, sequence,
            PhysicalSourceId.UNKNOWN, 0L, AcquisitionType.DISPLAY_DERIVATIVE)
    }

    private fun renderPng(feed: Feed, width: Int, height: Int, sequence: Long): OwnedBytes {
        val shift = (sequence % width).toInt()
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            if (feed == Feed.THERMAL) {
                val heat = ((x + shift) * 3 + y * 2) % 256
                Color.rgb(heat, heat / 2, 255 - heat)
            } else {
                val tile = ((x + shift * 2) / 22 + y / 22) % 2
                if (tile == 0) Color.rgb(34, 188, 170) else Color.rgb(21, 45, 73)
            }
        }
        val encoded = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded))
        } finally {
            bitmap.recycle()
        }
        return OwnedBytes(encoded.toByteArray())
    }
}
