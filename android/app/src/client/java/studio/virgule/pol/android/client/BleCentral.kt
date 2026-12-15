package studio.virgule.pol.android.client

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.ParcelUuid
import studio.virgule.pol.android.common.BleSpec
import studio.virgule.pol.android.common.LinkLog
import studio.virgule.pol.android.common.SafeLog
import studio.virgule.pol.core.link.LinkTransport

/**
 * BLE central for the Android client. Scans only for the Pol service UUID (BLUETOOTH_SCAN is declared
 * neverForLocation), connects, and exposes the link as a byte stream. Every callback is re-posted to [handler].
 */
@SuppressLint("MissingPermission") // Used only after BLUETOOTH_SCAN / BLUETOOTH_CONNECT are granted.
class BleCentral(private val ctx: Context, private val handler: Handler) {

    data class Found(val device: BluetoothDevice, val pairing: Boolean, val rssi: Int)

    interface ConnectionListener {
        fun onReady(transport: LinkTransport)
        fun onBytes(bytes: ByteArray)
        fun onDisconnected()
    }

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    val bluetoothOn get() = manager.adapter?.isEnabled == true

    private var scanCallback: ScanCallback? = null

    fun startScan(lowPower: Boolean, onFound: (Found) -> Unit): Boolean {
        stopScan()
        val scanner = manager.adapter?.bluetoothLeScanner ?: return false
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val flags = BleSpec.flags(result.scanRecord)
                handler.post { onFound(Found(result.device, flags and BleSpec.FLAG_PAIRING != 0, result.rssi)) }
            }
            override fun onScanFailed(errorCode: Int) { LinkLog.add("scan failed, code $errorCode") }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleSpec.SERVICE)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(if (lowPower) ScanSettings.SCAN_MODE_LOW_POWER else ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val ok = runCatching { scanner.startScan(listOf(filter), settings, cb); scanCallback = cb; true }.getOrDefault(false)
        LinkLog.add(if (ok) "scanning" else "scan could not start")
        return ok
    }

    fun stopScan() {
        scanCallback?.let { cb -> runCatching { manager.adapter?.bluetoothLeScanner?.stopScan(cb) } }
        scanCallback = null
    }

    /** One GATT connection to a gateway. */
    inner class Connection(private val device: BluetoothDevice, private val listener: ConnectionListener) : LinkTransport {
        private var gatt: BluetoothGatt? = null
        private var rx: BluetoothGattCharacteristic? = null
        private var mtu = 23
        private val queue = ArrayDeque<ByteArray>()
        private var writing = false
        private var closed = false
        private var queuedBytes = 0
        private var attempts = 0
        private var ready = false
        private var discovering = false

        private fun discover(g: BluetoothGatt) {
            if (discovering || closed) return
            discovering = true
            if (!g.discoverServices()) { LinkLog.add("service discovery could not start"); close() }
        }

        fun connect() {
            attempts++
            LinkLog.add("connecting (attempt $attempts)")
            gatt = device.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE)
            // A connect attempt to a device that went away can hang; give up after 12 s.
            val attempt = attempts
            handler.postDelayed({ if (!ready && !closed && attempt == attempts) { LinkLog.add("connect timed out"); close() } }, 12_000)
        }

        /** The first connection after a scan often fails with status 133 (GATT_ERROR) on Android; try once more. */
        private fun retryOrClose(): Boolean {
            if (ready || closed || attempts >= 2) return false
            runCatching { gatt?.close() }
            gatt = null; rx = null; mtu = 23; discovering = false
            handler.postDelayed({ if (!closed) connect() }, 600)
            return true
        }

        override fun write(bytes: ByteArray) {
            handler.post {
                if (closed) return@post
                val n = (mtu - 3).coerceIn(20, BleSpec.MAX_CHUNK)
                var i = 0
                while (i < bytes.size) { val k = minOf(n, bytes.size - i); queue.addLast(bytes.copyOfRange(i, i + k)); i += k }
                queuedBytes += bytes.size
                if (queuedBytes > 512 * 1024) { close(); return@post }
                pump()
            }
        }

        private fun pump() {
            if (writing || closed) return
            val g = gatt ?: return
            val c = rx ?: return
            val next = queue.removeFirstOrNull() ?: return
            queuedBytes -= next.size
            writing = true
            val ok = if (android.os.Build.VERSION.SDK_INT >= 33) {
                // Without response: call audio needs ~50 writes/s. The link layer still acknowledges each packet, and
                // onCharacteristicWrite still paces the queue, so nothing is dropped silently.
                g.writeCharacteristic(c, next, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION") run { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE; c.value = next; g.writeCharacteristic(c) }
            }
            if (!ok) { writing = false; queue.addFirst(next); queuedBytes += next.size; handler.postDelayed({ pump() }, 30); return }
            val seq = ++writeSeq
            handler.postDelayed({ if (writing && writeSeq == seq && !closed) { writing = false; pump() } }, BleSpec.SEND_WATCHDOG_MS)
        }
        private var writeSeq = 0

        override fun close() {
            handler.post {
                if (closed) return@post
                closed = true
                runCatching { gatt?.disconnect(); gatt?.close() }
                gatt = null
                listener.onDisconnected()
            }
        }

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                handler.post {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        LinkLog.add("connected")
                        // Short connection intervals: the sync and call audio need the throughput.
                        runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                        if (manager.adapter?.isLe2MPhySupported == true) runCatching {
                            g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                        }
                        if (!g.requestMtu(BleSpec.DESIRED_MTU)) discover(g)
                        // Some phones never answer the MTU request: carry on with the default after 2 s.
                        else handler.postDelayed({ if (gatt === g && !closed) discover(g) }, 2_000)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                        LinkLog.add("disconnected, status $status")
                        if (!retryOrClose()) close()
                    }
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                handler.post { LinkLog.add("MTU $mtu, status $status"); if (status == BluetoothGatt.GATT_SUCCESS) this@Connection.mtu = mtu; discover(g) }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                handler.post {
                    val s = g.getService(BleSpec.SERVICE)
                    val r = s?.getCharacteristic(BleSpec.RX)
                    val t = s?.getCharacteristic(BleSpec.TX)
                    val d = t?.getDescriptor(BleSpec.CCCD)
                    if (r == null || t == null || d == null) { LinkLog.add("Pol service not found (status $status)"); close(); return@post }
                    g.setCharacteristicNotification(t, true)
                    // The gateway sends indications (acknowledged); older gateways used notifications.
                    val enable = if (t.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) byteArrayOf(2, 0) else byteArrayOf(1, 0)
                    val ok = if (android.os.Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, enable) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                    else @Suppress("DEPRECATION") run { d.value = enable; g.writeDescriptor(d) }
                    if (!ok) { LinkLog.add("subscribe failed"); close(); return@post }
                    rx = r
                }
            }

            override fun onServiceChanged(g: BluetoothGatt) {
                handler.post { LinkLog.add("gateway service changed: reconnecting"); close() }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: android.bluetooth.BluetoothGattDescriptor, status: Int) {
                handler.post {
                    LinkLog.add("subscribed, status $status")
                    if (status == BluetoothGatt.GATT_SUCCESS) { ready = true; listener.onReady(this@Connection) } else close()
                }
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                handler.post {
                    writing = false
                    if (status != BluetoothGatt.GATT_SUCCESS) { LinkLog.add("write failed, status $status"); close() } else pump()
                }
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                if (characteristic.uuid != BleSpec.TX) return
                val copy = value.copyOf()
                handler.post { if (!closed) listener.onBytes(copy) }
            }

            @Deprecated("Android 12 and lower")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (android.os.Build.VERSION.SDK_INT >= 33) return
                onCharacteristicChanged(g, characteristic, characteristic.value ?: return)
            }
        }
    }
}
