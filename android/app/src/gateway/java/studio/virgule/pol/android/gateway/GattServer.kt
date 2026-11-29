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

    /** One connected central. Writes are queued and sent one notification at a time. */
    inner class Connection(val device: BluetoothDevice) : LinkTransport {
        var mtu = 23
        var subscribed = false
        private val queue = ArrayDeque<ByteArray>()
        private var inFlight = false
        private var queuedBytes = 0
        /** Bytes waiting to be notified; used to drop late audio before it is sealed. */
        val backlog: Int get() = queuedBytes

        override fun write(bytes: ByteArray) {
            // Enqueue at once when already on the link thread, so [backlog] is accurate for pacing.
            if (android.os.Looper.myLooper() == handler.looper) enqueue(bytes) else handler.post { enqueue(bytes) }
        }

        private fun enqueue(bytes: ByteArray) {
            if (gone) return // a replaced connection must never send its leftovers to the new session
            val chunk = (mtu - 3).coerceIn(20, BleSpec.MAX_CHUNK)
            var i = 0
            while (i < bytes.size) { val n = minOf(chunk, bytes.size - i); queue.addLast(bytes.copyOfRange(i, i + n)); i += n }
            queuedBytes += bytes.size
            if (queuedBytes > MAX_QUEUED_BYTES) {
                LinkLog.add("send queue full (${queuedBytes / 1024} KB): disconnecting")
                close()
                return
            }
            pump()
        }

        private var sentSeq = 0
        private var busyRetries = 0

        /** Set once Android reported this connection gone or a newer one from the same phone replaced it. */
        var gone = false
        /** The client has written to this connection (its session started). */
        var used = false

        // Never cancel by device once gone: the same address may already belong to a newer connection.
        override fun close() { handler.post { if (!gone) server?.cancelConnection(device) } }

        fun pump() {
            if (gone || inFlight || !subscribed) return
            val s = server ?: return
            val next = queue.removeFirstOrNull() ?: return
            queuedBytes -= next.size
            inFlight = true
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                s.notifyCharacteristicChanged(device, tx, false, next) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                tx.value = next
                @Suppress("DEPRECATION")
                s.notifyCharacteristicChanged(device, tx, false)
            }
            if (!ok) {
                inFlight = false; queue.addFirst(next); queuedBytes += next.size
                if (++busyRetries % 50 == 0) LinkLog.add("notify busy x$busyRetries")
                handler.postDelayed({ pump() }, 20)
                return
            }
            // Some phones never call onNotificationSent: don't let one lost confirmation stall the link.
            val seq = ++sentSeq
            handler.postDelayed({ if (inFlight && sentSeq == seq) { inFlight = false; pump() } }, BleSpec.SEND_WATCHDOG_MS)
        }

        fun onSent(status: Int) {
            if (status != 0) LinkLog.add("notification failed, status $status")
            inFlight = false; pump()
        }
    }

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private val connections = HashMap<String, Connection>()
    /** Pieces of a pending long (prepared) write per device; touched from Binder threads, so synchronized. */
    private val prepared = HashMap<String, java.io.ByteArrayOutputStream>()
    private var advertisingFlags = -1
    private lateinit var tx: BluetoothGattCharacteristic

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
        tx = BluetoothGattCharacteristic(BleSpec.TX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ)
        tx.addDescriptor(BluetoothGattDescriptor(BleSpec.CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        s.addService(service)
        server = s
        return true
    }

    /** (Re)advertises the service UUID, with the pairing flag when the owner opened pairing. No device name. */
    fun advertise(pairingOpen: Boolean) {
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
        runCatching { server?.close() }
        server = null
    }

    fun disconnect(device: BluetoothDevice) { runCatching { server?.cancelConnection(device) } }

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
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                LinkLog.add("client ${if (newState == BluetoothProfile.STATE_CONNECTED) "connected" else "disconnected"}, status $status, ${connections.size} open")
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    // Android may report CONNECTED twice for one link; a genuinely new session is detected when the
                    // client subscribes again (see onDescriptorWriteRequest).
                    if (connections.containsKey(device.address)) return@post
                    if (connections.size >= MAX_CONNECTIONS) { LinkLog.add("too many connections: refused"); server?.cancelConnection(device); return@post }
                    val c = Connection(device)
                    connections[device.address] = c
                    listener.onConnected(device, c)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    synchronized(prepared) { prepared.remove(device.address) }
                    connections.remove(device.address)?.let { it.gone = true; listener.onDisconnected(device) }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post { LinkLog.add("MTU $mtu"); connections[device.address]?.mtu = mtu.coerceIn(23, BleSpec.DESIRED_MTU) }
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                                                  preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            if (preparedWrite) {
                // A "long write": the central (iOS does this for values above MTU - 3 written with response) sends
                // the value in pieces and then an execute request. Collect the pieces; deliver on execute.
                val ok = characteristic.uuid == BleSpec.RX && value != null && offset >= 0 && offset <= MAX_PREPARED &&
                    value.size <= MAX_PREPARED - offset && synchronized(prepared) {
                        val buf = prepared.getOrPut(device.address) { java.io.ByteArrayOutputStream() }
                        // Pieces must arrive in order; anything else would corrupt the record stream.
                        if (offset == buf.size()) { buf.write(value); true } else { prepared.remove(device.address); false }
                    }
                // The response to a prepare request echoes the value, as the ATT protocol requires.
                if (responseNeeded) server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, value)
                return
            }
            val ok = characteristic.uuid == BleSpec.RX && offset == 0 && value != null && value.size <= BleSpec.DESIRED_MTU
            if (responseNeeded) server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            if (ok) { val copy = value!!.copyOf(); handler.post { connections[device.address]?.let { it.used = true; listener.onBytes(device, copy) } } }
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val bytes = synchronized(prepared) { prepared.remove(device.address)?.toByteArray() }
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (execute && bytes != null && bytes.isNotEmpty()) handler.post { connections[device.address]?.let { it.used = true; listener.onBytes(device, bytes) } }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val ok = descriptor.uuid == BleSpec.CCCD && value != null && value.size == 2
            if (responseNeeded) server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            if (ok) handler.post {
                LinkLog.add("client subscribed")
                val on = value!![0].toInt() and 0x01 != 0
                var c = connections[device.address] ?: return@post
                if (on && c.used) {
                    // Clients subscribe once per connection, before their first write. A subscription on a
                    // connection that already carried data means the phone reconnected before Android reported the
                    // old link as gone (its supervision timeout can take 20 s or more). Keeping the old session would
                    // send the new handshake into it, where it is ignored or rejected, and the client would retry for
                    // ever. Start a fresh connection object and link, and drop anything still queued for the old one.
                    LinkLog.add("same client reconnected: starting a new session")
                    c.gone = true
                    synchronized(prepared) { prepared.remove(device.address) }
                    listener.onDisconnected(device)
                    val fresh = Connection(device).also { it.mtu = c.mtu }
                    connections[device.address] = fresh
                    listener.onConnected(device, fresh)
                    c = fresh
                }
                c.subscribed = on
                c.pump()
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val on = connections[device.address]?.subscribed == true
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, if (on) byteArrayOf(1, 0) else byteArrayOf(0, 0))
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post { connections[device.address]?.onSent(status) }
        }
    }

    private companion object {
        const val MAX_CONNECTIONS = 3
        /** A peer that stops reading must not make the gateway buffer without bound. */
        const val MAX_QUEUED_BYTES = 2 * 1024 * 1024
        /** Largest long write accepted (an attribute value is at most 512 bytes). */
        const val MAX_PREPARED = 512
    }
}
