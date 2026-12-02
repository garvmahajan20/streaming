package com.streaming.flir.e8

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.media.AcquisitionProvenance
import com.streaming.flir.e8.media.FlirImageKind
import com.streaming.flir.e8.media.FlirImageMetadata
import com.streaming.flir.e8.media.FlirPairImporter
import com.streaming.flir.e8.media.ImportedCameraImage
import com.streaming.flir.e8.media.ImportedPairMethod
import com.streaming.flir.e8.media.ImportedPairResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlirPairImporterTest {

    private fun thermalMeta() = FlirImageMetadata(
        width = 320, height = 240, orientationDegrees = 0,
        hasExifApp1 = true, hasFlirFffApp1 = true, make = "FLIR", model = "E8",
        timestamp = null, isRadiometric = true, fffContainer = null,
        kind = FlirImageKind.RADIOMETRIC_THERMAL
    )

    private fun visibleMeta() = FlirImageMetadata(
        width = 640, height = 480, orientationDegrees = 0,
        hasExifApp1 = true, hasFlirFffApp1 = false, make = "FLIR", model = "E8",
        timestamp = null, isRadiometric = false, fffContainer = null,
        kind = FlirImageKind.VISIBLE_JPEG
    )

    private fun msxMeta() = thermalMeta().copy(width = 640, height = 480, kind = FlirImageKind.MSX_OR_COMPOSITE)

    @Test
    fun `pair labels independent imports as INDEPENDENT_TIMESTAMP_MATCHED`() {
        val t = ImportedCameraImage(byteArrayOf(1), thermalMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 1_000L)
        val v = ImportedCameraImage(byteArrayOf(2), visibleMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 1_150L)

        val result = FlirPairImporter.pair(t, v) as ImportedPairResult.Paired
        assertEquals(ImportedPairMethod.INDEPENDENT_TIMESTAMP_MATCHED, result.method)
        assertEquals(150L, result.timestampDeltaMs)
    }

    @Test
    fun `pair rejects MSX composite as independent pair`() {
        val t = ImportedCameraImage(byteArrayOf(1), msxMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 1_000L)
        val v = ImportedCameraImage(byteArrayOf(2), visibleMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 1_000L)

        val result = FlirPairImporter.pair(t, v) as ImportedPairResult.Unpaired
        assertEquals(DiagnosticCode.PAIR_UNAVAILABLE, result.code)
    }

    @Test
    fun `pair rejects missing timestamps`() {
        val t = ImportedCameraImage(byteArrayOf(1), thermalMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, null)
        val v = ImportedCameraImage(byteArrayOf(2), visibleMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 1_000L)

        val result = FlirPairImporter.pair(t, v) as ImportedPairResult.Unpaired
        assertEquals(DiagnosticCode.PAIR_UNAVAILABLE, result.code)
    }

    @Test
    fun `pair rejects timestamps beyond maxSkewMs with PAIR_TOO_FAR_APART`() {
        val t = ImportedCameraImage(byteArrayOf(1), thermalMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 1_000L)
        val v = ImportedCameraImage(byteArrayOf(2), visibleMeta(), AcquisitionProvenance.INDEPENDENT_IMPORT, 5_000L)

        val result = FlirPairImporter.pair(t, v, maxSkewMs = 2_000L) as ImportedPairResult.Unpaired
        assertEquals(DiagnosticCode.PAIR_TOO_FAR_APART, result.code)
    }
}
