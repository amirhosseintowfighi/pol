package studio.virgule.pol.android.common

import java.util.UUID

/** GATT layout of the Pol link. Mirrored in ios/Pol/Link/BleSpec.swift and protocol/PROTOCOL.md §1. */
object BleSpec {
    val SERVICE: UUID = UUID.fromString("f103b6c9-f328-48b7-9d59-0306c22ce898")
    /** Client → gateway, write with response. */
    val RX: UUID = UUID.fromString("844270ab-fe95-4890-9f8b-47ea1d3d77aa")
    /** Gateway → client, notify. */
    val TX: UUID = UUID.fromString("1e99158f-f772-4fd5-9449-4cff9ee55c59")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** Bit 0 of the status byte in the advertisement: set while the gateway's pairing window is open. */
    const val FLAG_PAIRING = 0x01

    /**
     * The status byte travels as manufacturer data under 0xFFFF (the Bluetooth SIG's ID for unregistered use), after
     * a marker byte: [MARKER, flags]. Flags (3) + the 128-bit service UUID (18) + this (6) = 27 bytes, inside the
     * 31-byte limit of a legacy advertisement. Service data under the 128-bit UUID would need 19 bytes more and
     * makes advertising fail with ADVERTISE_FAILED_DATA_TOO_LARGE.
     */
    const val MANUFACTURER_ID = 0xFFFF
    const val MARKER: Byte = 0x50 // 'P'

    /** Reads the status byte from a scan record: manufacturer data first, then legacy service data. */
    fun flags(record: android.bluetooth.le.ScanRecord?): Int {
        val m = record?.getManufacturerSpecificData(MANUFACTURER_ID)
        if (m != null && m.size >= 2 && m[0] == MARKER) return m[1].toInt() and 0xFF
        return record?.getServiceData(android.os.ParcelUuid(SERVICE))?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
    }
    const val DESIRED_MTU = 517

    /**
     * Largest piece written or notified at once. An attribute value is at most 512 bytes (Bluetooth Core spec), and
     * some Android versions silently cut longer notifications to 512, which corrupts the record stream. MTU - 3 can be
     * 514, so pieces are capped below that with some margin.
     */
    const val MAX_CHUNK = 500

    /** If the system never confirms a notification or write (seen on some phones), carry on after this long. */
    const val SEND_WATCHDOG_MS = 300L
}
