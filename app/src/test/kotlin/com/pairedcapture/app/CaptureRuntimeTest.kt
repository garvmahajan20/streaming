package com.pairedcapture.app

import com.streaming.capture.api.*
import java.io.File
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun uvcLifecycleAcceptsOnlyOpenedCurrentGeneration() {
        val gate = UvcCallbackGate()
        gate.begin("session-a", 1)
        assertFalse(gate.accepts("session-a", 1)) // Permission/opening has not completed.
        gate.opened("session-a", 1)
        assertTrue(gate.accepts("session-a", 1))
        gate.stopped("session-a", 1) // CLOSED, ERROR, detach and disconnect all stop delivery.
        assertFalse(gate.accepts("session-a", 1))
        gate.begin("session-b", 2)
        gate.opened("session-b", 2)
        assertFalse(gate.accepts("session-a", 1))
        assertTrue(gate.accepts("session-b", 2))
        gate.invalidate()
        assertFalse(gate.accepts("session-b", 2))
    }

    @Test fun usbSelectionUsesConfiguredIdentityOrRequiresExactlyOneUvcDevice() {
        val unrelated = UvcDeviceCandidate(1, 0x1111, 0x2222, false)
        val cameraA = UvcDeviceCandidate(2, 0x3333, 0x4444, true)
        val cameraB = UvcDeviceCandidate(3, 0x5555, 0x6666, true)
        assertEquals(UvcSelection.Selected(cameraA), UvcDeviceSelector.select(listOf(unrelated, cameraA), -1, -1))
        assertEquals(UvcSelection.Ambiguous(listOf(cameraA, cameraB)),
            UvcDeviceSelector.select(listOf(cameraA, cameraB), -1, -1))
        assertEquals(UvcSelection.Selected(cameraB), UvcDeviceSelector.select(listOf(cameraA, cameraB), 0x5555, 0x6666))
        assertEquals(UvcSelection.Selected(cameraA), UvcDeviceSelector.select(listOf(cameraA, cameraB), 0x3333, -1))
        assertEquals(UvcSelection.Selected(cameraB), UvcDeviceSelector.select(listOf(cameraA, cameraB), -1, 0x6666))
        assertTrue(UvcDeviceSelector.select(listOf(cameraA), 0x9999, 0x6666) is UvcSelection.Missing)
    }

    @Test fun usbPermissionAndConnectionCallbacksAreDeduplicatedButRetryable() {
        val callbacks = UsbCallbackDeduplicator()
        assertTrue(callbacks.beginPermission(7))
        assertFalse(callbacks.beginPermission(7))
        assertTrue(callbacks.permissionResolved(7))
        assertFalse(callbacks.permissionResolved(7))
        assertTrue(callbacks.beginConnection(7))
        assertFalse(callbacks.beginConnection(7))
        callbacks.finishConnection(7)
        assertTrue(callbacks.beginConnection(7))
        callbacks.clear(7)
        assertTrue(callbacks.beginPermission(7))
        callbacks.clearAll()
        assertTrue(callbacks.beginPermission(7))
    }

    @Test fun thermalReadinessRequiresValidNv21AndCapturesNegotiatedCallbackMetadata() {
        val ready = UvcStreamReadiness(1_000L)
        assertNull(ready.firstFrame)
        assertNull(ready.accept("MJPEG", 2, 2, ByteArray(6), 2_000L))
        assertNull(ready.accept("NV21", 2, 2, ByteArray(5), 2_100L))
        val first = ready.accept("NV21", 4, 2, ByteArray(12), 3_000L)!!
        assertEquals("NV21", first.encoding)
        assertEquals(4, first.width)
        assertEquals(2, first.height)
        assertEquals(12, first.byteCount)
        assertEquals(2_000L, first.delayNanos)
        assertEquals(first, ready.firstFrame)
    }

    @Test fun usbForegroundRetryWaitsForDeadlinesAndDoesNotRestartAWorkingStream() {
        assertFalse(UsbResumePolicy.shouldRetry(false, false, false, 0L, 2_000L))
        assertTrue(UsbResumePolicy.shouldRetry(false, false, false, 0L,
            UsbResumePolicy.PERMISSION_CALLBACK_TIMEOUT_MILLIS))
        assertTrue(UsbResumePolicy.shouldRetry(false, false, false, 1L, 1L, permissionGranted = true))
        assertTrue(UsbResumePolicy.shouldRetry(true, false, false, 1L, 1L, permissionGranted = true))
        assertFalse(UsbResumePolicy.shouldRetry(true, true, false, 1L, null, permissionGranted = true))
        assertFalse(UsbResumePolicy.shouldRetry(true, false, false, 9_999L, null))
        assertTrue(UsbResumePolicy.shouldRetry(true, false, false,
            UsbResumePolicy.CAMERA_OPEN_TIMEOUT_MILLIS, null))
        assertFalse(UsbResumePolicy.shouldRetry(true, true, false, 7_999L, null))
        assertTrue(UsbResumePolicy.shouldRetry(true, true, false,
            UsbResumePolicy.FIRST_FRAME_TIMEOUT_MILLIS, null))
        assertFalse(UsbResumePolicy.shouldRetry(true, true, true, 120_000L, null))
        assertTrue(UsbResumePolicy.mayRetryFirstFrame(0))
        assertTrue(UsbResumePolicy.mayRetryFirstFrame(UsbResumePolicy.MAX_AUTOMATIC_FRAME_RECOVERIES - 1))
        assertFalse(UsbResumePolicy.mayRetryFirstFrame(UsbResumePolicy.MAX_AUTOMATIC_FRAME_RECOVERIES))
    }

    @Test fun usbHealthPollRediscoversMissingDeviceAndRestartsOnlyStalledStreams() {
        assertEquals(UsbHealthAction.DISCOVER,
            UsbHealthPolicy.action(deviceVisible = false, cameraPresent = false, cameraOpened = false,
                permissionPending = false, connectionAgeMillis = 20_000, lastFrameAgeMillis = null))
        assertEquals(UsbHealthAction.NONE,
            UsbHealthPolicy.action(deviceVisible = false, cameraPresent = false, cameraOpened = false,
                permissionPending = true, connectionAgeMillis = 20_000, lastFrameAgeMillis = null))
        assertEquals(UsbHealthAction.NONE,
            UsbHealthPolicy.action(deviceVisible = true, cameraPresent = true, cameraOpened = true,
                permissionPending = false, connectionAgeMillis = 20_000, lastFrameAgeMillis = 4_999))
        assertEquals(UsbHealthAction.RESTART_STREAM,
            UsbHealthPolicy.action(deviceVisible = true, cameraPresent = true, cameraOpened = true,
                permissionPending = false, connectionAgeMillis = 20_000, lastFrameAgeMillis = 5_000))
        assertEquals(UsbHealthAction.NONE,
            UsbHealthPolicy.action(deviceVisible = true, cameraPresent = true, cameraOpened = false,
                permissionPending = false, connectionAgeMillis = UsbHealthPolicy.OPEN_CALLBACK_GRACE_MILLIS - 1,
                lastFrameAgeMillis = null))
        assertEquals(UsbHealthAction.RESTART_STREAM,
            UsbHealthPolicy.action(deviceVisible = true, cameraPresent = true, cameraOpened = false,
                permissionPending = false, connectionAgeMillis = UsbHealthPolicy.OPEN_CALLBACK_GRACE_MILLIS,
                lastFrameAgeMillis = null))
    }

    @Test fun usbAttachRescanIsRetainedUntilSourceInitializationFinishes() {
        val state = UsbAttachRescanState<String>()
        assertNull(state.consumePending())
        state.markPending("device-42") // Retain Android's UsbDevice payload until startup completes.
        assertEquals("device-42", state.consumePending()?.device)
        assertNull(state.consumePending())
        state.markPending("device-42")
        state.markPending() // Duplicate action without an extra preserves the device payload.
        assertEquals("device-42", state.consumePending()?.device)
        assertNull(state.consumePending())
    }

    @Test fun foregroundResumeBeforeSourceInitializationIsRetainedUntilAttachCompletes() {
        val lifecycle = ForegroundLifecycleState()
        lifecycle.update(true) // Activity ON_RESUME while CaptureStore recovery is still running.
        assertTrue(lifecycle.shouldResumeAfterSourceAttach())
        lifecycle.update(false)
        assertFalse(lifecycle.shouldResumeAfterSourceAttach())
    }

    @Test fun cameraDeadlinesFailBoundedOperationsAndPreserveCallerCancellation() = runBlocking {
        val timeout = runCatching { withCameraDeadline(5L, "test initialization") { delay(100L); "late" } }.exceptionOrNull()
        assertTrue(timeout is CameraOperationTimeoutException)
        assertTrue(timeout?.message?.contains("test initialization") == true)
        val job = launch { withCameraDeadline(5_000L, "test capture") { kotlinx.coroutines.awaitCancellation() } }
        delay(10L)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test fun failedPreflightCheckKeepsStackTraceAndTimeoutIsFailureNotCancellation() = runBlocking {
        val failed = runPreflightCheck("sample") { error("diagnostic failure") }
        assertFalse(failed.passed)
        assertTrue(failed.detail.contains("diagnostic failure"))
        assertTrue(failed.exceptionFrames.isNotEmpty())
        val timeout = runPreflightCheck("bounded") {
            withCameraDeadline(5L, "bounded check") { delay(100L); "too late" }
        }
        assertFalse(timeout.passed)
        assertTrue(timeout.detail.contains("timed out"))
    }

    @Test fun freshInstallationDefaultsToUsbAndPreflightChecksExportStructuredResults() {
        assertEquals(SourceMode.USB, DEFAULT_SOURCE_MODE)
        val checks = listOf(PreflightCheck("usbHostSupport", true, "present"),
            PreflightCheck("uvcFrameArrival", false, "timed out", listOf("java.lang.TimeoutException")))
        val json = preflightChecksJson(checks)
        assertEquals("PASS", json.getJSONObject(0).getString("status"))
        assertEquals("uvcFrameArrival", json.getJSONObject(1).getString("name"))
        assertEquals("FAIL", json.getJSONObject(1).getString("status"))
        assertEquals("java.lang.TimeoutException", json.getJSONObject(1).getJSONArray("exceptionFrames").getString(0))
    }

    @Test fun batteryDiagnosticSeparatesUnavailableTelemetryFromUserObservationAndStreamEvidence() {
        val telemetry = E8PowerDiagnostics.telemetryUnavailable()
        assertEquals("SKIPPED", telemetry.status)
        assertTrue(telemetry.detail.contains("cannot establish low battery"))

        val noFrames = E8PowerDiagnostics.streamEvidence("Granted", 7, Stage.OPEN, 0, null)
        assertEquals("FAIL", noFrames.status)
        assertTrue(noFrames.detail.contains("battery cause is unconfirmed"))
        val streaming = E8PowerDiagnostics.streamEvidence("Granted", 7, Stage.STREAMING, 12, 25_000_000)
        assertEquals("PASS", streaming.status)
        assertTrue(streaming.detail.contains("does not report battery health"))

        val lowWhileStopped = E8PowerDiagnostics.userObservation(E8BatteryLevelObserved.LOW,
            E8ChargingObserved.CHARGING_FROM_PHONE, "Granted", 7, Stage.OPEN, 0, null)
        assertEquals("SKIPPED", lowWhileStopped.status)
        assertTrue(lowWhileStopped.detail.contains("battery=LOW"))
        assertTrue(lowWhileStopped.detail.contains("charging=CHARGING_FROM_PHONE"))
        assertTrue(lowWhileStopped.detail.contains("plausible, not proven"))

        val lowWhileStreaming = E8PowerDiagnostics.userObservation(E8BatteryLevelObserved.LOW,
            E8ChargingObserved.CHARGING_FROM_PHONE, "Granted", 7, Stage.STREAMING, 12, 25_000_000)
        assertTrue(lowWhileStreaming.detail.contains("UVC frames were received"))
        assertTrue(lowWhileStreaming.detail.contains("has not been shown to stop this stream"))
        assertFalse(lowWhileStreaming.detail.contains("interruption is plausible"))

        val json = preflightChecksJson(listOf(telemetry, noFrames, lowWhileStopped))
        assertEquals("e8BatteryTelemetry", json.getJSONObject(0).getString("name"))
        assertEquals("SKIPPED", json.getJSONObject(0).getString("status"))
        assertTrue(json.getJSONObject(2).getString("detail").contains("validUvcFrames=0"))
    }

    @Test fun cameraPermissionGateAndStillPayloadValidationRejectInvalidResults() {
        CameraPermission.require(true)
        assertTrue(runCatching { CameraPermission.require(false) }.exceptionOrNull() is SecurityException)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        assertEquals(320, RGB_STILL_WIDTH)
        assertEquals(240, RGB_STILL_HEIGHT)
        assertArrayEquals(jpeg, CameraStillPayload.validate(jpeg, 320, 240, 320, 240))
        assertArrayEquals(jpeg, CameraStillPayload.validate(jpeg, 240, 320, 240, 320, 90))
        assertTrue(runCatching { CameraStillPayload.validate(byteArrayOf(1, 2, 3, 4, 5), 320, 240, 320, 240) }.isFailure)
        assertTrue(runCatching { CameraStillPayload.validate(jpeg, 640, 480, 640, 480) }.isFailure)
        assertTrue(runCatching { CameraStillPayload.validate(jpeg, 320, 240, 640, 480) }.isFailure)
    }

    @Test fun cameraStillRequestUsesCaptureRequesterAndProducesCameraXStillProvenance() = runBlocking {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        var requests = 0
        val requester = StillCaptureRequester { callback ->
            requests++
            // The OnePlus report returned portrait buffer dimensions with a 90-degree transform.
            callback(Result.success(StillCaptureResult(jpeg, 240, 320, 240, 320, 90)))
        }
        val frame = requestCameraStill("phone", 3, requester, { "phone" }, { 3L }, { 22L }, { 123L })
        assertEquals(1, requests)
        assertEquals("phone", frame.session)
        assertEquals(22L, frame.sequence)
        assertEquals(PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB, frame.sourceIdentity)
        assertEquals(AcquisitionType.CAMERAX_STILL, frame.acquisitionType)
        assertEquals("JPEG", frame.format.encoding)
        assertEquals(240, frame.format.width)
        assertEquals(320, frame.format.height)
        assertEquals(90, frame.format.orientationDegrees)
        assertEquals(320 to 240, frame.format.orientedDimensions())
        assertArrayEquals(jpeg, frame.pixels.copy())
    }

    @Test fun lateCameraStillCallbacksAreRejectedAndCancellationDoesNotCommit() = runBlocking {
        supervisorScope {
        var callback: ((Result<StillCaptureResult>) -> Unit)? = null
        var currentSession: String? = "phone"
        val requester = StillCaptureRequester { callback = it }
        val stale = async {
            requestCameraStill("phone", 4, requester, { currentSession }, { 4L }, { 1L }, { 100L })
        }
        while (callback == null) kotlinx.coroutines.yield()
        currentSession = "replacement"
        callback!!(Result.success(StillCaptureResult(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3),
            2, 2, 2, 2, 0)))
        assertTrue(runCatching { stale.await() }.exceptionOrNull() is IllegalStateException)

        callback = null
        var commits = 0
        val cancelled = launch {
            val result = requestCameraStill("phone", 5, requester, { "phone" }, { 5L }, { 2L }, { 200L })
            commits++
            assertEquals(AcquisitionType.CAMERAX_STILL, result.acquisitionType)
        }
        while (callback == null) kotlinx.coroutines.yield()
        cancelled.cancel()
        cancelled.join()
        callback!!(Result.success(StillCaptureResult(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3),
            2, 2, 2, 2, 0)))
        assertEquals(0, commits)
        }
    }

    @Test fun callbacksFromEndedPhoneSessionOrGenerationAreRejected() {
        assertTrue(SourceFrameEligibility.matches("phone-session", 7, "phone-session", 7))
        assertFalse(SourceFrameEligibility.matches("phone-session", 7, "phone-session", 8))
        assertFalse(SourceFrameEligibility.matches("phone-session", 7, "new-session", 7))
        assertFalse(SourceFrameEligibility.matches("phone-session", 7, null, 7))
    }

    @Test fun pairedValidationEnforcesFreshnessArrivalSkewSessionAndUsbProvenance() {
        val now = 1_000_000_000L
        val freshAtLimit = pair(thermalAt = 400_000_000L, visibleAt = 400_000_000L)
        assertNotNull(PairedCaptureValidation.validate(freshAtLimit, "session", SourceMode.USB, now))
        assertEquals(Code.PAIR_UNAVAILABLE, failureCode {
            PairedCaptureValidation.validate(pair(thermalAt = 399_999_999L, visibleAt = 400_000_000L),
                "session", SourceMode.USB, now)
        })
        assertNotNull(PairedCaptureValidation.validate(pair(thermalAt = 500_000_000L, visibleAt = 400_000_000L),
            "session", SourceMode.USB, now)) // 100 ms boundary is accepted.
        assertEquals(Code.PAIR_TOO_FAR_APART, failureCode {
            PairedCaptureValidation.validate(pair(thermalAt = 500_000_001L, visibleAt = 400_000_000L),
                "session", SourceMode.USB, now)
        })
        assertEquals(Code.PAIR_UNAVAILABLE, failureCode {
            PairedCaptureValidation.validate(pair().copy(session = "old-session"), "session", SourceMode.USB, now)
        })
        assertEquals(Code.PAIR_UNAVAILABLE, failureCode {
            PairedCaptureValidation.validate(pair().copy(visible = pair().visible.copy(
                sourceIdentity = PhysicalSourceId.FLIR_E8_THERMAL_UVC)), "session", SourceMode.USB, 200)
        })
    }

    @Test fun yuvConversionHonorsBufferPositionRowStridePixelStrideAndCrop() {
        fun plane(bytes: ByteArray, row: Int, pixel: Int) =
            YuvPlaneData(ByteBuffer.wrap(bytes).apply { position(1) }, row, pixel)
        val y = plane(byteArrayOf(99, 0, 1, 2, 3, 99, 4, 5, 6, 7, 99, 8, 9, 10, 11,
            99, 12, 13, 14, 15), row = 5, pixel = 1)
        val u = plane(byteArrayOf(99, 30, 200.toByte(), 31, 200.toByte(), 32, 200.toByte(),
            33, 200.toByte()), row = 4, pixel = 2)
        val v = plane(byteArrayOf(99, 40, 201.toByte(), 41, 201.toByte(), 42, 201.toByte(),
            43, 201.toByte()), row = 4, pixel = 2)
        val converted = Yuv420Converter.toNv21(4, 4, Yuv420Crop(1, 1, 4, 4), y, u, v)!!

        assertEquals(2, converted.width)
        assertEquals(2, converted.height)
        // Crop rounds inward to even coordinates (2,2)-(4,4). V/U are interleaved for NV21.
        assertArrayEquals(byteArrayOf(10, 11, 14, 15, 43, 33), converted.bytes)
    }

    @Test fun pairedTransactionCommitsBothOriginalsAndOnlyThenReturnsMediaEntry() = runBlocking {
        val store = CaptureStore(File(temporary.root, "success"))
        var published = 0
        var shutterFeedback = 0
        val result = PairedCaptureTransaction().execute(
            acquire = { pair() }, validate = { it },
            commit = { candidate -> store.save(candidate, SourceMode.USB, StudyMetadata("", null, null), false) { } },
            onCommitted = { assertEquals(1, store.list().size); shutterFeedback++ }
        )
        if (result != null) published++

        assertNotNull(result)
        assertEquals(1, published)
        assertEquals(1, shutterFeedback)
        assertEquals(1, store.recoverAndList().size)
    }

    @Test fun pairedTransactionStorageFailurePublishesNothingAndCanRetry() = runBlocking {
        val store = CaptureStore(File(temporary.root, "failure"))
        val transaction = PairedCaptureTransaction()
        var feedback = 0
        val failed = runCatching {
            transaction.execute({ pair() }, { it }, { candidate ->
                store.save(candidate, SourceMode.USB, StudyMetadata("", null, null), true) { }
            }, onCommitted = { feedback++ })
        }
        assertTrue(failed.isFailure)
        assertEquals(0, feedback)
        assertTrue(store.recoverAndList().isEmpty())
        val retry = transaction.execute({ pair() }, { it }, { candidate ->
            store.save(candidate, SourceMode.USB, StudyMetadata("", null, null), false) { }
        }, onCommitted = { feedback++ })
        assertNotNull(retry)
        assertEquals(1, feedback)
        assertEquals(1, store.list().size)
    }

    @Test fun cancelledAcquisitionNeverCommitsOrPublishes() = runBlocking {
        val transaction = PairedCaptureTransaction()
        val entered = CompletableDeferred<Unit>()
        val waitForCancel = CompletableDeferred<CapturePair>()
        var commits = 0
        var feedback = 0
        val job = launch {
            transaction.execute(
                acquire = { entered.complete(Unit); waitForCancel.await() },
                validate = { it },
                commit = { commits++; fakeEntry() },
                onCommitted = { feedback++ }
            )
        }
        entered.await()
        job.cancelAndJoin()
        assertEquals(0, commits)
        val validationCancellation = runCatching {
            transaction.execute({ pair() }, { throw CancellationException("cancelled before commit") }, { commits++; fakeEntry() }, { feedback++ })
        }.exceptionOrNull()
        assertTrue(validationCancellation is CancellationException)
        assertEquals(0, commits)
        assertNotNull(transaction.execute({ pair() }, { it }, { commits++; fakeEntry() }, { feedback++ }))
        assertEquals(1, commits)
        assertEquals(1, feedback)
    }

    @Test fun failedAcquisitionAndFailedCommitNeverPlaySuccessFeedback() = runBlocking {
        val transaction = PairedCaptureTransaction()
        var feedback = 0
        val acquisition = runCatching {
            transaction.execute({ error("CameraX still failed") }, { it }, { fakeEntry() }, { feedback++ })
        }.exceptionOrNull()
        assertNotNull(acquisition)
        assertEquals(0, feedback)

        val commit = runCatching {
            transaction.execute({ pair() }, { it }, { error("storage failed") }, { feedback++ })
        }.exceptionOrNull()
        assertNotNull(commit)
        assertEquals(0, feedback)
    }

    @Test fun repeatedShutterPressWhileAcquiringIsIgnoredAndSingleCommitWins() = runBlocking {
        val transaction = PairedCaptureTransaction()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<CapturePair>()
        var captures = 0
        var commits = 0
        var feedback = 0
        val first = launch {
            transaction.execute(
                acquire = { captures++; entered.complete(Unit); release.await() },
                validate = { it },
                commit = { commits++; fakeEntry() },
                onCommitted = { feedback++ }
            )
        }
        entered.await()
        val repeated = transaction.execute({ captures++; pair() }, { it }, { commits++; fakeEntry() }, { feedback++ })
        assertNull(repeated)
        release.complete(pair())
        first.join()
        assertEquals(1, captures)
        assertEquals(1, commits)
        assertEquals(1, feedback)
    }

    private fun failureCode(block: () -> Unit): Code? = (runCatching(block).exceptionOrNull() as? CaptureException)?.event?.code

    private fun pair(thermalAt: Long = 100, visibleAt: Long = 110): CapturePair {
        val thermal = OriginalImage(OwnedBytes(byteArrayOf(1, 2, 3)), Feed.THERMAL,
            ImageFormat("NV21", 2, 2, 0), FrameTiming(thermalAt, ANDROID_ARRIVAL_CLOCK), "thermal.bin", "AUSBC",
            sourceIdentity = PhysicalSourceId.FLIR_E8_THERMAL_UVC, acquisitionType = AcquisitionType.UVC_CALLBACK_PAYLOAD,
            sourceGeneration = 1, sessionId = "session")
        val visible = OriginalImage(OwnedBytes(byteArrayOf(4, 5, 6)), Feed.VISIBLE,
            ImageFormat("JPEG", 2, 2, 0), FrameTiming(visibleAt, ANDROID_ARRIVAL_CLOCK), "visible.jpg", "CameraX",
            sourceIdentity = PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB, acquisitionType = AcquisitionType.CAMERAX_STILL,
            sourceGeneration = 1, sessionId = "session")
        return CapturePair(thermal, visible, "session", Instant.parse("2026-12-02T00:00:00Z"),
            PairMethod.NEAREST_FRESH, 10, 50, 40, captureRequestId = "request")
    }

    private fun fakeEntry() = MediaEntry("id", "date", SourceMode.USB,
        SavedImage(File("thermal"), ImageFormat("NV21", 2, 2, 0), "AUSBC"),
        SavedImage(File("visible"), ImageFormat("JPEG", 2, 2, 0), "CameraX"))
}
