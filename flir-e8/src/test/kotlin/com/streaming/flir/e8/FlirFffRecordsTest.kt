package com.streaming.flir.e8

import com.streaming.flir.e8.media.FlirFffRecordDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class FlirFffRecordsTest {

    @Test
    fun `decodeCameraInfo extracts model partNumber and softwareVersion from synthetic payload`() {
        val payload = ByteArray(300)
        "FLIR E8".encodeToByteArray().copyInto(payload, 212)
        "63908-0805".encodeToByteArray().copyInto(payload, 244)
        "3.12.0".encodeToByteArray().copyInto(payload, 284)

        val info = FlirFffRecordDecoder.decodeCameraInfo(payload)
        assertNotNull(info)
        assertEquals("FLIR E8", info!!.cameraModel)
        assertEquals("63908-0805", info.cameraPartNumber)
        assertEquals("3.12.0", info.softwareVersion)
    }

    @Test
    fun `decodeCameraInfo returns null for truncated payload`() {
        assertNull(FlirFffRecordDecoder.decodeCameraInfo(ByteArray(100)))
    }

    @Test
    fun `decodeParameterInfo extracts finite floats from synthetic payload`() {
        val payload = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFloat(0, 0.95f)
            putFloat(4, 1.0f)
            putFloat(8, 293.15f)
            putFloat(12, 293.15f)
            putFloat(32, 16528.0f)
            putFloat(36, 1428.0f)
            putFloat(40, 1.0f)
            putFloat(44, -1307.0f)
            putFloat(48, 0.012f)
        }.array()

        val params = FlirFffRecordDecoder.decodeParameterInfo(payload)
        assertNotNull(params)
        assertEquals(0.95f, params!!.emissivity!!, 0.0001f)
        assertEquals(1.0f, params.objectDistanceMeters!!, 0.0001f)
        assertEquals(293.15f, params.reflectedApparentTempKelvin!!, 0.01f)
        assertEquals(16528.0f, params.planckR1!!, 0.1f)
    }
}
