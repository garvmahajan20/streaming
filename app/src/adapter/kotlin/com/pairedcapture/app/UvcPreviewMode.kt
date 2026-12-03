package com.pairedcapture.app

internal data class UvcPreviewMode(val encoding: String, val width: Int, val height: Int) {
    override fun toString() = "${width}x${height} $encoding"
}

/** UVC VideoStreaming format/frame descriptors belong to the current interface and format. */
internal fun advertisedPreviewModes(bytes: ByteArray): List<UvcPreviewMode> {
    fun u8(i: Int) = bytes[i].toInt() and 255
    fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    val modes = mutableListOf<UvcPreviewMode>()
    var streaming = false
    var encoding: String? = null
    var frameSubtype = -1
    var i = 0
    while (i + 2 <= bytes.size) {
        val length = u8(i)
        if (length < 2 || length > bytes.size - i) break
        val type = u8(i + 1)
        if (type == 4) {
            streaming = length >= 9 && u8(i + 5) == 14 && u8(i + 6) == 2
            encoding = null
        } else if (type == 0x24 && streaming && length >= 3) {
            when (val subtype = u8(i + 2)) {
                4, 0x10 -> {
                    encoding = if (length >= 21) String(bytes, i + 5, 4, Charsets.US_ASCII)
                        .map { if (it in ' '..'~') it else '?' }.joinToString("") else null
                    frameSubtype = if (subtype == 4) 5 else 0x11
                }
                6 -> {
                    encoding = "MJPEG"
                    frameSubtype = 7
                }
                frameSubtype -> if (encoding != null && length >= 9) {
                    val width = u16(i + 5)
                    val height = u16(i + 7)
                    if (width > 0 && height > 0) modes.add(UvcPreviewMode(encoding, width, height))
                }
                else -> encoding = null
            }
        }
        i += length
    }
    return modes.distinct()
}
