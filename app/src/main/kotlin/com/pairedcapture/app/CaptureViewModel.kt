package com.pairedcapture.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.MediaActionSound
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.streaming.capture.api.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class Picture(val frame: PreviewFrame, val bitmap: Bitmap)
internal data class CaptureUi(
    val mode: SourceMode,
    val stage: Stage,
    val thermal: Picture?,
    val visible: Picture?,
    val thermalStale: Boolean,
    val visibleStale: Boolean,
    val thermalRenderedOnly: Boolean,
    val enabled: Boolean,
    val capturing: Boolean,
    val changing: Boolean,
    val notice: Notice?,
    val details: String?,
    val faults: SimulationFaults,
    val entries: List<MediaEntry>,
    val report: DiagnosticReport
)

internal class CaptureViewModel(application: Application) : AndroidViewModel(application) {
    private val binding = SourceBinding()
    private val store = CaptureStore(File(application.filesDir, "captures"))
    private val diagnostics = Diagnostics()
    private val feeds = mapOf(Feed.THERMAL to Monitor(), Feed.VISIBLE to Monitor())
    private val window = PairWindow()
    private val captureTransaction = PairedCaptureTransaction()
    private val shutterSound = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
    private val mutableMessages = MutableSharedFlow<String>(extraBufferCapacity = 2)
    val messages = mutableMessages.asSharedFlow()
    private var current: E8State = E8State(DEFAULT_SOURCE_MODE)
    private lateinit var source: E8Source
    private var sourceJobs: List<Job> = emptyList()
    private var busy: Job? = null
    private var changing = true
    private var ready = false
    // Lifecycle can resume before asynchronous store recovery/source creation finishes. Retain the
    // latest state so the first USB permission handoff is not lost.
    private val foregroundLifecycle = ForegroundLifecycleState()
    private var visiblePage = true
    private var images = emptyList<MediaEntry>()
    private var activeNotice: DiagnosticEvent? = null
    private var thermalRenderedOnly = false
    private val lastFailureAt = mutableMapOf<Pair<Code, Feed?>, Long>()
    private var lastPair: CapturePair? = null
    private var connectedAt = now()
    private var lastPairProblem: Code? = null
    private var currentFaults = SimulationFaults()
    private var usbAttachIntentCheck = UsbAttachIntentDetector.inspect(null, null, null, null)
    private val usbAttachRescan = UsbAttachRescanState<android.hardware.usb.UsbDevice>()
    private val mutableUi = MutableStateFlow(snapshot())
    val ui = mutableUi.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                images = withContext(Dispatchers.IO) { store.recoverAndList() }
                ready = true
                attach(current.mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unexpected(Stage.STORAGE, e)
            } finally {
                changing = false
                publish()
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(150)
                checkFeedHealth()
                publish()
            }
        }
    }

    override fun onCleared() {
        sourceOrNull()?.let { active ->
            kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
                kotlinx.coroutines.withTimeoutOrNull(3_000) { runCatching { active.disconnect() } }
                (active as? SourceShutdown)?.shutdown()
            }
        }
        shutterSound.release()
    }

    fun setPreviewScreen(active: Boolean) {
        visiblePage = active
        if (active) feeds.values.forEach { it.lastDisplayAt = now() }
    }

    fun changeMode(mode: SourceMode) {
        if (changing || mode == current.mode || !ready || (!BuildConfig.DEBUG && mode != SourceMode.USB)) return
        changing = true
        val pendingOperation = busy
        pendingOperation?.cancel()
        publish()
        viewModelScope.launch {
            try {
                pendingOperation?.join()
                sourceJobs.forEach(Job::cancel)
                if (::source.isInitialized) source.disconnect()
                currentFaults = SimulationFaults()
                diagnostics.reset()
                lastFailureAt.clear()
                lastPair = null
                activeNotice = null
                attach(mode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                unexpected(current.stage, e)
            } finally {
                changing = false
                publish()
            }
        }
    }

    fun retry() {
        if (changing || busy != null || !::source.isInitialized) return
        changing = true
        activeNotice = null
        publish()
        viewModelScope.launch {
            try {
                source.disconnect()
                syncState(source.state.value)
                source.connect()
                syncState(source.state.value)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CaptureException) {
                record(e.event.withTrace(e))
            } catch (e: Exception) {
                unexpected(current.stage, e)
            } finally {
                changing = false
                publish()
            }
        }
    }

    fun runHardwarePreflight() {
        if (!ready || changing || busy != null || !::source.isInitialized) return
        val attached = source
        val reportSession = current.session
        busy = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val checks = (attached as? DiagnosticPreflight)?.runDiagnosticPreflight()?.toMutableList()
                    ?: mutableListOf(PreflightCheck("hardwareSource", false, "Active source does not expose USB hardware preflight"))
                if (current.mode == SourceMode.USB) {
                    checks.add(0, usbAttachIntentCheck.asPreflightCheck())
                    val thermal = feeds.getValue(Feed.THERMAL)
                    checks += E8PowerDiagnostics.telemetryUnavailable()
                    checks += E8PowerDiagnostics.streamEvidence(current.usb.permission, current.usb.selectedDeviceId,
                        current.stage, thermal.received, thermal.picture?.frame?.timing?.ageAt(now()))
                }
                checks += runPreflightCheck("storageWritable") {
                    withContext(Dispatchers.IO) {
                        store.preflightWritable()
                        "CaptureStore directory accepts a synced temporary probe; probe removed; no Media entry created"
                    }
                }
                if (attached === source && current.session == reportSession) {
                    checks.forEach { diagnostics.recordPreflight(it, reportSession) }
                }
            } catch (e: CancellationException) {
                if (attached === source && current.session == reportSession) {
                    diagnostics.recordPreflight(PreflightCheck("preflightCancelled", false,
                        "Preflight was cancelled before all checks finished", e.stackTrace.take(16).map { it.toString() }),
                        reportSession)
                }
                throw e
            } catch (e: Exception) {
                val failure = runPreflightCheck("preflightExecution") { throw e }
                if (attached === source) diagnostics.recordPreflight(failure, reportSession)
            } finally {
                busy = null
                publish()
            }
        }
        busy?.start()
        publish()
    }

    fun onUsbAttachIntent(action: String?, device: android.hardware.usb.UsbDevice?) {
        usbAttachIntentCheck = UsbAttachIntentDetector.inspect(action, device?.deviceId, device?.vendorId, device?.productId)
        if (action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED || device != null) {
            usbAttachRescan.markPending(device)
            val active = sourceOrNull() as? UsbAttachSession
            if (active != null) usbAttachRescan.consumePending()?.let { pending ->
                active.onUsbAttachObserved(pending.device)
            }
        }
    }

    fun recordE8BatteryObservation(level: E8BatteryLevelObserved, charging: E8ChargingObserved) {
        if (current.mode != SourceMode.USB) return
        val thermal = feeds.getValue(Feed.THERMAL)
        diagnostics.recordPreflight(E8PowerDiagnostics.userObservation(level, charging,
            current.usb.permission, current.usb.selectedDeviceId, current.stage, thermal.received,
            thermal.picture?.frame?.timing?.ageAt(now())), current.session)
        publish()
    }

    fun setFaults(faults: SimulationFaults) {
        (sourceOrNull() as? SimulatedE8Source)?.let {
            if (currentFaults.separateTiming != faults.separateTiming) window.clear()
            currentFaults = faults
            it.faults.value = faults
        }
        publish()
    }

    suspend fun focusPhone(frame: PreviewFrame, x: Float, y: Float): String {
        val camera = sourceOrNull() as? PhoneCameraSession ?: return "Rear camera unavailable"
        return try {
            camera.focus(frame, x, y)
            "Focused"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            record(DiagnosticEvent(Stage.STREAMING, Code.UNEXPECTED_FAILURE, frame.session, null,
                "Rear RGB tap-to-focus: $detail", Feed.VISIBLE).withTrace(e), show = false)
            detail
        }
    }

    fun cameraPermissionGranted(granted: Boolean) {
        val active = sourceOrNull() ?: return
        if (!granted) {
            record(DiagnosticEvent(Stage.PERMISSION, Code.PHONE_CAMERA_PERMISSION_REQUIRED, current.session, null,
                "Android rear camera permission was denied; enable Camera in app permissions and retry.", Feed.VISIBLE))
            return
        }
        val session = current.session ?: return
        if (active is PhoneCameraSession) viewModelScope.launch {
            active.startPhoneCamera(session)
            (active as? UsbForegroundSession)?.resumeUsbConnection()
        }
    }

    fun appForegrounded(foreground: Boolean) {
        foregroundLifecycle.update(foreground)
        val active = sourceOrNull() as? PhoneCameraSession ?: return
        val session = current.session ?: return
        viewModelScope.launch {
            if (foreground) {
                active.startPhoneCamera(session)
            } else if (!foreground) active.stopPhoneCamera()
        }
        if (foreground) (active as? UsbForegroundSession)?.let { usb ->
            viewModelScope.launch { usb.resumeUsbConnection() }
        }
    }

    fun capture(study: StudyMetadata) {
        if (!ready || changing || busy != null || !::source.isInitialized) return
        syncState(source.state.value)
        val session = current.session ?: return
        val mode = current.mode
        val assessment = assessment()
        if (!canCapture(assessment)) {
            assessment.problem?.let {
                record(DiagnosticEvent(Stage.CAPTURE, it, session, null, assessment.detail()))
            }
            return
        }
        val failSecond = currentFaults.failSecondWrite
        activeNotice = null
        busy = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // Each concrete source owns acquisition; USB always combines an eligible UVC frame
                // with a genuine CameraX ImageCapture still.
                val entry = captureTransaction.execute(
                    acquire = { source.capturePair() },
                    validate = { candidate -> validatePair(candidate, session).also { lastPair = it } },
                    commit = { pair -> store.save(pair, mode, study, failSecond) { requirePairCurrent(pair, session) } },
                    onCommitted = {
                        shutterSound.play(MediaActionSound.SHUTTER_CLICK)
                        mutableMessages.tryEmit("Capture saved")
                    }
                )
                if (entry != null) images = listOf(entry) + images
            } catch (e: CancellationException) {
                throw e
            } catch (e: CaptureException) {
                record(e.event.withTrace(e))
            } catch (e: Exception) {
                unexpected(Stage.CAPTURE, e)
            } finally {
                busy = null
                publish()
            }
        }
        busy?.start()
        publish()
    }

    fun deleteCapture(id: String) = updateMedia { store.deleteCapture(id) }

    fun clearMedia() = updateMedia { store.clearMedia() }

    private fun updateMedia(operation: () -> Unit) {
        if (!ready || changing) return
        if (busy != null) {
            mutableMessages.tryEmit("Wait for the current capture or storage operation to finish")
            return
        }
        busy = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) { operation() }
                images = withContext(Dispatchers.IO) { store.recoverAndList() }
                mutableMessages.tryEmit("Media updated")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { withContext(Dispatchers.IO) { images = store.recoverAndList() } }
                unexpected(Stage.STORAGE, e)
                mutableMessages.tryEmit("Media could not be updated")
            } finally {
                busy = null
                publish()
            }
        }
        busy?.start()
        publish()
    }

    fun displayed(feed: Feed, session: String, sequence: Long) {
        if (session != current.session) return
        val monitor = feeds.getValue(feed)
        if (sequence <= monitor.lastDisplayedSequence) return
        monitor.displayed++
        monitor.lastDisplayedSequence = sequence
        monitor.lastDisplayAt = now()
        monitor.renderReported = false
    }

    private suspend fun attach(mode: SourceMode) {
        source = binding.create(getApplication(), mode)
        val attached = source
        syncState(attached.state.value, reset = true)
        sourceJobs = buildList {
            add(viewModelScope.launch { attached.state.collect { if (source === attached) syncState(attached.state.value) } })
            if (attached is SourceDiagnostics) {
                add(viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    attached.events.catch { if (source === attached) unexpected(current.stage, it) }
                        .collect { event ->
                            val session = attached.state.value.session
                            if (source === attached && (event.session == null || session == null || event.session == session)) {
                                syncState(attached.state.value)
                                record(event)
                            }
                        }
                })
            }
            add(collectFeed(attached, Feed.THERMAL))
            add(collectFeed(attached, Feed.VISIBLE))
        }
        try {
            attached.connect()
            syncState(attached.state.value)
            // ON_RESUME may have arrived before attach completed; replay it once USB callbacks and
            // the independent CameraX source are initialized.
            if (foregroundLifecycle.shouldResumeAfterSourceAttach()) {
                (attached as? PhoneCameraSession)?.let { phone ->
                    attached.state.value.session?.let { session ->
                        viewModelScope.launch { phone.startPhoneCamera(session) }
                    }
                }
                (attached as? UsbForegroundSession)?.let { usb ->
                    viewModelScope.launch { usb.resumeUsbConnection() }
                }
            }
            usbAttachRescan.consumePending()?.let { pending ->
                (attached as? UsbAttachSession)?.onUsbAttachObserved(pending.device)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: CaptureException) {
            record(e.event.withTrace(e))
        } catch (e: Exception) {
            unexpected(current.stage, e)
        }
    }

    private fun collectFeed(attached: E8Source, feed: Feed): Job = viewModelScope.launch {
        val flow = if (feed == Feed.THERMAL) attached.thermalPreview else attached.visiblePreview
        flow.catch { if (source === attached) unexpected(Stage.STREAMING, it) }.collect { frame ->
            if (source !== attached) return@collect
            syncState(attached.state.value)
            if (frame.session != current.session) return@collect
            val monitor = feeds.getValue(feed)
            monitor.received++
            monitor.bytes = frame.pixels.size
            monitor.actual = "${frame.format.encoding} ${frame.format.width} × ${frame.format.height}"
            val seenAt = now()
            if (monitor.firstDelay == null) monitor.firstDelay = seenAt - connectedAt
            monitor.mostRecent.addLast(seenAt)
            while (monitor.mostRecent.size > 120) monitor.mostRecent.removeFirst()
            if (frame.feed != feed) {
                monitor.lastFrameInvalid = true
                val code = if (frame.feed == Feed.MSX) Code.MSX_MODE_ACTIVE else Code.FRAME_FORMAT_UNSUPPORTED
                record(DiagnosticEvent(Stage.STREAMING, code, current.session, null, "Received ${frame.feed} on $feed output", feed))
                return@collect
            }
            val bitmap = try {
                withContext(Dispatchers.Default) { decode(frame) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (frame.session == attached.state.value.session) {
                    monitor.decodeFailures++
                    monitor.lastFrameInvalid = true
                    val code = if (e is UnsupportedOperationException) Code.FRAME_FORMAT_UNSUPPORTED else Code.FRAME_DECODE_FAILED
                    record(DiagnosticEvent(Stage.STREAMING, code, frame.session, null,
                        "${monitor.actual} · ${frame.pixels.size} bytes · ${e.message}", feed).withTrace(e))
                }
                return@collect
            }
            if (source === attached && current.session == frame.session && attached.state.value.session == frame.session) {
                monitor.decoded++
                monitor.lastFrameInvalid = false
                if ((activeNotice?.source == feed && activeNotice?.code in setOf(
                        Code.STREAM_STALLED, Code.STREAM_FIRST_FRAME_TIMEOUT, Code.FRAME_DECODE_FAILED, Code.FRAME_FORMAT_UNSUPPORTED
                    )) || (feed == Feed.THERMAL && activeNotice?.code in setOf(Code.USB_PERMISSION_PENDING, Code.USB_OPEN_FAILED))) {
                    activeNotice = null
                }
                monitor.picture = Picture(frame, bitmap)
                monitor.stallReported = false
                window.add(frame)
                publish()
            }
        }
    }

    private fun syncState(state: E8State, reset: Boolean = false) {
        val previous = current
        if (reset || state.session != current.session) {
            feeds.values.forEach(Monitor::reset)
            window.clear()
            thermalRenderedOnly = false
            lastPairProblem = null
            connectedAt = now()
            current = state
            if (state.session != null && activeNotice?.code in listOf(Code.USB_DISCONNECTED, Code.SESSION_CHANGED)) {
                activeNotice = null
            }
            if (!reset && previous.session != null && busy != null) {
                record(DiagnosticEvent(Stage.CAPTURE, Code.SESSION_CHANGED, previous.session, null, "The active capture session ended."))
                busy?.cancel()
            }
        } else {
            current = state
        }
        if (state.capabilities.thermalLive && activeNotice?.code in setOf(
                Code.USB_PERMISSION_PENDING, Code.USB_OPEN_FAILED, Code.STREAM_FIRST_FRAME_TIMEOUT
            )) activeNotice = null
        if (reset || state != previous) {
            if (reset || state.stage != previous.stage || state.session != previous.session) diagnostics.stage(state)
            publish()
        }
    }

    private fun requireSession(session: String) {
        if (current.session != session || source.state.value.session != session || changing) {
            throw CaptureException(DiagnosticEvent(Stage.CAPTURE, Code.SESSION_CHANGED, session, null, "Session ended before storage commit"))
        }
    }

    private fun requirePairCurrent(pair: CapturePair, session: String) {
        requireSession(session)
        val guard = sourceOrNull() as? CapturePairCurrentness
        if (guard != null && !guard.isCapturePairCurrent(pair)) {
            throw CaptureException(DiagnosticEvent(Stage.CAPTURE, Code.SESSION_CHANGED, session, null,
                "A source generation changed before atomic capture commit"))
        }
    }

    private fun validatePair(pair: CapturePair, session: String): CapturePair {
        requireSession(session)
        val validated = PairedCaptureValidation.validate(pair, session, current.mode, now())
        requirePairCurrent(validated, session)
        return validated
    }

    private fun assessment() = window.assess(current.session, now(), currentFaults.separateTiming, preferRecent = true)

    private fun canCapture(assessment: PairAssessment): Boolean =
        current.stage == Stage.STREAMING && current.session != null &&
            (current.capabilities.pairedStill ||
                (current.capabilities.thermalLive && current.capabilities.visibleLive &&
                    feeds.values.none { it.lastFrameInvalid } && assessment.problem == null))

    private fun checkFeedHealth() {
        val session = current.session ?: return
        val time = now()
        for ((feed, monitor) in feeds) {
            val age = monitor.picture?.frame?.timing?.ageAt(time)
            val other = if (feed == Feed.THERMAL) Feed.VISIBLE else Feed.THERMAL
            val otherAge = feeds.getValue(other).picture?.frame?.timing?.ageAt(time)
            val live = if (feed == Feed.THERMAL) current.capabilities.thermalLive else current.capabilities.visibleLive
            if (live && age == null && monitor.received == 0L && !monitor.timedOut && time - connectedAt >= 3_000_000_000L) {
                monitor.timedOut = true
                record(DiagnosticEvent(Stage.STREAMING, Code.STREAM_FIRST_FRAME_TIMEOUT, session, time - connectedAt,
                    "Waited ${(time - connectedAt).millis()} · no bytes observed · last stage ${current.stage}", feed))
            }
            if (live && age != null && age > MAX_AGE_NANOS && !monitor.stallReported) {
                monitor.stallReported = true
                record(DiagnosticEvent(Stage.STREAMING, Code.STREAM_STALLED, session, null,
                    "Last frame ${age.millis()} old · ${other.label()} " +
                        (otherAge?.let { if (it <= MAX_AGE_NANOS) "updating (${it.millis()} old)" else "stale (${it.millis()} old)" }
                            ?: "waiting for first frame"), feed))
            }
            val latest = monitor.picture
            if (visiblePage && age != null && age <= MAX_AGE_NANOS && latest != null &&
                latest.frame.sequence > monitor.lastDisplayedSequence && time - maxOf(monitor.lastDisplayAt, connectedAt) > 3_000_000_000L &&
                !monitor.renderReported
            ) {
                monitor.renderReported = true
                record(DiagnosticEvent(Stage.STREAMING, Code.PREVIEW_RENDER_FAILED, session, null,
                    "Received ${monitor.received}, decoded ${monitor.decoded}, displayed ${monitor.displayed}", feed))
            }
        }
        val assessment = assessment()
        if (assessment.problem != lastPairProblem) {
            lastPairProblem = assessment.problem
            if (assessment.problem == Code.PAIR_TOO_FAR_APART ||
                (assessment.problem == Code.PAIR_UNAVAILABLE && assessment.thermal != null && assessment.visible != null)
            ) {
                record(DiagnosticEvent(Stage.CAPTURE, checkNotNull(assessment.problem), session, null, assessment.detail()), show = false)
            }
        }
    }

    private fun record(event: DiagnosticEvent, show: Boolean = true) {
        val time = now()
        val key = event.code to event.source
        val previous = lastFailureAt[key]
        if (event.code !in setOf(Code.MEDIA_ACTION_FAILED, Code.CAPTURE_WRITE_FAILED, Code.UNEXPECTED_FAILURE, Code.USB_DISCONNECTED,
                Code.SESSION_CHANGED, Code.USB_PERMISSION_DENIED) && previous != null && time - previous < 1_000_000_000L) return
        lastFailureAt[key] = time
        diagnostics.record(event)
        if (event.code == Code.THERMAL_RENDERED_ONLY) thermalRenderedOnly = true
        if ((show && event.code !in informationalCodes) || event.code == Code.USB_PERMISSION_PENDING ||
            event.code == Code.MSX_MODE_ACTIVE
        ) activeNotice = event
        publish()
    }

    fun reportFileError(operation: String, feed: Feed?, error: Exception) {
        record(DiagnosticEvent(Stage.STORAGE, Code.MEDIA_ACTION_FAILED, current.session, null,
            "$operation failed: ${error.javaClass.simpleName} · ${error.message ?: "no platform message"}", feed).withTrace(error))
    }

    private fun unexpected(stage: Stage, error: Throwable) {
        record(DiagnosticEvent(stage, Code.UNEXPECTED_FAILURE, current.session, null,
            "${error.javaClass.simpleName} · ${error.message ?: "unknown result"}").withTrace(error))
    }

    private fun snapshot(): CaptureUi {
        val time = now()
        val thermal = feeds.getValue(Feed.THERMAL)
        val visible = feeds.getValue(Feed.VISIBLE)
        val pair = assessment()
        val pairDetails = pair.detail()
        val report = diagnostics.report(current, thermal.status(time, requested(Feed.THERMAL)),
            visible.status(time, requested(Feed.VISIBLE)), pairDetails,
            lastPair?.method ?: if (pair.problem == null) PairMethod.NEAREST_FRESH else null)
        val notice = activeNotice
        val displayNotice = notice?.code?.notice(notice.source) ?: if (current.session != null &&
            (pair.problem == Code.PAIR_TOO_FAR_APART || pair.thermal != null && pair.visible != null && pair.problem != null)
        ) pair.problem?.notice(null) else null
        val details = when {
            notice?.code == Code.UNEXPECTED_FAILURE -> "${notice.stage} · Report ${report.id}"
            notice?.code == Code.USB_DEVICE_UNRECOGNIZED -> report.identity
            notice != null -> notice.result
            displayNotice != null -> pairDetails
            else -> null
        }
        return CaptureUi(current.mode, current.stage, thermal.picture, visible.picture,
            thermal.stale(time), visible.stale(time), thermalRenderedOnly,
            ready && !changing && busy == null && canCapture(pair),
            busy != null, changing, displayNotice, details, currentFaults, images, report)
    }

    private fun requested(feed: Feed): String? {
        if (current.mode == SourceMode.USB || current.session == null) return null
        return if (feed == Feed.THERMAL) "PNG 160 × 120" else "PNG 240 × 160"
    }
    private fun publish() { mutableUi.value = snapshot() }
    private fun sourceOrNull(): E8Source? = if (::source.isInitialized) source else null

    private class Monitor {
        var picture: Picture? = null
        var actual: String? = null
        var bytes: Int? = null
        var received = 0L
        var decoded = 0L
        var displayed = 0L
        var decodeFailures = 0L
        var firstDelay: Long? = null
        var lastDisplayedSequence = 0L
        var lastDisplayAt = 0L
        var stallReported = false
        var timedOut = false
        var renderReported = false
        var lastFrameInvalid = false
        val mostRecent = ArrayDeque<Long>()

        fun reset() {
            picture = null
            actual = null
            bytes = null
            received = 0
            decoded = 0
            displayed = 0
            decodeFailures = 0
            firstDelay = null
            lastDisplayedSequence = 0
            lastDisplayAt = 0
            stallReported = false
            timedOut = false
            renderReported = false
            lastFrameInvalid = false
            mostRecent.clear()
        }

        fun status(now: Long, requested: String?): FeedStatus {
            val arrivals = mostRecent.filter { now - it <= 2_000_000_000L }
            val intervals = arrivals.zipWithNext { a, b -> (b - a).toDouble() }
            val mean = intervals.takeIf { it.isNotEmpty() }?.average()
            val jitter = if (mean != null && intervals.size >= 2)
                kotlin.math.sqrt(intervals.sumOf { (it - mean) * (it - mean) } / intervals.size) else null
            return FeedStatus(requested, actual, bytes, received, decoded, displayed, decodeFailures, firstDelay,
                mean?.takeIf { it > 0 }?.let { 1e9 / it }, picture?.frame?.timing?.ageAt(now),
                jitter?.div(1e6))
        }

        fun stale(now: Long) = picture?.frame?.timing?.ageAt(now)?.let { it > MAX_AGE_NANOS } == true
    }
}

