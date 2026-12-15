package studio.virgule.pol.android.gateway

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import studio.virgule.pol.android.common.BleSpec
import studio.virgule.pol.android.common.LinkLog
import studio.virgule.pol.android.common.SafeLog
import studio.virgule.pol.core.link.LinkTransport

/**
 * BLE peripheral side of the link: one GATT service with an RX (write) and a TX (notify) characteristic carrying
 * the record stream. No characteristic requires Bluetooth-level encryption or bonding: confidentiality and
 * authentication come from the Pol handshake, so an unbonded attacker can connect but only reach a
 * handshake that it cannot complete without the pairing code (new devices) or a paired identity key (resume).
 *
 * All callbacks are re-posted to [handler] (one thread), which is also where the link engines run.
 */
@SuppressLint("MissingPermission") // Callers start this only after BLUETOOTH_ADVERTISE/CONNECT are granted.
class GattServer(
    private val ctx: Context,
    private val handler: Handler,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected(device: BluetoothDevice, transport: Connection)
        fun onBytes(device: BluetoothDevice, bytes: ByteArray)
        fun onDisconnected(device: BluetoothDevice)
        fun onAdvertisingFailed(code: Int)
    }

    /**
     * One connected central. Its bytes are queued, packed into pieces of up to [BleSpec.MAX_CHUNK] bytes and sent as
     * GATT indications: the central acknowledges each one, so nothing is lost or reordered silently. Android allows
     * one outstanding indication per server, so all connections share one send slot ([sending]).
     */
    inner class Connection(val device: BluetoothDevice) : LinkTransport {
        var mtu = 23
        var subscribed = false
        private val queue = ArrayDeque<ByteArray>()
        private var queuedBytes = 0
        private var busyRetries = 0
        private var retryScheduled = false
        /** Bytes waiting to be sent; used to pace the sync and to drop late audio before it is sealed. */
        val backlog: Int get() = queuedBytes

        override fun write(bytes: ByteArray) {
            // Enqueue at once when already on the link thread, so [backlog] is accurate for pacing.
            if (android.os.Looper.myLooper() == handler.looper) enqueue(bytes) else handler.post { enqueue(bytes) }
        }

        private fun enqueue(bytes: ByteArray) {
            val piece = (mtu - 3).coerceIn(20, BleSpec.MAX_CHUNK)
            var i = 0
            // Top up the last queued piece first: small records (audio frames, acks) then share one indication.
            val last = queue.lastOrNull()
            if (last != null && last.size < piece) {
                val n = minOf(piece - last.size, bytes.size)
                queue[queue.size - 1] = last + bytes.copyOfRange(0, n)
                i = n
            }
            while (i < bytes.size) { val n = minOf(piece, bytes.size - i); queue.addLast(bytes.copyOfRange(i, i + n)); i += n }
            queuedBytes += bytes.size
            if (queuedBytes > MAX_QUEUED_BYTES) {
                LinkLog.add("send queue full (${queuedBytes / 1024} KB): disconnecting")
                close()
                return
            }
            pumpAll()
        }

        override fun close() { handler.post { disconnect(device) } }

        /** Tries to send this connection's next piece. Returns true if the shared slot is now taken. */
        fun pump(): Boolean {
            if (sending != null || !subscribed || retryScheduled) return false
            val s = server ?: return false
            val next = queue.firstOrNull() ?: return false
            val status = indicate(s, device, next)
            if (status != android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                // Busy: back off 40, 80, 160, 320 ms (up to 8 tries); anything else ends this link.
                if (isBusy(status) && busyRetries < 8) {
                    val delay = (40L shl busyRetries).coerceAtMost(320L)
                    busyRetries++
                    retryScheduled = true
                    handler.postDelayed({ retryScheduled = false; pumpAll() }, delay)
                } else {
                    LinkLog.add("indication refused, status $status (tries $busyRetries): disconnecting")
                    disconnect(device)
                }
                return false
            }
            busyRetries = 0
            queue.removeFirst()
            queuedBytes -= next.size
            val ticket = Any()
            sending = this to ticket
            // Some stacks never confirm: after 5 s the link is stuck, so drop it and let the client reconnect.
            handler.postDelayed({
                if (sending?.second === ticket) {
                    sending = null
                    LinkLog.add("indication not confirmed in 5 s: disconnecting")
                    disconnect(device)
                    pumpAll()
                }
            }, CONFIRM_TIMEOUT_MS)
            return true
        }

        fun hasWork() = queue.isNotEmpty()
    }

    /** The connection whose indication is outstanding, with a ticket that the confirm watchdog checks. */
    private var sending: Pair<Connection, Any>? = null

    /** Gives each connection a turn at the shared send slot, starting after the one that just finished. */
    private fun pumpAll(after: Connection? = null) {
        if (sending != null) return
        val order = connections.values.toList()
        if (order.isEmpty()) return
        val start = (order.indexOf(after) + 1).coerceAtLeast(0)
        for (c in order.drop(start) + order.take(start)) if (c.pump()) return
    }

    @Suppress("DEPRECATION")
    private fun indicate(s: BluetoothGattServer, device: BluetoothDevice, value: ByteArray): Int {
        if (Build.VERSION.SDK_INT >= 33) return runCatching { s.notifyCharacteristicChanged(device, tx, true, value) }
            .getOrDefault(android.bluetooth.BluetoothStatusCodes.ERROR_UNKNOWN)
        tx.value = value
        return if (runCatching { s.notifyCharacteristicChanged(device, tx, true) }.getOrDefault(false)) android.bluetooth.BluetoothStatusCodes.SUCCESS
            else LEGACY_BUSY
    }

    private fun isBusy(status: Int) = status == android.bluetooth.BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY || status == LEGACY_BUSY

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private val connections = HashMap<String, Connection>()
    private var advertisingFlags = -1
    private lateinit var tx: BluetoothGattCharacteristic
    /** Advertising waits until Android confirms the service is registered, or clients may find no service. */
    private var serviceAdded = false
    private var wantedPairing: Boolean? = null

    val bluetoothOn: Boolean get() = manager.adapter?.isEnabled == true

    fun start(): Boolean {
        if (server != null) return true
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) return false
        val s = manager.openGattServer(ctx, callback) ?: return false
        val service = BluetoothGattService(BleSpec.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        // Write-without-response as well: call audio needs ~50 writes/s each way, which acknowledged writes can't sustain.
        val rx = BluetoothGattCharacteristic(BleSpec.RX,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE)
        // Indications only: each piece is acknowledged by the central (iPhone included), unlike notifications.
        tx = BluetoothGattCharacteristic(BleSpec.TX, BluetoothGattCharacteristic.PROPERTY_INDICATE, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(BleSpec.CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        serviceAdded = false
        server = s
        if (!s.addService(service)) { LinkLog.add("could not add the Pol service"); stop(); return false }
        return true
    }

    /** (Re)advertises the service UUID, with the pairing flag when the owner opened pairing. No device name. */
    fun advertise(pairingOpen: Boolean) {
        if (!serviceAdded) { wantedPairing = pairingOpen; return }
        val flags = if (pairingOpen) BleSpec.FLAG_PAIRING else 0
        if (flags == advertisingFlags) return
        val adv = manager.adapter?.bluetoothLeAdvertiser ?: run { listener.onAdvertisingFailed(-1); return }
        if (advertisingFlags >= 0) runCatching { adv.stopAdvertising(advertiseCallback) }
        advertisingFlags = flags
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(if (pairingOpen) AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY else AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleSpec.SERVICE))
            .addManufacturerData(BleSpec.MANUFACTURER_ID, byteArrayOf(BleSpec.MARKER, flags.toByte()))
            .build()
        runCatching { adv.startAdvertising(settings, data, advertiseCallback) }.onFailure { LinkLog.add("advertising error: ${it.javaClass.simpleName}"); listener.onAdvertisingFailed(-2) }
    }

    fun stop() {
        runCatching { manager.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
        advertisingFlags = -1
        connections.values.forEach { runCatching { server?.cancelConnection(it.device) } }
        connections.clear()
        sending = null
        serviceAdded = false
        wantedPairing = null
        runCatching { server?.close() }
        server = null
    }

    fun disconnect(device: BluetoothDevice) {
        val c = connections[device.address]
        runCatching { server?.cancelConnection(device) }
        // Some stacks never report the disconnect after a cancel: forget the link ourselves after 3 s.
        if (c != null) handler.postDelayed({
            if (connections[device.address] === c) {
                connections.remove(device.address)
                if (sending?.first === c) sending = null
                LinkLog.add("disconnect not reported: link dropped")
                listener.onDisconnected(device)
                pumpAll()
            }
        }, 3_000)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            LinkLog.add("advertising started (pairing ${if (advertisingFlags and BleSpec.FLAG_PAIRING != 0) "open" else "closed"})")
            handler.post { listener.onAdvertisingFailed(0) }
        }

        override fun onStartFailure(errorCode: Int) {
            LinkLog.add("advertising failed, code $errorCode")
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) return
            handler.post { advertisingFlags = -1; listener.onAdvertisingFailed(errorCode) }
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: android.bluetooth.BluetoothGattService) {
            handler.post {
                if (server == null) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    serviceAdded = true
                    LinkLog.add("Pol service ready")
                    advertise(wantedPairing ?: false)
                } else {
                    LinkLog.add("Pol service failed, status $status")
                    listener.onAdvertisingFailed(-3)
                }
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                LinkLog.add("client ${if (newState == BluetoothProfile.STATE_CONNECTED) "connected" else "disconnected"}, status $status, ${connections.size} open")
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (connections.containsKey(device.address)) return@post
                    if (connections.size >= MAX_CONNECTIONS) { LinkLog.add("too many connections: refused"); server?.cancelConnection(device); return@post }
                    val c = Connection(device)
                    connections[device.address] = c
                    listener.onConnected(device, c)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    // Some stacks report a disconnect for a link that is still up; trust the current state.
                    val stillUp = runCatching { manager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED }
                        .getOrDefault(false)
                    if (stillUp && status == BluetoothGatt.GATT_SUCCESS) return@post
                    val c = connections.remove(device.address)
                    if (sending?.first === c) sending = null // its confirmation will never come
                    if (c != null) listener.onDisconnected(device)
                    pumpAll()
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post { LinkLog.add("MTU $mtu"); connections[device.address]?.mtu = mtu.coerceIn(23, BleSpec.DESIRED_MTU) }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                                                  preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val ok = characteristic.uuid == BleSpec.RX && !preparedWrite && offset == 0 && value != null && value.size <= BleSpec.DESIRED_MTU
            if (responseNeeded) server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            if (ok) { val copy = value!!.copyOf(); handler.post { if (connections.containsKey(device.address)) listener.onBytes(device, copy) } }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val ok = descriptor.uuid == BleSpec.CCCD && value != null && value.size == 2
            if (responseNeeded) server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            if (ok) handler.post {
                val bits = value!![0].toInt()
                LinkLog.add(if (bits and 0x02 != 0) "client subscribed (indications)" else if (bits and 0x01 != 0) "client asked for notifications: update the app" else "client unsubscribed")
                connections[device.address]?.let { it.subscribed = bits and 0x02 != 0; pumpAll() }
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val on = connections[device.address]?.subscribed == true
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, if (on) byteArrayOf(2, 0) else byteArrayOf(0, 0))
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post {
                val (c, _) = sending ?: return@post
                if (c.device.address != device.address) return@post
                sending = null
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    // The piece may or may not have arrived: the stream can't be trusted any more.
                    LinkLog.add("indication failed, status $status: disconnecting")
                    disconnect(device)
                }
                pumpAll(c)
            }
        }
    }

    private companion object {
        const val MAX_CONNECTIONS = 3
        /** A peer that stops reading must not make the gateway buffer without bound. */
        const val MAX_QUEUED_BYTES = 2 * 1024 * 1024
        const val CONFIRM_TIMEOUT_MS = 5_000L
        /** Legacy (API < 33) notify call returned false, usually because the previous one is still pending. */
        const val LEGACY_BUSY = -100
    }
}
