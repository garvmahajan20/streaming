package com.streaming.flir.e8.media

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class FlirRecordType(val id: Int) {
    RAW_DATA(0x0001),
    GAIN_DEAD_DATA(0x0005),
    COARSE_DATA(0x0006),
    EMBEDDED_IMAGE(0x000E),
    CAMERA_INFO(0x0020),
    MEASUREMENT_INFO(0x0021),
    PALETTE_INFO(0x0022),
    TEXT_INFO(0x0023),
    PAINT_DATA(0x0028),
    PIP(0x002A),
    GPS_INFO(0x002B),
    PARAMETER_INFO(0x002E),
    UNKNOWN(-1);

    companion object {
        fun fromId(id: Int): FlirRecordType =
            entries.firstOrNull { it.id == id } ?: UNKNOWN
    }
}

data class FlirFffRecord(
    val typeId: Int,
    val type: FlirRecordType,
    val subtype: Int,
    val version: Int,
    val offset: Int,
    val length: Int,
    val payload: ByteArray
)

enum class RawThermalEncoding {
    RAW_16BIT_LE,
    RAW_16BIT_BE,
    PNG,
    UNKNOWN
}

data class FlirRawThermalData(
    val width: Int,
    val height: Int,
    val encoding: RawThermalEncoding,
    val rawPayloadBytes: ByteArray,
    val rawSamples: IntArray?
)

data class FlirFffContainer(
    val version: Int,
    val records: List<FlirFffRecord>,
    val rawThermal: FlirRawThermalData?
)

sealed interface FlirFffParseResult {
    data class Success(val container: FlirFffContainer) : FlirFffParseResult
    data class Failure(val code: DiagnosticCode, val reason: String) : FlirFffParseResult
}

/**
 * Reassembles multi-segment FLIR APP1 payloads and parses the documented
 * FLIR FFF container header, record directory, and RawData record.
 *
 * Reference: ExifTool FLIR.pm (Artistic-2.0 / GPL) & GDAL FLIR JPEG driver.
 */
object FlirFffParser {

    private val FFF_MAGIC = byteArrayOf(0x46, 0x46, 0x46, 0x00) // "FFF\0"
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
    private const val MAX_FFF_PAYLOAD_BYTES = 16 * 1024 * 1024 // 16 MiB safety cap
    private const val FFF_HEADER_SIZE = 64
    private const val FFF_DIR_ENTRY_SIZE = 32

    fun reassembleApp1Segments(segments: List<ByteArray>): Result<ByteArray> {
        if (segments.isEmpty()) {
            return Result.failure(IllegalArgumentException("No FLIR APP1 segments found"))
        }

        val parsed = mutableMapOf<Int, ByteArray>()
        var expectedCount: Int? = null

        for (seg in segments) {
            if (seg.size < 3) {
                return Result.failure(IllegalArgumentException("FLIR APP1 segment too short (${seg.size} bytes)"))
            }
            val chunkIndex = seg[1].toInt() and 0xFF
            val chunkCount = seg[2].toInt() and 0xFF
            if (chunkCount <= 0 || chunkIndex >= chunkCount) {
                return Result.failure(
                    IllegalArgumentException("Invalid FLIR APP1 chunk index=$chunkIndex count=$chunkCount")
                )
            }
            if (expectedCount != null && expectedCount != chunkCount) {
                return Result.failure(
                    IllegalArgumentException("Inconsistent FLIR APP1 chunk count: $expectedCount vs $chunkCount")
                )
            }
            expectedCount = chunkCount
            if (parsed.containsKey(chunkIndex)) {
                return Result.failure(IllegalArgumentException("Duplicate FLIR APP1 chunk index=$chunkIndex"))
            }
            parsed[chunkIndex] = seg.copyOfRange(3, seg.size)
        }

        val totalChunks = expectedCount!!
        if (parsed.size != totalChunks) {
            return Result.failure(
                IllegalArgumentException("Missing FLIR APP1 segments: got ${parsed.size}, expected $totalChunks")
            )
        }

        val totalSize = (0 until totalChunks).sumOf { parsed[it]!!.size }
        if (totalSize > MAX_FFF_PAYLOAD_BYTES) {
            return Result.failure(IllegalArgumentException("FLIR FFF payload exceeds safety cap ($totalSize bytes)"))
        }

        val out = ByteArray(totalSize)
        var pos = 0
        for (i in 0 until totalChunks) {
            val chunk = parsed[i]!!
            chunk.copyInto(out, destinationOffset = pos)
            pos += chunk.size
        }
        return Result.success(out)
    }