private fun now(): Long = SystemClock.elapsedRealtimeNanos()

private fun decode(frame: PreviewFrame): Bitmap {
    val bytes = frame.pixels.copy()
    if (frame.format.encoding.equals("NV21", ignoreCase = true)) {
        require(bytes.size == frame.format.width * frame.format.height * 3 / 2) { "Malformed NV21 callback length" }
        val encoded = java.io.ByteArrayOutputStream()
        check(YuvImage(bytes, android.graphics.ImageFormat.NV21, frame.format.width, frame.format.height, null)
            .compressToJpeg(Rect(0, 0, frame.format.width, frame.format.height), 90, encoded)) { "NV21 display conversion failed" }
        return checkNotNull(BitmapFactory.decodeByteArray(encoded.toByteArray(), 0, encoded.size())) {
            "Converted UVC callback was not decodable"
        }
    }
    if (frame.format.encoding.uppercase(java.util.Locale.ROOT) !in setOf("PNG", "JPEG", "JPG", "WEBP", "BMP")) {
        throw UnsupportedOperationException("No decoder for ${frame.format.encoding}")
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    check(bounds.outWidth > 0 && bounds.outHeight > 0) { "Decoder rejected the payload" }
    check(bounds.outWidth == frame.format.width && bounds.outHeight == frame.format.height) { "Decoded dimensions differ from frame metadata" }
    var sampleSize = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > 1600) sampleSize *= 2
    return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sampleSize })) { "Decoder returned no bitmap" }
}

internal fun Bitmap.oriented(degrees: Int): Bitmap {
    if (degrees % 360 == 0) return this
    val matrix = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
    return Bitmap.createBitmap(this, 0, 0, width, height, matrix, true)
}

internal fun DiagnosticEvent.withTrace(error: Throwable): DiagnosticEvent =
    copy(exceptionFrames = generateSequence(error) { it.cause }.take(6).flatMap { cause ->
        sequenceOf("${cause.javaClass.name}: ${cause.message ?: "no platform message"}") + cause.stackTrace.take(12).asSequence().map { it.toString() }
    }.toList())
