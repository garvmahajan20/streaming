package com.pairedcapture.app

/** Converts a genuine NV21 callback payload into display pixels without changing the stored original. */
internal object Nv21PreviewConverter {
    fun toArgb(bytes: ByteArray, width: Int, height: Int): IntArray {
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0) {
            "NV21 dimensions must be positive and even"
        }
        val ySize = width.toLong() * height
        val expectedSize = ySize + ySize / 2
        require(expectedSize == bytes.size.toLong()) {
            "NV21 payload length ${bytes.size} does not match ${width}x$height (${expectedSize} bytes)"
        }
        val pixels = IntArray(width * height)
        for (row in 0 until height) {
            val yRow = row * width
            val chromaRow = (row shr 1) * width
            for (column in 0 until width) {
                val y = (bytes[yRow + column].toInt() and 0xFF) - 16
                val chroma = ySize.toInt() + chromaRow + (column and -2)
                val v = (bytes[chroma].toInt() and 0xFF) - 128
                val u = (bytes[chroma + 1].toInt() and 0xFF) - 128
                val luminance = y.coerceAtLeast(0) * 298
                val red = ((luminance + 409 * v + 128) shr 8).coerceIn(0, 255)
                val green = ((luminance - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                val blue = ((luminance + 516 * u + 128) shr 8).coerceIn(0, 255)
                pixels[yRow + column] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return pixels
    }
}
