package com.streaming.flir.e8

import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.protocol.UvcDescriptorParser
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbEndpointDirection
import com.streaming.flir.e8.usb.UsbEndpointInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import com.streaming.flir.e8.usb.UsbTransferType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UvcDescriptorParserTest {

    @Test
    fun `inspect detects UVC VideoControl and VideoStreaming with isochronous endpoint`() {
        val device = UsbDeviceInfo(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x09CB,
            productId = 0x1007,
            deviceClass = 0xEF,
            deviceSubclass = 0x02,
            deviceProtocol = 0x01,
            interfaces = listOf(
                UsbInterfaceInfo(0, 0, UsbDiscoveryReport.USB_CLASS_VIDEO, UvcDescriptorParser.UVC_SUBCLASS_VIDEOCONTROL, 0, emptyList()),
                UsbInterfaceInfo(
                    1, 1, UsbDiscoveryReport.USB_CLASS_VIDEO, UvcDescriptorParser.UVC_SUBCLASS_VIDEOSTREAMING, 0,
                    listOf(UsbEndpointInfo(0x81, UsbEndpointDirection.IN, UsbTransferType.ISOCHRONOUS, 1024, 1))
                )
            )
        )

        val summary = UvcDescriptorParser.inspect(device)
        assertTrue(summary.isUvcCapable)
        assertTrue(summary.hasIsochronousEndpoints)
        assertFalse(summary.hasBulkEndpoints)
    }

    @Test
    fun `inspect reports not UVC capable for Mass Storage device`() {
        val device = UsbDeviceInfo(
            deviceName = "/dev/bus/usb/001/003",
            vendorId = 0x09CB,
            productId = 0x1007,
            deviceClass = 0,
            deviceSubclass = 0,
            deviceProtocol = 0,
            interfaces = listOf(
                UsbInterfaceInfo(0, 0, UsbDiscoveryReport.USB_CLASS_MASS_STORAGE, 6, 80, emptyList())
            )
        )

        val summary = UvcDescriptorParser.inspect(device)
        assertFalse(summary.isUvcCapable)
    }
}
