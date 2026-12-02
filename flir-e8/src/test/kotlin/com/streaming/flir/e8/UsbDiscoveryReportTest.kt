package com.streaming.flir.e8

import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbEndpointDirection
import com.streaming.flir.e8.usb.UsbEndpointInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import com.streaming.flir.e8.usb.UsbTransferType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbDiscoveryReportTest {

    @Test
    fun `describeDevice formats hex VID PID interfaces endpoints and excludes serialNumber`() {
        val device = UsbDeviceInfo(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x09CB,
            productId = 0x1007,
            deviceClass = 0,
            deviceSubclass = 0,
            deviceProtocol = 0,
            manufacturerName = null,
            productName = null,
            serialNumber = "SECRET-SERIAL-12345",
            interfaces = listOf(
                UsbInterfaceInfo(
                    id = 0,
                    alternateSetting = 0,
                    interfaceClass = UsbDiscoveryReport.USB_CLASS_MASS_STORAGE,
                    interfaceSubclass = 6,
                    interfaceProtocol = 80,
                    endpoints = listOf(
                        UsbEndpointInfo(0x81, UsbEndpointDirection.IN, UsbTransferType.BULK, 512, 0),
                        UsbEndpointInfo(0x02, UsbEndpointDirection.OUT, UsbTransferType.BULK, 512, 0)
                    )
                ),
                UsbInterfaceInfo(
                    id = 1,
                    alternateSetting = 0,
                    interfaceClass = UsbDiscoveryReport.USB_CLASS_VIDEO,
                    interfaceSubclass = 1,
                    interfaceProtocol = 0,
                    endpoints = listOf(
                        UsbEndpointInfo(0x83, UsbEndpointDirection.IN, UsbTransferType.ISOCHRONOUS, 1024, 1)
                    )
                )
            )
        )

        val summary = UsbDiscoveryReport.describeDevice(device)

        assertTrue(summary.contains("vid=0x09CB"))
        assertTrue(summary.contains("pid=0x1007"))
        assertTrue(summary.contains("mfg=\"unknown\""))
        assertTrue(summary.contains("prod=\"unknown\""))
        assertTrue(summary.contains("MASS_STORAGE"))
        assertTrue(summary.contains("UVC"))
        assertTrue(summary.contains("addr=0x81"))
        assertTrue(summary.contains("ISOCHRONOUS"))
        assertFalse(summary.contains("SECRET-SERIAL-12345"))
    }
}
