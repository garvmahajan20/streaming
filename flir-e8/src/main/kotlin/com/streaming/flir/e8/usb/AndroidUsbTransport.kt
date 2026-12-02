package com.streaming.flir.e8.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class AndroidUsbTransport(
    context: Context,
    private val usbManager: UsbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as UsbManager
) : UsbTransport {

    private val appContext: Context = context.applicationContext
    private val permissionAction = "${appContext.packageName}.USB_PERMISSION"

    override val deviceEvents: Flow<UsbDeviceEvent> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val device = extractUsbDevice(intent) ?: return
                val info = device.toUsbDeviceInfo()
                when (action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> trySend(UsbDeviceEvent.Attached(info))
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> trySend(UsbDeviceEvent.Detached(info))
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        registerReceiverCompat(receiver, filter)
        awaitClose {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    override fun isUsbHostSupported(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)

    override fun enumerateDevices(): List<UsbDeviceInfo> =
        usbManager.deviceList.values.map { it.toUsbDeviceInfo() }

    override fun hasPermission(device: UsbDeviceInfo): Boolean {
        val raw = usbManager.deviceList[device.deviceName] ?: return false
        return usbManager.hasPermission(raw)
    }

    override suspend fun requestPermission(device: UsbDeviceInfo): UsbPermissionResult {
        val raw = usbManager.deviceList[device.deviceName]
            ?: return UsbPermissionResult.Error("USB device ${device.deviceName} is no longer attached")
        if (usbManager.hasPermission(raw)) {
            return UsbPermissionResult.Granted
        }

        return suspendCancellableCoroutine { continuation ->
            val completed = AtomicBoolean(false)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != permissionAction) return
                    val target = extractUsbDevice(intent)
                    if (target != null && target.deviceName != device.deviceName) return
                    if (!completed.compareAndSet(false, true)) return

                    runCatching { appContext.unregisterReceiver(this) }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    continuation.resume(
                        if (granted) UsbPermissionResult.Granted else UsbPermissionResult.Denied
                    )
                }
            }

            registerReceiverCompat(receiver, IntentFilter(permissionAction))
            continuation.invokeOnCancellation {
                if (completed.compareAndSet(false, true)) {
                    runCatching { appContext.unregisterReceiver(receiver) }
                }
            }

            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                device.deviceName.hashCode(),
                Intent(permissionAction).setPackage(appContext.packageName),
                flags
            )
            usbManager.requestPermission(raw, pendingIntent)
        }
    }

    override fun openDevice(device: UsbDeviceInfo): UsbConnection? {
        val raw = usbManager.deviceList[device.deviceName] ?: return null
        val connection = usbManager.openDevice(raw) ?: return null
        return AndroidUsbConnection(device, raw, connection)
    }

    private fun registerReceiverCompat(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(receiver, filter)
        }
    }

    private fun extractUsbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    private fun UsbDevice.toUsbDeviceInfo(): UsbDeviceInfo {
        val ifaces = (0 until interfaceCount).map { index ->
            getInterface(index).toUsbInterfaceInfo()
        }
        return UsbDeviceInfo(
            deviceName = deviceName,
            vendorId = vendorId,
            productId = productId,
            deviceClass = deviceClass,
            deviceSubclass = deviceSubclass,
            deviceProtocol = deviceProtocol,
            manufacturerName = manufacturerName,
            productName = productName,
            serialNumber = serialNumber,
            interfaces = ifaces
        )
    }

    private fun UsbInterface.toUsbInterfaceInfo(): UsbInterfaceInfo {
        val eps = (0 until endpointCount).map { index ->
            getEndpoint(index).toUsbEndpointInfo()
        }
        return UsbInterfaceInfo(
            id = id,
            alternateSetting = alternateSetting,
            interfaceClass = interfaceClass,
            interfaceSubclass = interfaceSubclass,
            interfaceProtocol = interfaceProtocol,
            endpoints = eps
        )
    }

    private fun UsbEndpoint.toUsbEndpointInfo(): UsbEndpointInfo {
        val dir = if (direction == UsbConstants.USB_DIR_IN) {
            UsbEndpointDirection.IN
        } else {
            UsbEndpointDirection.OUT
        }
        val transferType = when (type) {
            UsbConstants.USB_ENDPOINT_XFER_CONTROL -> UsbTransferType.CONTROL
            UsbConstants.USB_ENDPOINT_XFER_ISOC -> UsbTransferType.ISOCHRONOUS
            UsbConstants.USB_ENDPOINT_XFER_BULK -> UsbTransferType.BULK
            else -> UsbTransferType.INTERRUPT
        }
        return UsbEndpointInfo(
            address = address,
            direction = dir,
            type = transferType,
            maxPacketSize = maxPacketSize,
            interval = interval
        )
    }
}

private class AndroidUsbConnection(
    override val device: UsbDeviceInfo,
    private val rawDevice: UsbDevice,
    private val rawConnection: UsbDeviceConnection
) : UsbConnection {

    private val openFlag = AtomicBoolean(true)
    private val claimedInterfaces = mutableMapOf<Int, UsbInterface>()
    private val endpointLookup: Map<Int, UsbEndpoint> = buildMap {
        for (i in 0 until rawDevice.interfaceCount) {
            val iface = rawDevice.getInterface(i)
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                put(ep.address, ep)
            }
        }
    }

    override val isOpen: Boolean
        get() = openFlag.get()

    @Synchronized
    override fun claimInterface(interfaceId: Int, force: Boolean): Boolean {
        if (!openFlag.get()) return false
        val iface = (0 until rawDevice.interfaceCount)
            .map { rawDevice.getInterface(it) }
            .firstOrNull { it.id == interfaceId } ?: return false
        val claimed = rawConnection.claimInterface(iface, force)
        if (claimed) {
            claimedInterfaces[interfaceId] = iface
        }
        return claimed
    }

    @Synchronized
    override fun releaseInterface(interfaceId: Int): Boolean {
        val iface = claimedInterfaces.remove(interfaceId) ?: return false
        return rawConnection.releaseInterface(iface)
    }

    override fun bulkTransfer(
        endpointAddress: Int,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        timeoutMs: Int
    ): Int {
        if (!openFlag.get()) return -1
        val endpoint = endpointLookup[endpointAddress] ?: return -1
        return rawConnection.bulkTransfer(endpoint, buffer, offset, length, timeoutMs)
    }

    override fun controlTransfer(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        buffer: ByteArray?,
        length: Int,
        timeoutMs: Int
    ): Int {
        if (!openFlag.get()) return -1
        return rawConnection.controlTransfer(requestType, request, value, index, buffer, length, timeoutMs)
    }

    @Synchronized
    override fun close() {
        if (!openFlag.compareAndSet(true, false)) return
        claimedInterfaces.values.forEach { iface ->
            runCatching { rawConnection.releaseInterface(iface) }
        }
        claimedInterfaces.clear()
        runCatching { rawConnection.close() }
    }
}
