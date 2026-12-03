package com.pairedcapture.app

import java.nio.ByteBuffer

internal data class YuvPlaneData(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)
internal data class Yuv420Crop(val left: Int, val top: Int, val right: Int, val bottom: Int)
internal data class Nv21Image(val bytes: ByteArray, val width: Int, val height: Int)

/** Converts CameraX YUV_420_888 planes without assuming contiguous rows or chroma samples. */
internal object Yuv420Converter {
    fun toNv21(width: Int, height: Int, cropRect: Yuv420Crop, y: YuvPlaneData,
        u: YuvPlaneData, v: YuvPlaneData): Nv21Image? {
        if (width <= 0 || height <= 0) return null
        var left = cropRect.left.coerceIn(0, width - 1)
        var top = cropRect.top.coerceIn(0, height - 1)
        var right = cropRect.right.coerceIn(left + 1, width)
        var bottom = cropRect.bottom.coerceIn(top + 1, height)
        left += left and 1
        top += top and 1
        right -= right and 1
        bottom -= bottom and 1
        val outWidth = right - left
        val outHeight = bottom - top
        if (outWidth <= 0 || outHeight <= 0) return null
        require(outWidth % 2 == 0 && outHeight % 2 == 0)
        val result = ByteArray(outWidth * outHeight * 3 / 2)
        var offset = 0
        for (row in top until bottom) for (col in left until right) {
            result[offset++] = sample(y, col, row)
        }
        offset = outWidth * outHeight
        for (row in top / 2 until bottom / 2) {
            for (col in left / 2 until right / 2) {
                result[offset++] = sample(v, col, row)
                result[offset++] = sample(u, col, row)
            }
        }
        return Nv21Image(result, outWidth, outHeight)
    }

    private fun sample(plane: YuvPlaneData, col: Int, row: Int): Byte {
        require(plane.rowStride > 0 && plane.pixelStride > 0)
        val buffer = plane.buffer
        val index = buffer.position() + row * plane.rowStride + col * plane.pixelStride
        require(index >= buffer.position() && index < buffer.limit()) { "YUV plane is shorter than its stride metadata" }
        return buffer.get(index)
    }
}
