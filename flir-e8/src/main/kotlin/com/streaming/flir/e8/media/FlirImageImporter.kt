package com.streaming.flir.e8.media

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

enum class FlirImageKind {
    RADIOMETRIC_THERMAL,
    VISIBLE_JPEG,
    MSX_OR_COMPOSITE,
    RENDERED_NON_RADIOMETRIC,
    UNKNOWN
}

data class ExifTimestampInfo(
    val rawDateTimeOriginal: String,
    val subSecTimeOriginal: String?,
    val offsetTimeOriginal: String?,
    val hasTimezoneOffset: Boolean,
    val epochMillisUtc: Long?
)

data class FlirImageMetadata(
    val width: Int,
    val height: Int,
    val orientationDegrees: Int,
    val hasExifApp1: Boolean,
    val hasFlirFffApp1: Boolean,
    val make: String?,
    val model: String?,
    val timestamp: ExifTimestampInfo?,
    val isRadiometric: Boolean,
    val fffContainer: FlirFffContainer?,
    val kind: FlirImageKind
)

sealed interface FlirImageImportResult {
    data class Success(
        val originalBytes: ByteArray,
        val metadata: FlirImageMetadata
    ) : FlirImageImportResult

    data class Failure(
        val code: DiagnosticCode,
        val reason: String
    ) : FlirImageImportResult
}

/**
 * Imports and validates JPEG images from byte arrays, preserving exact original
 * bytes, extracting SOF dimensions, EXIF metadata (endian-aware), and
 * multi-segment FLIR APP1/FFF radiometric containers.
 */
object FlirImageImporter {

