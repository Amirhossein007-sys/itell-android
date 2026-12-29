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
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.ArrayDeque

/**
 * BLE peripheral implementing the iTell GATT service.
 *
 * Robustness notes (these were the causes of "iPhone never pairs"):
 *  - advertising starts only after the GATT service is really registered (onServiceAdded),
 *    otherwise an iPhone that connects early discovers an empty attribute table;
 *  - the advertisement is kept tiny (service UUID + short name), with automatic fallbacks
 *    when the stack rejects the payload or is temporarily out of advertiser slots;
 *  - advertising is re-armed after every disconnect and on a heartbeat, because several OEM
 *    stacks (MIUI/EMUI/OneUI) silently stop connectable advertising;
 *  - notifications are drained one at a time, paced by onNotificationSent (API 33+) or by a
 *    timer, so large JSON payloads (contacts/sync) are not dropped by the controller queue.
 */
class BleServer(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val assembler = ChunkAssembler()
    private var gattServer: BluetoothGattServer? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    @Volatile private var client: BluetoothDevice? = null
    @Volatile private var msgCounter = 0
    @Volatile private var serviceReady = false
    @Volatile private var started = false
    @Volatile private var subscribed = false
    @Volatile private var advertising = false
    private var advAttempts = 0
    private var serviceAddRetries = 0
    private var includeNameInAdv = true

    @Volatile
    var mtu: Int = 23
        private set

    /** True while the stack reports our advertisement as active. */
    val isAdvertising: Boolean get() = advertising

    var onFrame: ((ByteArray) -> Unit)? = null
    var onConnectionChanged: ((Boolean) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null
    var onAdvertisingChanged: ((Boolean) -> Unit)? = null

    val isConnected: Boolean get() = client != null && gattServer != null

    // ---- notification queue (flow control) ----
    private val txQueue = ArrayDeque<ByteArray>()
    @Volatile private var awaitingAck = false
    @Volatile private var lastSentAt = 0L
    private val drainRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            if (awaitingAck && System.currentTimeMillis() - lastSentAt > ackTimeoutMs()) {
                awaitingAck = false
            }
            drain()
            main.postDelayed(this, tickMs())
        }
    }

    private fun ackTimeoutMs(): Long = if (Build.VERSION.SDK_INT >= 33) 25L else 10L
    private fun tickMs(): Long = if (Build.VERSION.SDK_INT >= 33) 6L else 10L

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!started) return
            if (client == null) {
                // Re-arm advertising: some OEM stacks stop it when the screen turns off.
                restartAdvertising("heartbeat", log = false)
            }
            main.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            advertising = true
            advAttempts = 0
            onAdvertisingChanged?.invoke(true)
            onLog?.invoke("BLE: آگهی‌دهی فعال شد" + if (includeNameInAdv) "" else " (بدون نام)")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            onAdvertisingChanged?.invoke(false)
            when (errorCode) {
                AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE -> {
                    if (includeNameInAdv) {
                        onLog?.invoke("BLE: نام بلوتوث طولانی بود، بدون نام تکرار می‌شود")
                        includeNameInAdv = false
                        main.postDelayed({ startAdvertising() }, 300)
                    } else {
                        onLog?.invoke("BLE: بار آگهی‌دهی بزرگ است (1)")
                    }
                }
                AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> {
                    if (advAttempts < 8) {
                        advAttempts++
                        onLog?.invoke("BLE: ظرفیت آگهی‌دهی بلوتوث پر است، تلاش مجدد ($advAttempts/8)")
                        main.postDelayed({ startAdvertising() }, 1000L * advAttempts)
                    } else {
                        onLog?.invoke("BLE: بلوتوث گوشی اجازه آگهی‌دهی نمی‌دهد (2)")
                    }
                }
                AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED -> {
                    advertising = true
                    onAdvertisingChanged?.invoke(true)
                }
                AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> {
                    if (advAttempts < 4) {
                        advAttempts++
                        onLog?.invoke("BLE: خطای داخلی آگهی‌دهی، تلاش مجدد ($advAttempts)")
                        main.postDelayed({ startAdvertising() }, 1500L)
                    } else {
                        onLog?.invoke("BLE: خطای داخلی آگهی‌دهی (3)")
                    }
                }
                AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> {
                    onLog?.invoke("BLE: این گوشی از آگهی‌دهی BLE پشتیبانی نمی‌کند (4)")
                }
                else -> onLog?.invoke("BLE: خطای آگهی‌دهی ($errorCode)")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter: BluetoothAdapter = manager.adapter ?: return false
        if (!adapter.isEnabled) {
            onLog?.invoke("بلوتوث خاموش است")
            return false
        }
        if (gattServer != null) return true

        started = true
        includeNameInAdv = true
        val server = manager.openGattServer(appContext, callback) ?: run {
            started = false
            onLog?.invoke("BLE: باز کردن سرور GATT ناموفق بود")
            return false
        }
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
        gattServer = server
        rxChar = rx
        serviceReady = false
        server.addService(service)
        main.post(drainRunnable)
        main.postDelayed(heartbeat, HEARTBEAT_MS)
        onLog?.invoke("BLE: سرور GATT ساخته شد، در حال ثبت سرویس…")
        return true
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                serviceReady = true
                serviceAddRetries = 0
                onLog?.invoke("BLE: سرویس GATT ثبت شد")
                startAdvertising()
            } else if (serviceAddRetries < 2) {
                serviceAddRetries++
                onLog?.invoke("BLE: ثبت سرویس GATT شکست خورد ($status)، تلاش مجدد")
                main.postDelayed({ gattServer?.addService(service) }, 500)
            } else {
                onLog?.invoke("BLE: ثبت سرویس GATT ممکن نشد ($status)")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                client = device
                mtu = 23
                subscribed = false
                assembler.clear()
                txQueue.clear()
                awaitingAck = false
                onConnectionChanged?.invoke(true)
                onLog?.invoke("BLE: آیفون وصل شد (status=$status)")
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                if (client?.address == device.address) {
                    client = null
                    subscribed = false
                    assembler.clear()
                    txQueue.clear()
                    awaitingAck = false
                    onConnectionChanged?.invoke(false)
                    onLog?.invoke("BLE: اتصال قطع شد (status=$status)")
                }
                // Most stacks do not resume connectable advertising on their own.
                main.postDelayed({ restartAdvertising("after-disconnect") }, 400)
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
            if (descriptor.uuid == Proto.CCCD_UUID) {
                subscribed = value.isNotEmpty() && (value[0].toInt() and 0x3) != 0
                onLog?.invoke(if (subscribed) "BLE: آیفون برای دریافت نوتیفیکیشن ثبت‌نام کرد" else "BLE: نوتیفیکیشن غیرفعال شد")
                if (subscribed) {
                    awaitingAck = false
                    drain()
                }
            }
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

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            awaitingAck = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onLog?.invoke("BLE: ارسال نوتیفیکیشن ناموفق ($status)")
                return
            }
            drain()
        }
    }

    // ---- advertising ----

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        if (!started) return
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val adv = adapter?.bluetoothLeAdvertiser ?: run {
            onLog?.invoke("BLE: آگهی‌دهنده BLE در دسترس نیست")
            return
        }
        if (advertising) return
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(Proto.SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
        if (includeNameInAdv) scanResponse.addServiceData(ParcelUuid(Proto.NAME_SPACE_UUID), advName().toByteArray(Charsets.UTF_8))
        val cb = advCallback
        advertiseCallback = cb
        try {
            adv.startAdvertising(settings, advData, scanResponse.build(), cb)
        } catch (e: Exception) {
            onLog?.invoke("BLE: شروع آگهی‌دهی ناموفق: ${e.message}")
        }
    }

    private fun advName(): String {
        val id = Gateway.deviceId
        return ("iTell-GW-" + id.takeLast(4)).take(12)
    }

    @SuppressLint("MissingPermission")
    private fun restartAdvertising(reason: String, log: Boolean = true) {
        if (!started || client != null) return
        try {
            advertiseCallback?.let { cb -> advertiser?.stopAdvertising(cb) }
        } catch (_: Exception) {
        }
        advertising = false
        startAdvertising()
        if (log) onLog?.invoke("BLE: آگهی‌دهی بازنویسی شد ($reason)")
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        started = false
        main.removeCallbacks(drainRunnable)
        main.removeCallbacks(heartbeat)
        try {
            advertiseCallback?.let { advertiser?.stopAdvertising(it) }
        } catch (_: Exception) {
        }
        advertiseCallback = null
        try {
            client?.let { gattServer?.cancelConnection(it) }
        } catch (_: Exception) {
        }
        try {
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        rxChar = null
        client = null
        advertising = false
        serviceReady = false
        subscribed = false
        assembler.clear()
        txQueue.clear()
    }

    // ---- sending ----

    /** Queues a message to the iPhone, split into MTU-sized chunks. Thread-safe. */
    @Synchronized
    fun send(payload: ByteArray): Boolean {
        val server = gattServer ?: return false
        if (client == null || rxChar == null) return false
        if (!subscribed) return false
        val maxChunk = (mtu - 3 - 4).coerceAtLeast(16)
        val packets = Chunker.split(nextMsgId(), payload, maxChunk)
        if (packets.isEmpty()) return false
        txQueue.addAll(packets)
        // Cap the queue (~1 s of audio); drop the oldest when the link cannot keep up.
        while (txQueue.size > 120) txQueue.pollFirst()
        return true
    }

    /** Drops queued audio frames only (called when audio stops so stale frames are not played). */
    @Synchronized
    fun clearQueue() {
        txQueue.clear()
    }

    private fun nextMsgId(): Int {
        msgCounter = (msgCounter + 1) and 0xFF
        if (msgCounter == 0) msgCounter = 1
        return msgCounter
    }

    @SuppressLint("MissingPermission")
    private fun drain() {
        if (!started || awaitingAck) return
        val server = gattServer ?: return
        val device = client ?: return
        val ch = rxChar ?: return
        if (!subscribed) return
        var head: ByteArray? = null
        synchronized(this) {
            head = txQueue.pollFirst()
        }
        val p = head ?: return
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                server.notifyCharacteristicChanged(device, ch, false, p) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.value = p
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(device, ch, false)
            }
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            // Not subscribed yet or link busy: keep the packet for the next tick.
            synchronized(this) { txQueue.addFirst(p) }
            return
        }
        awaitingAck = true
        lastSentAt = System.currentTimeMillis()
    }

    companion object {
        private const val HEARTBEAT_MS = 30_000L
    }
}
