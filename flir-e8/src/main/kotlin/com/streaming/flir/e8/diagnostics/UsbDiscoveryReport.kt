package com.streaming.flir.e8.diagnostics

import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import com.streaming.flir.e8.usb.UsbTransferType

/**
 * Formats USB device, interface, and endpoint descriptors for diagnostics
 * without exposing sensitive fields such as USB serial numbers.
 */
object UsbDiscoveryReport {

    const val USB_CLASS_MASS_STORAGE = 8
    const val USB_CLASS_VIDEO = 14
    const val USB_CLASS_VENDOR_SPECIFIC = 255

    fun describeDevice(device: UsbDeviceInfo): String {
        val vid = formatHex16(device.vendorId)
        val pid = formatHex16(device.productId)
        val mfg = device.manufacturerName ?: "unknown"
        val prod = device.productName ?: "unknown"
        val ifaces = if (device.interfaces.isEmpty()) {
            "none"
        } else {
            device.interfaces.joinToString("; ") { describeInterface(it) }
        }
        return "vid=$vid pid=$pid mfg=\"$mfg\" prod=\"$prod\" " +
            "class=${device.deviceClass}/${device.deviceSubclass}/${device.deviceProtocol} " +
            "interfaces=[$ifaces]"
    }

    fun describeInterface(iface: UsbInterfaceInfo): String {
        val tags = buildList {
            if (iface.interfaceClass == USB_CLASS_VIDEO) add("UVC")
            if (iface.interfaceClass == USB_CLASS_MASS_STORAGE) add("MASS_STORAGE")
            if (iface.interfaceClass == USB_CLASS_VENDOR_SPECIFIC) add("VENDOR_SPECIFIC")
            if (iface.endpoints.any { it.type == UsbTransferType.BULK }) add("BULK")
            if (iface.endpoints.any { it.type == UsbTransferType.INTERRUPT }) add("INTERRUPT")
            if (iface.endpoints.any { it.type == UsbTransferType.ISOCHRONOUS }) add("ISOCHRONOUS")
        }.joinToString(",").ifEmpty { "NONE" }

        val eps = if (iface.endpoints.isEmpty()) {
            "none"
        } else {
            iface.endpoints.joinToString(", ") { ep ->
                "addr=${formatHex8(ep.address)} dir=${ep.direction} type=${ep.type} " +
                    "maxPkt=${ep.maxPacketSize} interval=${ep.interval}"
            }
        }
        return "if=${iface.id} alt=${iface.alternateSetting} " +
            "class=${iface.interfaceClass}/${iface.interfaceSubclass}/${iface.interfaceProtocol} " +
            "caps=[$tags] endpoints=[$eps]"
    }

    private fun formatHex16(value: Int): String =
        "0x%04X".format(value and 0xFFFF)

    private fun formatHex8(value: Int): String =
        "0x%02X".format(value and 0xFF)
}
