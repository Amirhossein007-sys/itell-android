package com.itellios.gateway

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid

/**
 * BLE peripheral implementing the iTell GATT service: advertises the service UUID,
 * accepts writes on CHAR_TX, notifies on CHAR_RX, and reassembles chunks.
 */
class BleServer(context: Context) {
    private val appContext = context.applicationContext
    private val assembler = ChunkAssembler()
    private var gattServer: BluetoothGattServer? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    @Volatile private var client: BluetoothDevice? = null
    @Volatile private var msgCounter = 0

    @Volatile
    var mtu: Int = 23
        private set

    var onFrame: ((ByteArray) -> Unit)? = null
    var onConnectionChanged: ((Boolean) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    val isConnected: Boolean get() = client != null && gattServer != null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
                val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter: BluetoothAdapter = manager.adapter ?: return false
        if (!adapter.isEnabled) {
            onLog?.invoke("بلوتوث خاموش است")
            return false
        }
        if (gattServer != null) return true

                val server = manager.openGattServer(appContext, callback) ?: return false
        val service = BluetoothGattService(Proto.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

        val rx = BluetoothGattCharacteristic(
            Proto.CHAR_RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        rx.addDescriptor(
            BluetoothGattDescriptor(
                Proto.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
        )
        val tx = BluetoothGattCharacteristic(
            Proto.CHAR_TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        server.addService(service)
        gattServer = server
        rxChar = rx
        startAdvertising(adapter)
        onLog?.invoke("BLE: در انتظار اتصال آیفون")
        return true
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising(adapter: BluetoothAdapter) {
        advertiser = adapter.bluetoothLeAdvertiser
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(Proto.SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                onLog?.invoke("BLE: آگهی‌دهی فعال شد")
            }

            override fun onStartFailure(errorCode: Int) {
                onLog?.invoke("BLE: خطای آگهی‌دهی ($errorCode)")
            }
        }
        advertiseCallback = cb
        advertiser?.startAdvertising(settings, advData, scanResponse, cb)
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        try {
            advertiseCallback?.let { advertiser?.stopAdvertising(it) }
        } catch (_: Exception) {
        }
        advertiseCallback = null
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        rxChar = null
        client = null
        assembler.clear()
    }

    private val callback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                client = device
                mtu = 23
                assembler.clear()
                onConnectionChanged?.invoke(true)
                onLog?.invoke("BLE: آیفون وصل شد")
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                if (client?.address == device.address) {
                    client = null
                    assembler.clear()
                    onConnectionChanged?.invoke(false)
                    onLog?.invoke("BLE: اتصال قطع شد")
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            this@BleServer.mtu = mtu
            onLog?.invoke("BLE: MTU=$mtu")
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, ByteArray(0))
        }

        override fun onDescriptorReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            descriptor: BluetoothGattDescriptor
        ) {
            val value = if (descriptor.uuid == Proto.CCCD_UUID) byteArrayOf(1, 0) else ByteArray(0)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
            }
            if (preparedWrite) return
            if (characteristic.uuid != Proto.CHAR_TX_UUID) return
            if (client?.address != device.address) client = device
            val full = assembler.feed(value) ?: return
            onFrame?.invoke(full)
        }
    }

    /** Sends a message to the iPhone, split into MTU-sized chunks. Thread-safe. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun send(payload: ByteArray): Boolean {
        val server = gattServer ?: return false
        val device = client ?: return false
        val ch = rxChar ?: return false
        val maxChunk = (mtu - 3 - 4).coerceAtLeast(16)
        val packets = Chunker.split(nextMsgId(), payload, maxChunk)
        if (packets.isEmpty()) return false
        for (p in packets) {
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                server.notifyCharacteristicChanged(device, ch, false, p) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = p
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(device, ch, false)
            }
            if (!ok) return false
        }
        return true
    }

    private fun nextMsgId(): Int {
        msgCounter = (msgCounter + 1) and 0xFF
        if (msgCounter == 0) msgCounter = 1
        return msgCounter
    }
}
