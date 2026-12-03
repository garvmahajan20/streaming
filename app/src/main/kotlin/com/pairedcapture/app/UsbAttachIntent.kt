package com.pairedcapture.app

import android.hardware.usb.UsbManager

internal const val FLIR_E8_USB_VENDOR_ID = 0x09CB
internal const val FLIR_E8_USB_PRODUCT_ID = 0x1007

internal enum class UsbAttachIntentStatus { MATCHED_E8, NOT_USB_ATTACH_LAUNCH, DEVICE_MISSING, DEVICE_MISMATCH }

internal data class UsbAttachIntentCheck(
    val status: UsbAttachIntentStatus,
    val deviceId: Int? = null,
    val vendorId: Int? = null,
    val productId: Int? = null
) {
    val passed get() = status == UsbAttachIntentStatus.MATCHED_E8
    val skipped get() = status == UsbAttachIntentStatus.NOT_USB_ATTACH_LAUNCH
    fun asPreflightCheck() = PreflightCheck(
        name = "usbAttachIntent",
        passed = passed,
        skipped = skipped,
        detail = when (status) {
            UsbAttachIntentStatus.MATCHED_E8 -> "Android launched the app for the observed FLIR E8 USB deviceId=$deviceId VID=0x%04X PID=0x%04X".format(vendorId, productId)
            UsbAttachIntentStatus.NOT_USB_ATTACH_LAUNCH -> "App was opened from its launcher; USB attach chooser intent was not used"
            UsbAttachIntentStatus.DEVICE_MISSING -> "USB attach action arrived without a UsbDevice extra"
            UsbAttachIntentStatus.DEVICE_MISMATCH -> "USB attach chooser delivered deviceId=${deviceId ?: "unknown"} VID=${vendorId?.let { "0x%04X".format(it) } ?: "unknown"} PID=${productId?.let { "0x%04X".format(it) } ?: "unknown"}; expected observed FLIR E8 VID=0x09CB PID=0x1007"
        }
    )
}

internal object UsbAttachIntentDetector {
    fun inspect(action: String?, deviceId: Int?, vendorId: Int?, productId: Int?): UsbAttachIntentCheck {
        if (action != UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            return UsbAttachIntentCheck(UsbAttachIntentStatus.NOT_USB_ATTACH_LAUNCH)
        }
        if (deviceId == null || vendorId == null || productId == null) {
            return UsbAttachIntentCheck(UsbAttachIntentStatus.DEVICE_MISSING, deviceId, vendorId, productId)
        }
        val status = if (vendorId == FLIR_E8_USB_VENDOR_ID && productId == FLIR_E8_USB_PRODUCT_ID) {
            UsbAttachIntentStatus.MATCHED_E8
        } else UsbAttachIntentStatus.DEVICE_MISMATCH
        return UsbAttachIntentCheck(status, deviceId, vendorId, productId)
    }
}
