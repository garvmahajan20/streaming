package com.pairedcapture.app

import com.streaming.capture.api.*
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CaptureStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun commitCreatesOneReadableMediaEntryAfterRestart() = runBlocking {
        val root = File(temporary.root, "captures")
        val store = CaptureStore(root)
        val committed = store.save(pair(), SourceMode.USB, StudyMetadata("study", null, null), false) { }

        assertTrue(committed.thermal.file.isFile)
        assertTrue(committed.visible.file.isFile)
        assertEquals(1, store.list().size)
        val restarted = CaptureStore(root)
        val recovered = restarted.recoverAndList()
        assertEquals(1, recovered.size)
        assertEquals(PhysicalSourceId.FLIR_E8_THERMAL_UVC, recovered.single().thermal.sourceIdentity)
        assertEquals(7L, recovered.single().thermal.sourceGeneration)
        assertEquals("shared-session", recovered.single().visible.sourceSessionId)
        assertEquals(AcquisitionType.CAMERAX_STILL, recovered.single().visible.acquisitionType)
        assertEquals(byteArrayOf(1, 2, 3).toList(), recovered.single().thermal.file.readBytes().toList())
    }

    @Test fun failedSecondOriginalWriteRollsBackAndRecoveryPublishesNothing() = runBlocking {
        val root = File(temporary.root, "rollback")
        val store = CaptureStore(root)
        val failure = runCatching {
            store.save(pair(), SourceMode.USB, StudyMetadata("", null, null), true) { }
        }.exceptionOrNull()

        assertTrue(failure is CaptureException)
        assertTrue(store.recoverAndList().isEmpty())
        assertFalse(root.listFiles().orEmpty().any { !it.name.startsWith(".") })
    }

    @Test fun cancellationBeforeAtomicCommitRemovesStagedPair() = runBlocking {
        val root = File(temporary.root, "cancelled")
        val store = CaptureStore(root)
        val failure = runCatching {
            store.save(pair(), SourceMode.USB, StudyMetadata("", null, null), false) {
                throw CancellationException("cancel before commit")
            }
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        assertTrue(store.recoverAndList().isEmpty())
        assertFalse(root.listFiles().orEmpty().any { !it.name.startsWith(".") })
    }

    @Test fun storagePreflightWritesAndRemovesProbeWithoutCreatingMedia() {
        val root = File(temporary.root, "preflight")
        val store = CaptureStore(root)
        store.preflightWritable()
        assertTrue(root.isDirectory)
        assertTrue(root.listFiles().orEmpty().isEmpty())
        assertTrue(store.recoverAndList().isEmpty())
    }

    @Test fun deleteOneCaptureRemovesBothOriginalsAndSurvivesRecovery() = runBlocking {
        val root = File(temporary.root, "delete-one")
        val store = CaptureStore(root)
        val first = store.save(pair(), SourceMode.USB, StudyMetadata("", null, null), false) { }
        store.save(pair(), SourceMode.USB, StudyMetadata("", null, null), false) { }

        store.deleteCapture(first.id)

        assertFalse(first.thermal.file.exists())
        assertFalse(first.visible.file.exists())
        assertEquals(1, CaptureStore(root).recoverAndList().size)
    }

    @Test fun clearMediaRemovesCommittedPairsButKeepsStagedDirectoryAndRejectsTraversal() = runBlocking {
        val root = File(temporary.root, "clear-media")
        val store = CaptureStore(root)
        repeat(2) { store.save(pair(), SourceMode.USB, StudyMetadata("", null, null), false) { } }
        val staged = File(root, ".pending-in-flight").apply { mkdirs() }
        File(staged, "partial").writeBytes(byteArrayOf(1))
        val interruptedDelete = File(root, ".deleting-capture-interrupted").apply { mkdirs() }
        File(interruptedDelete, "partial").writeBytes(byteArrayOf(2))

        store.clearMedia()

        assertTrue(store.list().isEmpty())
        assertTrue(staged.exists())
        assertTrue(runCatching { store.deleteCapture("../manifest.json") }.isFailure)
        assertTrue(CaptureStore(root).recoverAndList().isEmpty())
        assertFalse(interruptedDelete.exists())
    }

    private fun pair(): CapturePair {
        val thermal = OriginalImage(
            OwnedBytes(byteArrayOf(1, 2, 3)), Feed.THERMAL, ImageFormat("NV21", 2, 2, 0),
            FrameTiming(100, ANDROID_ARRIVAL_CLOCK), "thermal.bin", "AUSBC callback",
            sourceIdentity = PhysicalSourceId.FLIR_E8_THERMAL_UVC,
            acquisitionType = AcquisitionType.UVC_CALLBACK_PAYLOAD, sourceGeneration = 7, sessionId = "shared-session"
        )
        val visible = OriginalImage(
            OwnedBytes(byteArrayOf(4, 5, 6)), Feed.VISIBLE, ImageFormat("JPEG", 2, 2, 90),
            FrameTiming(110, ANDROID_ARRIVAL_CLOCK), "visible.jpg", "CameraX ImageCapture",
            sourceIdentity = PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB,
            acquisitionType = AcquisitionType.CAMERAX_STILL, sourceGeneration = 2, sessionId = "shared-session"
        )
        return CapturePair(thermal, visible, "shared-session", Instant.parse("2026-12-02T00:00:00Z"),
            PairMethod.NEAREST_FRESH, 10, 50, 40, captureRequestId = "request-1")
    }
}
