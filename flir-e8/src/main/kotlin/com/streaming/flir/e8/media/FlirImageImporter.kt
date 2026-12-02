package com.streaming.flir.e8.media

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class FlirImageKind {
    RADIOMETRIC_THERMAL,
    VISIBLE_JPEG,
    MSX_OR_COMPOSITE,
    RENDERED_NON_RADIOMETRIC,
    UNKNOWN
}

data class FlirImageMetadata(
    val width: Int,
    val height: Int,
    val orientationDegrees: Int,
    val hasExifApp1: Boolean,
    val hasFlirFffApp1: Boolean,
    val exifDateTimeOriginal: String?,
    val isRadiometric: Boolean,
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
 * Imports and validates JPEG images from streams or byte arrays, preserving
 * exact original bytes, extracting SOF dimensions, EXIF orientation, and
 * detecting documented FLIR APP1 FFF headers without inventing calibration data.
 */
object FlirImageImporter {

    private val FLIR_APP1_MAGIC = byteArrayOf(0x46, 0x4C, 0x49, 0x52, 0x00) // "FLIR\0"
    private val FFF_MAGIC = byteArrayOf(0x46, 0x46, 0x46, 0x00) // "FFF\0"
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
        var hasFlirFff = false
        var orientationDegrees = 0

        while (offset + 3 < originalCopy.size) {
            if (originalCopy[offset] != 0xFF.toByte()) {
                offset++
                continue
            }
            val marker = originalCopy[offset + 1].toInt() and 0xFF
            offset += 2

            if (marker == 0xD9 || marker == 0xDA) {
                // EOI or SOS (image scan data follows)
                break
            }
            if (marker == 0x00 || marker == 0x01 || marker in 0xD0..0xD7) {
                continue
            }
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
                        orientationDegrees = parseExifOrientation(
                            originalCopy,
                            payloadStart + EXIF_APP1_MAGIC.size,
                            payloadLength - EXIF_APP1_MAGIC.size
                        ) ?: orientationDegrees
                    } else if (startsWith(originalCopy, payloadStart, payloadLength, FLIR_APP1_MAGIC)) {
                        val fffOffset = payloadStart + FLIR_APP1_MAGIC.size
                        if (payloadLength >= FLIR_APP1_MAGIC.size + 3 + FFF_MAGIC.size &&
                            startsWith(originalCopy, fffOffset + 3, payloadLength - FLIR_APP1_MAGIC.size - 3, FFF_MAGIC)
                        ) {
                            hasFlirFff = true
                        } else if (containsSubarray(originalCopy, payloadStart, payloadLength, FFF_MAGIC)) {
                            hasFlirFff = true
                        }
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

        val kind = when {
            hasFlirFff && width == 320 && height == 240 -> FlirImageKind.RADIOMETRIC_THERMAL
            hasFlirFff -> FlirImageKind.MSX_OR_COMPOSITE
            width == 640 && height == 480 -> FlirImageKind.VISIBLE_JPEG
            else -> FlirImageKind.RENDERED_NON_RADIOMETRIC
        }

        return FlirImageImportResult.Success(
            originalBytes = originalCopy,
            metadata = FlirImageMetadata(
                width = width,
                height = height,
                orientationDegrees = orientationDegrees,
                hasExifApp1 = hasExif,
                hasFlirFffApp1 = hasFlirFff,
                exifDateTimeOriginal = null,
                isRadiometric = hasFlirFff,
                kind = kind
            )
        )
    }

    private fun startsWith(data: ByteArray, start: Int, available: Int, prefix: ByteArray): Boolean {
        if (available < prefix.size || start + prefix.size > data.size) return false
        for (i in prefix.indices) {
            if (data[start + i] != prefix[i]) return false
        }
        return true
    }

    private fun containsSubarray(data: ByteArray, start: Int, length: Int, needle: ByteArray): Boolean {
        val end = (start + length).coerceAtMost(data.size) - needle.size
        for (i in start..end) {
            var match = true
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    private fun parseExifOrientation(data: ByteArray, tiffStart: Int, tiffLength: Int): Int? {
        if (tiffLength < 8 || tiffStart + 8 > data.size) return null
        val order = when {
            data[tiffStart] == 0x49.toByte() && data[tiffStart + 1] == 0x49.toByte() -> ByteOrder.LITTLE_ENDIAN
            data[tiffStart] == 0x4D.toByte() && data[tiffStart + 1] == 0x4D.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val buf = ByteBuffer.wrap(data, tiffStart, tiffLength).order(order)
        val ifdOffset = buf.getInt(4)
        if (ifdOffset < 8 || ifdOffset + 2 > tiffLength) return null
        val entryCount = buf.getShort(ifdOffset).toInt() and 0xFFFF
        for (i in 0 until entryCount) {
            val entryOffset = ifdOffset + 2 + i * 12
            if (entryOffset + 12 > tiffLength) break
            val tag = buf.getShort(entryOffset).toInt() and 0xFFFF
            if (tag == 0x0112) {
                val orientation = buf.getShort(entryOffset + 8).toInt() and 0xFFFF
                return when (orientation) {
                    3 -> 180
                    6 -> 90
                    8 -> 270
                    else -> 0
                }
            }
        }
        return null
    }
}
