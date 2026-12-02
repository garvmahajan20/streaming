package com.streaming.flir.e8.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Typed, nullable metadata decoded from documented FLIR FFF records.
 * Values are never invented when absent or out of bounds.
 */
data class FlirCameraInfoMetadata(
    val cameraModel: String?,
    val cameraPartNumber: String?,
    val softwareVersion: String?
)

data class FlirMeasurementParameters(
    val emissivity: Float?,
    val objectDistanceMeters: Float?,
    val reflectedApparentTempKelvin: Float?,
    val atmosphericTempKelvin: Float?,
    val planckR1: Float?,
    val planckB: Float?,
    val planckF: Float?,
    val planckO: Float?,
    val planckR2: Float?
)

object FlirFffRecordDecoder {

    fun decodeCameraInfo(payload: ByteArray): FlirCameraInfoMetadata? {
        if (payload.size < 256) return null
        val model = readNullTerminatedAscii(payload, 212, 32)
        val partNumber = readNullTerminatedAscii(payload, 244, 16)
        val swVersion = if (payload.size >= 300) readNullTerminatedAscii(payload, 284, 16) else null
        return FlirCameraInfoMetadata(
            cameraModel = model,
            cameraPartNumber = partNumber,
            softwareVersion = swVersion
        )
    }

    fun decodeParameterInfo(payload: ByteArray): FlirMeasurementParameters? {
        if (payload.size < 64) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        return FlirMeasurementParameters(
            emissivity = readFiniteFloat(buf, 0),
            objectDistanceMeters = readFiniteFloat(buf, 4),
            reflectedApparentTempKelvin = readFiniteFloat(buf, 8),
            atmosphericTempKelvin = readFiniteFloat(buf, 12),
            planckR1 = readFiniteFloat(buf, 32),
            planckB = readFiniteFloat(buf, 36),
            planckF = readFiniteFloat(buf, 40),
            planckO = readFiniteFloat(buf, 44),
            planckR2 = readFiniteFloat(buf, 48)
        )
    }

    private fun readFiniteFloat(buf: ByteBuffer, offset: Int): Float? {
        if (offset + 4 > buf.capacity()) return null
        val value = buf.getFloat(offset)
        return if (value.isFinite()) value else null
    }

    private fun readNullTerminatedAscii(data: ByteArray, offset: Int, maxLen: Int): String? {
        if (offset < 0 || offset >= data.size) return null
        val end = (offset + maxLen).coerceAtMost(data.size)
        var nullIdx = offset
        while (nullIdx < end && data[nullIdx] != 0.toByte()) {
            nullIdx++
        }
        val str = data.copyOfRange(offset, nullIdx).decodeToString().trim()
        return str.ifEmpty { null }
    }
}
