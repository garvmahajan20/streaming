package com.streaming.flir.e8.usb

import com.streaming.flir.e8.diagnostics.UsbDiagnosticContext
import kotlinx.coroutines.flow.Flow

enum class UsbEndpointDirection {
    IN,
    OUT
}

enum class UsbTransferType {
    CONTROL,
    ISOCHRONOUS,
    BULK,
    INTERRUPT
}

data class UsbEndpointInfo(
    val address: Int,
    val direction: UsbEndpointDirection,
    val type: UsbTransferType,
    val maxPacketSize: Int,
    val interval: Int
)

data class UsbInterfaceInfo(
    val id: Int,
    val alternateSetting: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpoints: List<UsbEndpointInfo>
)

data class UsbDeviceInfo(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val deviceClass: Int,
    val deviceSubclass: Int,
    val deviceProtocol: Int,
    val manufacturerName: String? = null,
    val productName: String? = null,
    val serialNumber: String? = null,
    val interfaces: List<UsbInterfaceInfo> = emptyList()
) {
    fun toDiagnosticContext(interfaceInfo: UsbInterfaceInfo? = null): UsbDiagnosticContext =
        UsbDiagnosticContext(
            deviceName = deviceName,
            vendorId = vendorId,
            productId = productId,
            interfaceId = interfaceInfo?.id,
            interfaceClass = interfaceInfo?.interfaceClass,
            interfaceSubclass = interfaceInfo?.interfaceSubclass,
            interfaceProtocol = interfaceInfo?.interfaceProtocol
        )
}

sealed interface UsbPermissionResult {
    data object Granted : UsbPermissionResult
    data object Denied : UsbPermissionResult
    data class Error(val message: String, val cause: Throwable? = null) : UsbPermissionResult
}

sealed interface UsbDeviceEvent {
    data class Attached(val device: UsbDeviceInfo) : UsbDeviceEvent
    data class Detached(val device: UsbDeviceInfo) : UsbDeviceEvent
}

interface UsbConnection : AutoCloseable {
    val device: UsbDeviceInfo
    val isOpen: Boolean

    fun claimInterface(interfaceId: Int, force: Boolean = true): Boolean
    fun releaseInterface(interfaceId: Int): Boolean

    fun bulkTransfer(
        endpointAddress: Int,
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size,
        timeoutMs: Int
    ): Int

    fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeoutMs: Int
    ): Int

    override fun close()
}

interface UsbTransport {
    val deviceEvents: Flow<UsbDeviceEvent>

    fun isUsbHostSupported(): Boolean
    fun enumerateDevices(): List<UsbDeviceInfo>
    fun hasPermission(device: UsbDeviceInfo): Boolean
    suspend fun requestPermission(device: UsbDeviceInfo): UsbPermissionResult
    fun openDevice(device: UsbDeviceInfo): UsbConnection?
}
