package com.streaming.flir.e8

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.protocol.FlirUsbProtocolRouter
import com.streaming.flir.e8.protocol.ProtocolNegotiationResult
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlirUsbProtocolRouterTest {

    private fun deviceWithInterfaces(vararg classes: Int): UsbDeviceInfo =
        UsbDeviceInfo(
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x09CB,
            productId = 0x1007,
            deviceClass = 0,
            deviceSubclass = 0,
            deviceProtocol = 0,
            interfaces = classes.mapIndexed { idx, cls ->
                UsbInterfaceInfo(idx, 0, cls, 0, 0, emptyList())
            }
        )

    @Test
    fun `selectInterface prioritizes UVC then Mass Storage then Vendor Specific`() {
        val router = FlirUsbProtocolRouter()
        val dev = deviceWithInterfaces(
            UsbDiscoveryReport.USB_CLASS_VENDOR_SPECIFIC,
            UsbDiscoveryReport.USB_CLASS_MASS_STORAGE,
            UsbDiscoveryReport.USB_CLASS_VIDEO
        )
        assertEquals(UsbDiscoveryReport.USB_CLASS_VIDEO, router.selectInterface(dev)?.interfaceClass)
    }

    @Test
    fun `negotiateCapabilities reports STREAM_MODE_UNAVAILABLE for Mass Storage`() = runTest {
        val router = FlirUsbProtocolRouter()
        val dev = deviceWithInterfaces(UsbDiscoveryReport.USB_CLASS_MASS_STORAGE)
        val conn = FakeUsbConnection(dev)

        val result = router.negotiateCapabilities(conn, dev.interfaces.first())
        assertTrue(result is ProtocolNegotiationResult.Unsupported)
        val unsupported = result as ProtocolNegotiationResult.Unsupported
        assertEquals(DiagnosticCode.STREAM_MODE_UNAVAILABLE, unsupported.code)
        assertTrue(unsupported.reason.contains("Mass Storage"))
    }
}
