package com.streaming.flir.e8.protocol

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.diagnostics.UsbDiscoveryReport
import com.streaming.flir.e8.usb.UsbConnection
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo

/**
 * Interface-aware protocol router for FLIR E8 USB connections.
 * Inspects observed USB interface classes and reports honest capability
 * status without sending undocumented vendor-specific commands.
 */
class FlirUsbProtocolRouter(
    private val expectedVendorId: Int? = null,
    private val expectedProductId: Int? = null
) : E8ProtocolAdapter {

    override fun matchesDevice(device: UsbDeviceInfo): Boolean {
        if (expectedVendorId != null && device.vendorId != expectedVendorId) return false
        if (expectedProductId != null && device.productId != expectedProductId) return false
        return true
    }

    override fun selectInterface(device: UsbDeviceInfo): UsbInterfaceInfo? =
        device.interfaces.firstOrNull { it.interfaceClass == UsbDiscoveryReport.USB_CLASS_VIDEO }
            ?: device.interfaces.firstOrNull { it.interfaceClass == UsbDiscoveryReport.USB_CLASS_MASS_STORAGE }
            ?: device.interfaces.firstOrNull { it.interfaceClass == UsbDiscoveryReport.USB_CLASS_VENDOR_SPECIFIC }
            ?: device.interfaces.firstOrNull()

    override suspend fun negotiateCapabilities(
        connection: UsbConnection,
        claimedInterface: UsbInterfaceInfo
    ): ProtocolNegotiationResult =
        when (claimedInterface.interfaceClass) {
            UsbDiscoveryReport.USB_CLASS_MASS_STORAGE ->
                ProtocolNegotiationResult.Unsupported(
                    code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
                    reason = "USB Mass Storage interface (${claimedInterface.id}) detected; " +
                        "live streaming is unavailable on Mass Storage"
                )
            UsbDiscoveryReport.USB_CLASS_VIDEO ->
                ProtocolNegotiationResult.Unsupported(
                    code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
                    reason = "UVC Video interface (${claimedInterface.id}) detected; " +
                        "UVC stream decoder is not yet bound"
                )
            else ->
                ProtocolNegotiationResult.Unsupported(
                    code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
                    reason = "Interface ${claimedInterface.id} (class=${claimedInterface.interfaceClass}) " +
                        "requires physical FLIR E8 protocol verification"
                )
        }

    override suspend fun startStreams(
        connection: UsbConnection,
        capabilities: E8Capabilities
    ): ProtocolStreamStartResult =
        ProtocolStreamStartResult.Failed(
            code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
            reason = "No verified live stream mode negotiated"
        )

    override suspend fun readNextFrame(
        connection: UsbConnection,
        capabilities: E8Capabilities,
        timeoutMs: Int
    ): ProtocolReadResult =
        ProtocolReadResult.Error(
            code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
            reason = "No verified live stream mode negotiated"
        )

    override suspend fun stopStreams(connection: UsbConnection) = Unit

    override suspend fun capturePair(
        connection: UsbConnection,
        capabilities: E8Capabilities
    ): ProtocolPairResult =
        ProtocolPairResult.Failed(
            code = DiagnosticCode.PAIR_UNAVAILABLE,
            reason = "Paired still acquisition requires verified hardware protocol"
        )
}
