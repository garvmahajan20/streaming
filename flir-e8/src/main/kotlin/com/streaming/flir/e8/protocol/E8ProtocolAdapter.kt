package com.streaming.flir.e8.protocol

import com.streaming.flir.e8.diagnostics.DiagnosticCode
import com.streaming.flir.e8.usb.UsbConnection
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbInterfaceInfo

enum class E8StreamChannel {
    THERMAL,
    VISIBLE
}

data class E8Capabilities(
    val supportsThermalLive: Boolean,
    val supportsVisibleLive: Boolean,
    val supportsPairedStill: Boolean,
    val supportsRadiometricData: Boolean,
    val thermalWidth: Int? = null,
    val thermalHeight: Int? = null,
    val visibleWidth: Int? = null,
    val visibleHeight: Int? = null,
    val thermalEncoding: String? = null,
    val visibleEncoding: String? = null
)

data class DecodedE8Frame(
    val channel: E8StreamChannel,
    val width: Int,
    val height: Int,
    val encoding: String,
    val orientationDegrees: Int,
    val payload: ByteArray
)

sealed interface ProtocolNegotiationResult {
    data class Supported(val capabilities: E8Capabilities) : ProtocolNegotiationResult
    data class Unsupported(val code: DiagnosticCode, val reason: String) : ProtocolNegotiationResult
}

sealed interface ProtocolStreamStartResult {
    data object Started : ProtocolStreamStartResult
    data class Failed(val code: DiagnosticCode, val reason: String, val cause: Throwable? = null) : ProtocolStreamStartResult
}

sealed interface ProtocolReadResult {
    data class Frame(val frame: DecodedE8Frame) : ProtocolReadResult
    data object Timeout : ProtocolReadResult
    data class Error(val code: DiagnosticCode, val reason: String, val cause: Throwable? = null) : ProtocolReadResult
}

sealed interface ProtocolPairResult {
    data class Captured(
        val thermal: DecodedE8Frame,
        val visible: DecodedE8Frame
    ) : ProtocolPairResult

    data class Failed(val code: DiagnosticCode, val reason: String, val cause: Throwable? = null) : ProtocolPairResult
}

/**
 * Replaceable protocol-specific boundary for FLIR E8 USB communication.
 * Kept separate from Android USB transport so protocol decoding can be
 * implemented once hardware/protocol discovery is verified.
 */
interface E8ProtocolAdapter {
    fun matchesDevice(device: UsbDeviceInfo): Boolean
    fun selectInterface(device: UsbDeviceInfo): UsbInterfaceInfo?
    suspend fun negotiateCapabilities(
        connection: UsbConnection,
        claimedInterface: UsbInterfaceInfo
    ): ProtocolNegotiationResult

    suspend fun startStreams(
        connection: UsbConnection,
        capabilities: E8Capabilities
    ): ProtocolStreamStartResult

    suspend fun readNextFrame(
        connection: UsbConnection,
        capabilities: E8Capabilities,
        timeoutMs: Int
    ): ProtocolReadResult

    suspend fun stopStreams(connection: UsbConnection)

    suspend fun capturePair(
        connection: UsbConnection,
        capabilities: E8Capabilities
    ): ProtocolPairResult
}

/**
 * Honest placeholder adapter used until the FLIR E8 USB protocol and
 * accessible outputs are verified on physical hardware.
 */
class UnimplementedE8ProtocolAdapter(
    private val expectedVendorId: Int? = null,
    private val expectedProductId: Int? = null
) : E8ProtocolAdapter {

    override fun matchesDevice(device: UsbDeviceInfo): Boolean {
        if (expectedVendorId != null && device.vendorId != expectedVendorId) return false
        if (expectedProductId != null && device.productId != expectedProductId) return false
        return true
    }

    override fun selectInterface(device: UsbDeviceInfo): UsbInterfaceInfo? =
        device.interfaces.firstOrNull()

    override suspend fun negotiateCapabilities(
        connection: UsbConnection,
        claimedInterface: UsbInterfaceInfo
    ): ProtocolNegotiationResult =
        ProtocolNegotiationResult.Unsupported(
            code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
            reason = "FLIR E8 USB protocol is not yet verified on physical hardware"
        )

    override suspend fun startStreams(
        connection: UsbConnection,
        capabilities: E8Capabilities
    ): ProtocolStreamStartResult =
        ProtocolStreamStartResult.Failed(
            code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
            reason = "FLIR E8 USB protocol is not yet verified on physical hardware"
        )

    override suspend fun readNextFrame(
        connection: UsbConnection,
        capabilities: E8Capabilities,
        timeoutMs: Int
    ): ProtocolReadResult =
        ProtocolReadResult.Error(
            code = DiagnosticCode.STREAM_MODE_UNAVAILABLE,
            reason = "FLIR E8 USB protocol is not yet verified on physical hardware"
        )

    override suspend fun stopStreams(connection: UsbConnection) = Unit

    override suspend fun capturePair(
        connection: UsbConnection,
        capabilities: E8Capabilities
    ): ProtocolPairResult =
        ProtocolPairResult.Failed(
            code = DiagnosticCode.PAIR_UNAVAILABLE,
            reason = "FLIR E8 paired still protocol is not yet verified on physical hardware"
        )
}
