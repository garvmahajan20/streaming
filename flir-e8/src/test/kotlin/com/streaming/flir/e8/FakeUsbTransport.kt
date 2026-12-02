package com.streaming.flir.e8

import com.streaming.flir.e8.usb.UsbConnection
import com.streaming.flir.e8.usb.UsbDeviceEvent
import com.streaming.flir.e8.usb.UsbDeviceInfo
import com.streaming.flir.e8.usb.UsbPermissionResult
import com.streaming.flir.e8.usb.UsbTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class FakeUsbConnection(
    override val device: UsbDeviceInfo,
    var failClaim: Boolean = false
) : UsbConnection {
    override var isOpen: Boolean = true
        private set

    val claimedInterfaces = mutableSetOf<Int>()
    var closedCount: Int = 0
        private set

    override fun claimInterface(interfaceId: Int, force: Boolean): Boolean {
        if (!isOpen || failClaim) return false
        claimedInterfaces.add(interfaceId)
        return true
    }

    override fun releaseInterface(interfaceId: Int): Boolean =
        claimedInterfaces.remove(interfaceId)

    override fun bulkTransfer(
        endpointAddress: Int,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int
    ): Int = if (isOpen) 0 else -1

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeoutMs: Int
    ): Int = if (isOpen) 0 else -1

    override fun close() {
        if (isOpen) {
            isOpen = false
            claimedInterfaces.clear()
            closedCount++
        }
    }
}

open class FakeUsbTransport : UsbTransport {
    var hostSupported: Boolean = true
    var devices: List<UsbDeviceInfo> = emptyList()
    var permissionGrantedByDefault: Boolean = true
    var permissionRequestResult: UsbPermissionResult = UsbPermissionResult.Granted
    var failOpen: Boolean = false
    var failClaim: Boolean = false

    val openedConnections = mutableListOf<FakeUsbConnection>()

    private val _deviceEvents = MutableSharedFlow<UsbDeviceEvent>(extraBufferCapacity = 8)
    override val deviceEvents: Flow<UsbDeviceEvent> = _deviceEvents.asSharedFlow()

    override fun isUsbHostSupported(): Boolean = hostSupported

    override fun enumerateDevices(): List<UsbDeviceInfo> = devices

    override fun hasPermission(device: UsbDeviceInfo): Boolean = permissionGrantedByDefault

    open override suspend fun requestPermission(device: UsbDeviceInfo): UsbPermissionResult =
        permissionRequestResult

    override fun openDevice(device: UsbDeviceInfo): UsbConnection? {
        if (failOpen) return null
        return FakeUsbConnection(device, failClaim = failClaim).also {
            openedConnections.add(it)
        }
    }

    fun emitDetach(device: UsbDeviceInfo) {
        _deviceEvents.tryEmit(UsbDeviceEvent.Detached(device))
    }
}
