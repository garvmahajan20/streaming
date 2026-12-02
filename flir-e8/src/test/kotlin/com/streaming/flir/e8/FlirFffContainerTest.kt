package com.streaming.flir.e8

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.media.FlirFffParseResult
import com.streaming.flir.e8.media.FlirFffParser
import com.streaming.flir.e8.media.FlirRecordType
import com.streaming.flir.e8.media.RawThermalEncoding
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FlirFffContainerTest {

    private fun buildSyntheticFff(width: Int, height: Int, samples: IntArray): ByteArray {
        val rawRecordHeader = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(2, width.toShort())
            putShort(4, height.toShort())
        }.array()
        val rawSampleBytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it.toShort()) }
        }.array()
        val rawRecord = rawRecordHeader + rawSampleBytes

        val headerSize = 64
        val dirSize = 32
        val recordOffset = headerSize + dirSize
        val totalSize = recordOffset + rawRecord.size

        val out = ByteArray(totalSize)
        byteArrayOf(0x46, 0x46, 0x46, 0x00).copyInto(out, 0) // "FFF\0"
        ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(20, 100)        // version
            putInt(24, headerSize) // dirOffset
            putInt(28, 1)          // recordCount
            // Directory entry 0
            putShort(headerSize, FlirRecordType.RAW_DATA.id.toShort())
            putShort(headerSize + 2, 1)
            putInt(headerSize + 4, 1)
            putInt(headerSize + 12, recordOffset)
            putInt(headerSize + 16, rawRecord.size)
        }
        rawRecord.copyInto(out, recordOffset)
        return out
    }

    @Test
    fun `reassembleApp1Segments handles out-of-order segments`() {
        val seg0 = byteArrayOf(0x00, 0x00, 0x02, 0x46, 0x46)
        val seg1 = byteArrayOf(0x00, 0x01, 0x02, 0x46, 0x00)

        val res = FlirFffParser.reassembleApp1Segments(listOf(seg1, seg0))
        assertTrue(res.isSuccess)
        assertArrayEquals(byteArrayOf(0x46, 0x46, 0x46, 0x00), res.getOrThrow())
    }

    @Test
    fun `reassembleApp1Segments rejects missing or duplicate segments`() {
        val seg0 = byteArrayOf(0x00, 0x00, 0x02, 0x01)
        assertTrue(FlirFffParser.reassembleApp1Segments(listOf(seg0)).isFailure)
        assertTrue(FlirFffParser.reassembleApp1Segments(listOf(seg0, seg0)).isFailure)
    }

    @Test
    fun `parseFff extracts synthetic 2x2 16-bit LE RawData samples`() {
        val fff = buildSyntheticFff(2, 2, intArrayOf(1000, 2000, 3000, 4000))
        val res = FlirFffParser.parseFff(fff)

        assertTrue(res is FlirFffParseResult.Success)
        val raw = (res as FlirFffParseResult.Success).container.rawThermal
        assertNotNull(raw)
        assertEquals(2, raw!!.width)
        assertEquals(2, raw.height)
        assertEquals(RawThermalEncoding.RAW_16BIT_LE, raw.encoding)
        assertArrayEquals(intArrayOf(1000, 2000, 3000, 4000), raw.rawSamples)
    }

    @Test
    fun `parseFff rejects invalid FFF magic`() {
        val bad = ByteArray(64)
        val res = FlirFffParser.parseFff(bad)
        assertTrue(res is FlirFffParseResult.Failure)
        assertEquals(DiagnosticCode.FRAME_DECODE_FAILED, (res as FlirFffParseResult.Failure).code)
    }
}