    fun parseFff(fffBytes: ByteArray): FlirFffParseResult {
        if (fffBytes.size < FFF_HEADER_SIZE) {
            return FlirFffParseResult.Failure(
                DiagnosticCode.FRAME_DECODE_FAILED,
                "FFF payload too short (${fffBytes.size} bytes)"
            )
        }
        for (i in FFF_MAGIC.indices) {
            if (fffBytes[i] != FFF_MAGIC[i]) {
                return FlirFffParseResult.Failure(
                    DiagnosticCode.FRAME_DECODE_FAILED,
                    "Invalid FFF magic header"
                )
            }
        }

        val buf = ByteBuffer.wrap(fffBytes).order(ByteOrder.BIG_ENDIAN)
        val version = buf.getInt(20)
        val dirOffset = buf.getInt(24)
        val recordCount = buf.getInt(28)

        if (dirOffset < FFF_HEADER_SIZE || recordCount < 0 ||
            dirOffset.toLong() + recordCount.toLong() * FFF_DIR_ENTRY_SIZE > fffBytes.size
        ) {
            return FlirFffParseResult.Failure(
                DiagnosticCode.FRAME_DECODE_FAILED,
                "Malformed FFF directory: offset=$dirOffset count=$recordCount size=${fffBytes.size}"
            )
        }

        val records = ArrayList<FlirFffRecord>(recordCount)
        for (i in 0 until recordCount) {
            val entryPos = dirOffset + i * FFF_DIR_ENTRY_SIZE
            val typeId = buf.getShort(entryPos).toInt() and 0xFFFF
            val subtype = buf.getShort(entryPos + 2).toInt() and 0xFFFF
            val recVersion = buf.getInt(entryPos + 4)
            val recOffset = buf.getInt(entryPos + 12)
            val recLength = buf.getInt(entryPos + 16)

            if (recOffset < 0 || recLength < 0 || recOffset.toLong() + recLength.toLong() > fffBytes.size) {
                return FlirFffParseResult.Failure(
                    DiagnosticCode.FRAME_DECODE_FAILED,
                    "FFF record $i (type=0x%04X) out of bounds: offset=$recOffset len=$recLength".format(typeId)
                )
            }

            records.add(
                FlirFffRecord(
                    typeId = typeId,
                    type = FlirRecordType.fromId(typeId),
                    subtype = subtype,
                    version = recVersion,
                    offset = recOffset,
                    length = recLength,
                    payload = fffBytes.copyOfRange(recOffset, recOffset + recLength)
                )
            )
        }

        val rawRecord = records.firstOrNull { it.type == FlirRecordType.RAW_DATA }
        val rawThermal = if (rawRecord != null) {
            decodeRawDataRecord(rawRecord.payload)
                ?: return FlirFffParseResult.Failure(
                    DiagnosticCode.FRAME_DECODE_FAILED,
                    "Malformed FLIR RawData record (length=${rawRecord.payload.size})"
                )
        } else {
            null
        }

        return FlirFffParseResult.Success(
            FlirFffContainer(
                version = version,
                records = records,
                rawThermal = rawThermal
            )
        )
    }

    private fun decodeRawDataRecord(payload: ByteArray): FlirRawThermalData? {
        if (payload.size < 32) return null
        val leBuf = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val width = leBuf.getShort(2).toInt() and 0xFFFF
        val height = leBuf.getShort(4).toInt() and 0xFFFF
        if (width <= 0 || height <= 0) return null

        val rawBytes = payload.copyOfRange(32, payload.size)
        val isPng = rawBytes.size >= PNG_MAGIC.size &&
            PNG_MAGIC.indices.all { rawBytes[it] == PNG_MAGIC[it] }

        if (isPng) {
            return FlirRawThermalData(
                width = width,
                height = height,
                encoding = RawThermalEncoding.PNG,
                rawPayloadBytes = rawBytes,
                rawSamples = null
            )
        }

        val expectedBytes = width.toLong() * height.toLong() * 2L
        if (rawBytes.size.toLong() != expectedBytes) {
            return null
        }

        val samples = IntArray(width * height)
        val sampleBuf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in samples.indices) {
            samples[i] = sampleBuf.getShort(i * 2).toInt() and 0xFFFF
        }

        return FlirRawThermalData(
            width = width,
            height = height,
            encoding = RawThermalEncoding.RAW_16BIT_LE,
            rawPayloadBytes = rawBytes,
            rawSamples = samples
        )
    }
}
