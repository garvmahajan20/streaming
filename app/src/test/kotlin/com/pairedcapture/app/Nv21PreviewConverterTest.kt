package com.pairedcapture.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Nv21PreviewConverterTest {
    @Test fun convertsNeutralChromaIntoOpaqueGrayscalePixels() {
        // 2x2 NV21: four Y samples followed by V=128, U=128.
        val argb = Nv21PreviewConverter.toArgb(byteArrayOf(100, 100, 100, 100, 128.toByte(), 128.toByte()), 2, 2)
        assertEquals(4, argb.size)
        assertTrue(argb.all { it ushr 24 == 0xFF })
        assertTrue(argb.all { pixel ->
            val red = pixel shr 16 and 0xFF
            val green = pixel shr 8 and 0xFF
            val blue = pixel and 0xFF
            red == green && green == blue
        })
    }

    @Test fun rejectsMalformedPayloadAndOddDimensions() {
        assertTrue(runCatching { Nv21PreviewConverter.toArgb(ByteArray(5), 2, 2) }.isFailure)
        assertTrue(runCatching { Nv21PreviewConverter.toArgb(ByteArray(6), 3, 2) }.isFailure)
    }
}
