package com.streaming.flir.e8.protocol

import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import com.streaming.flir.e8.usb.UsbTransferType

data class UvcFormatSummary(
    val videoControlInterfaces: List<UsbInterfaceInfo>,
    val videoStreamingInterfaces: List<UsbInterfaceInfo>,
    val hasIsochronousEndpoints: Boolean,
    val hasBulkEndpoints: Boolean
) {
    val isUvcCapable: Boolean
        get() = videoControlInterfaces.isNotEmpty() && videoStreamingInterfaces.isNotEmpty()
}

/**
 * Inspects USB device descriptors for UVC VideoControl (0x0E/0x01) and
 * VideoStreaming (0x0E/0x02) interfaces and endpoint transfer types.
 */
object UvcDescriptorParser {

    const val UVC_SUBCLASS_VIDEOCONTROL = 0x01
    const val UVC_SUBCLASS_VIDEOSTREAMING = 0x02

    fun inspect(device: UsbDeviceInfo): UvcFormatSummary {
        val vc = device.interfaces.filter {
            it.interfaceClass == UsbDiscoveryReport.USB_CLASS_VIDEO &&
                it.interfaceSubclass == UVC_SUBCLASS_VIDEOCONTROL
        }
        val vs = device.interfaces.filter {
            it.interfaceClass == UsbDiscoveryReport.USB_CLASS_VIDEO &&
                it.interfaceSubclass == UVC_SUBCLASS_VIDEOSTREAMING
        }
        val allEndpoints = vs.flatMap { it.endpoints }
        return UvcFormatSummary(
            videoControlInterfaces = vc,
            videoStreamingInterfaces = vs,
            hasIsochronousEndpoints = allEndpoints.any { it.type == UsbTransferType.ISOCHRONOUS },
            hasBulkEndpoints = allEndpoints.any { it.type == UsbTransferType.BULK }
        )
    }
}
