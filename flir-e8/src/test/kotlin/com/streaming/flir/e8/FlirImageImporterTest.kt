package com.streaming.flir.e8

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.media.FlirImageImportResult
import com.streaming.flir.e8.media.FlirImageImporter
import com.streaming.flir.e8.media.FlirImageKind
import com.streaming.flir.e8.media.FlirRecordType
import com.streaming.flir.e8.media.RawThermalEncoding
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FlirImageImporterTest {

    private fun buildSyntheticJpeg(
        width: Int,
        height: Int,
        includeExifOrientation90: Boolean = false,
        includeFlirFffApp1: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(0xFF)
        out.write(0xD8)

        if (includeExifOrientation90) {
            // Minimal TIFF LE header + 1 IFD entry (tag 0x0112 = Orientation, value 6 = 90 deg)
            val exifPayload = byteArrayOf(
                0x45, 0x78, 0x69, 0x66, 0x00, 0x00, // Exif\0\0
                0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00, // II* + offset 8
                0x01, 0x00, // 1 entry
                0x12, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x00, 0x06, 0x00, 0x00, 0x00 // Orientation=6
            )
            val len = exifPayload.size + 2
            out.write(0xFF); out.write(0xE1)
            out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
            out.write(exifPayload)
        }

        if (includeFlirFffApp1) {
            val rawHeader = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(2, width.toShort())
                putShort(4, height.toShort())
            }.array()
            val rawPixels = ByteArray(width * height * 2)
            val rawRecord = rawHeader + rawPixels
            val fffSize = 64 + 32 + rawRecord.size
            val fff = ByteArray(fffSize)
            byteArrayOf(0x46, 0x46, 0x46, 0x00).copyInto(fff, 0)
            ByteBuffer.wrap(fff).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(20, 100)
                putInt(24, 64)
                putInt(28, 1)
                putShort(64, FlirRecordType.RAW_DATA.id.toShort())
                putInt(64 + 12, 96)
                putInt(64 + 16, rawRecord.size)
            }
            rawRecord.copyInto(fff, 96)

            val flirHeader = byteArrayOf(0x46, 0x4C, 0x49, 0x52, 0x00, 0x01, 0x00, 0x01)
            val flirPayload = flirHeader + fff
            val len = flirPayload.size + 2
            out.write(0xFF); out.write(0xE1)
            out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
            out.write(flirPayload)
        }

        // SOF0
        out.write(0xFF); out.write(0xC0)
        out.write(0x00); out.write(0x0B) // length 11
        out.write(0x08) // precision
        out.write((height ushr 8) and 0xFF); out.write(height and 0xFF)
        out.write((width ushr 8) and 0xFF); out.write(width and 0xFF)
        out.write(0x01); out.write(0x01); out.write(0x11); out.write(0x00)

        // EOI
        out.write(0xFF); out.write(0xD9)
        return out.toByteArray()
    }

    @Test
    fun `importJpeg rejects non-JPEG bytes with FRAME_FORMAT_UNSUPPORTED`() {
        val result = FlirImageImporter.importJpeg(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        assertTrue(result is FlirImageImportResult.Failure)
        assertEquals(DiagnosticCode.FRAME_FORMAT_UNSUPPORTED, (result as FlirImageImportResult.Failure).code)
    }

    @Test
    fun `importJpeg rejects malformed segment length with FRAME_DECODE_FAILED`() {
        val malformed = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0x00, 0x50)
        val result = FlirImageImporter.importJpeg(malformed)
        assertTrue(result is FlirImageImportResult.Failure)
        assertEquals(DiagnosticCode.FRAME_DECODE_FAILED, (result as FlirImageImportResult.Failure).code)
    }

    @Test
    fun `importJpeg preserves original bytes and extracts synthetic FLIR FFF 4x2 thermal`() {
        val jpeg = buildSyntheticJpeg(4, 2, includeExifOrientation90 = true, includeFlirFffApp1 = true)
        val result = FlirImageImporter.importJpeg(jpeg)

        assertTrue(result is FlirImageImportResult.Success)
        val success = result as FlirImageImportResult.Success
        assertArrayEquals(jpeg, success.originalBytes)
        assertEquals(4, success.metadata.width)
        assertEquals(2, success.metadata.height)
        assertEquals(90, success.metadata.orientationDegrees)
        assertTrue(success.metadata.hasExifApp1)
        assertTrue(success.metadata.hasFlirFffApp1)
        assertTrue(success.metadata.isRadiometric)
        assertNotNull(success.metadata.fffContainer?.rawThermal)
        assertEquals(RawThermalEncoding.RAW_16BIT_LE, success.metadata.fffContainer?.rawThermal?.encoding)
        assertEquals(FlirImageKind.RADIOMETRIC_THERMAL, success.metadata.kind)
    }

    @Test
    fun `importJpeg classifies arbitrary 640x480 JPEG without FLIR provenance as UNKNOWN`() {
        val jpeg = buildSyntheticJpeg(640, 480, includeExifOrientation90 = false, includeFlirFffApp1 = false)
        val result = FlirImageImporter.importJpeg(jpeg) as FlirImageImportResult.Success

        assertFalse(result.metadata.isRadiometric)
        assertEquals(FlirImageKind.UNKNOWN, result.metadata.kind)
    }
}