    private val FLIR_APP1_MAGIC = byteArrayOf(0x46, 0x4C, 0x49, 0x52, 0x00) // "FLIR\0"
    private val EXIF_APP1_MAGIC = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00) // "Exif\0\0"

    fun importJpeg(bytes: ByteArray): FlirImageImportResult {
        if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) {
            return FlirImageImportResult.Failure(
                code = DiagnosticCode.FRAME_FORMAT_UNSUPPORTED,
                reason = "Input is not a valid JPEG (missing SOI marker 0xFFD8)"
            )
        }

        val originalCopy = bytes.copyOf()
        var offset = 2
        var width = -1
        var height = -1
        var hasExif = false
        var orientationDegrees = 0
        var make: String? = null
        var model: String? = null
        var timestampInfo: ExifTimestampInfo? = null
        val flirSegments = mutableListOf<ByteArray>()

        while (offset + 3 < originalCopy.size) {
            if (originalCopy[offset] != 0xFF.toByte()) {
                offset++
                continue
            }
            val marker = originalCopy[offset + 1].toInt() and 0xFF
            offset += 2

            if (marker == 0xD9 || marker == 0xDA) break
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (offset + 1 >= originalCopy.size) break

            val segmentLength = ((originalCopy[offset].toInt() and 0xFF) shl 8) or
                (originalCopy[offset + 1].toInt() and 0xFF)
            if (segmentLength < 2 || offset + segmentLength > originalCopy.size) {
                return FlirImageImportResult.Failure(
                    code = DiagnosticCode.FRAME_DECODE_FAILED,
                    reason = "Malformed JPEG segment length at offset $offset"
                )
            }

            val payloadStart = offset + 2
            val payloadLength = segmentLength - 2

            when (marker) {
                0xC0, 0xC1, 0xC2 -> {
                    if (payloadLength >= 5) {
                        height = ((originalCopy[payloadStart + 1].toInt() and 0xFF) shl 8) or
                            (originalCopy[payloadStart + 2].toInt() and 0xFF)
                        width = ((originalCopy[payloadStart + 3].toInt() and 0xFF) shl 8) or
                            (originalCopy[payloadStart + 4].toInt() and 0xFF)
                    }
                }
                0xE1 -> {
                    if (startsWith(originalCopy, payloadStart, payloadLength, EXIF_APP1_MAGIC)) {
                        hasExif = true
                        val exif = parseExif(
                            originalCopy,
                            payloadStart + EXIF_APP1_MAGIC.size,
                            payloadLength - EXIF_APP1_MAGIC.size
                        )
                        if (exif != null) {
                            orientationDegrees = exif.orientationDegrees ?: orientationDegrees
                            make = exif.make ?: make
                            model = exif.model ?: model
                            timestampInfo = exif.timestamp ?: timestampInfo
                        }
                    } else if (startsWith(originalCopy, payloadStart, payloadLength, FLIR_APP1_MAGIC)) {
                        flirSegments.add(
                            originalCopy.copyOfRange(
                                payloadStart + FLIR_APP1_MAGIC.size,
                                payloadStart + payloadLength
                            )
                        )
                    }
                }
            }

            offset += segmentLength
        }

        if (width <= 0 || height <= 0) {
            return FlirImageImportResult.Failure(
                code = DiagnosticCode.FRAME_DECODE_FAILED,
                reason = "JPEG missing valid SOF width/height"
            )
        }

        var fffContainer: FlirFffContainer? = null
        if (flirSegments.isNotEmpty()) {
            val reassembled = FlirFffParser.reassembleApp1Segments(flirSegments)
            if (reassembled.isFailure) {
                return FlirImageImportResult.Failure(
                    code = DiagnosticCode.FRAME_DECODE_FAILED,
                    reason = reassembled.exceptionOrNull()?.message ?: "Failed to reassemble FLIR APP1 segments"
                )
            }
            when (val parsed = FlirFffParser.parseFff(reassembled.getOrThrow())) {
                is FlirFffParseResult.Success -> fffContainer = parsed.container
                is FlirFffParseResult.Failure -> return FlirImageImportResult.Failure(parsed.code, parsed.reason)
            }
        }

        val hasValidRawData = fffContainer?.rawThermal != null
        val isFlirMake = make?.contains("FLIR", ignoreCase = true) == true
        val kind = when {
            hasValidRawData && fffContainer?.rawThermal?.width == width && fffContainer.rawThermal.height == height ->
                FlirImageKind.RADIOMETRIC_THERMAL
            hasValidRawData -> FlirImageKind.MSX_OR_COMPOSITE
            isFlirMake && width == 640 && height == 480 -> FlirImageKind.VISIBLE_JPEG
            hasExif -> FlirImageKind.RENDERED_NON_RADIOMETRIC
            else -> FlirImageKind.UNKNOWN
        }

        return FlirImageImportResult.Success(
            originalBytes = originalCopy,
            metadata = FlirImageMetadata(
                width = width,
                height = height,
                orientationDegrees = orientationDegrees,
                hasExifApp1 = hasExif,
                hasFlirFffApp1 = fffContainer != null,
                make = make,
                model = model,
                timestamp = timestampInfo,
                isRadiometric = hasValidRawData,
                fffContainer = fffContainer,
                kind = kind
            )
        )
    }

    private data class ParsedExif(
        val orientationDegrees: Int?,
        val make: String?,
        val model: String?,
        val timestamp: ExifTimestampInfo?
    )

    private fun parseExif(data: ByteArray, tiffStart: Int, tiffLength: Int): ParsedExif? {
        if (tiffLength < 8 || tiffStart + 8 > data.size) return null
        val order = when {
            data[tiffStart] == 0x49.toByte() && data[tiffStart + 1] == 0x49.toByte() -> ByteOrder.LITTLE_ENDIAN
            data[tiffStart] == 0x4D.toByte() && data[tiffStart + 1] == 0x4D.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        // wrap(array, offset, length) retains absolute indices into the full array;
        // slice so TIFF offsets are correctly interpreted relative to the TIFF header.
        val buf = ByteBuffer.wrap(data, tiffStart, tiffLength).slice().order(order)
        val ifd0Offset = buf.getInt(4)
        if (ifd0Offset < 8 || ifd0Offset + 2 > tiffLength) return null

        var orientation: Int? = null
        var make: String? = null
        var model: String? = null
        var exifIfdOffset: Int? = null

        readIfd(buf, tiffStart, tiffLength, ifd0Offset) { tag, type, count, entryOffset ->
            when (tag) {
                0x0112 -> {
                    val v = buf.getShort(entryOffset + 8).toInt() and 0xFFFF
                    orientation = when (v) { 3 -> 180; 6 -> 90; 8 -> 270; else -> 0 }
                }
                0x010F -> make = readAscii(data, buf, tiffStart, tiffLength, type, count, entryOffset)
                0x0110 -> model = readAscii(data, buf, tiffStart, tiffLength, type, count, entryOffset)
                0x8769 -> exifIfdOffset = buf.getInt(entryOffset + 8)
            }
        }

        var dateTimeOriginal: String? = null
        var subSec: String? = null
        var offsetTime: String? = null

        val subIfd = exifIfdOffset
        if (subIfd != null && subIfd >= 8 && subIfd + 2 <= tiffLength) {
            readIfd(buf, tiffStart, tiffLength, subIfd) { tag, type, count, entryOffset ->
                when (tag) {
                    0x9003 -> dateTimeOriginal = readAscii(data, buf, tiffStart, tiffLength, type, count, entryOffset)
                    0x9291 -> subSec = readAscii(data, buf, tiffStart, tiffLength, type, count, entryOffset)
                    0x9011 -> offsetTime = readAscii(data, buf, tiffStart, tiffLength, type, count, entryOffset)
                }
            }
        }

        val ts = dateTimeOriginal?.let { raw ->
            val hasTz = !offsetTime.isNullOrBlank()
            val epochMs = if (hasTz) parseExifOffsetToEpochMs(raw, subSec, offsetTime!!) else null
            ExifTimestampInfo(
                rawDateTimeOriginal = raw,
                subSecTimeOriginal = subSec,
                offsetTimeOriginal = offsetTime,
                hasTimezoneOffset = hasTz,
                epochMillisUtc = epochMs
            )
        }

        return ParsedExif(orientation, make, model, ts)
    }

    private inline fun readIfd(
        buf: ByteBuffer,
        tiffStart: Int,
        tiffLength: Int,
        ifdOffset: Int,
        onEntry: (tag: Int, type: Int, count: Int, entryOffset: Int) -> Unit
    ) {
        if (ifdOffset + 2 > tiffLength) return
        val count = buf.getShort(ifdOffset).toInt() and 0xFFFF
        for (i in 0 until count) {
            val entryOffset = ifdOffset + 2 + i * 12
            if (entryOffset + 12 > tiffLength) break
            val tag = buf.getShort(entryOffset).toInt() and 0xFFFF
            val type = buf.getShort(entryOffset + 2).toInt() and 0xFFFF
            val valCount = buf.getInt(entryOffset + 4)
            onEntry(tag, type, valCount, entryOffset)
        }
    }

    private fun readAscii(
        data: ByteArray,
        buf: ByteBuffer,
        tiffStart: Int,
        tiffLength: Int,
        type: Int,
        count: Int,
        entryOffset: Int
    ): String? {
        if (type != 2 || count <= 0 || count > 256) return null
        val strBytes = if (count <= 4) {
            ByteArray(count) { idx -> data[tiffStart + entryOffset + 8 + idx] }
        } else {
            val valueOffset = buf.getInt(entryOffset + 8)
            if (valueOffset < 0 || valueOffset + count > tiffLength) return null
            data.copyOfRange(tiffStart + valueOffset, tiffStart + valueOffset + count)
        }
        return strBytes.decodeToString().trimEnd('\u0000', ' ')
    }

    private fun parseExifOffsetToEpochMs(raw: String, subSec: String?, offset: String): Long? {
        return runCatching {
            val isoDate = raw.replaceFirst(':', '-').replaceFirst(':', '-').replace(' ', 'T')
            val frac = if (!subSec.isNullOrBlank()) ".${subSec.padEnd(3, '0').take(3)}" else ""
            OffsetDateTime.parse("$isoDate$frac$offset", DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        }.getOrNull()
    }

    private fun startsWith(data: ByteArray, start: Int, available: Int, prefix: ByteArray): Boolean {
        if (available < prefix.size || start + prefix.size > data.size) return false
        for (i in prefix.indices) {
            if (data[start + i] != prefix[i]) return false
        }
        return true
    }
}
