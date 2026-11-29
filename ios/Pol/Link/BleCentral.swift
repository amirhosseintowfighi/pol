@preconcurrency import CoreBluetooth
import Foundation

enum BleSpec {
    static let service = CBUUID(string: "F103B6C9-F328-48B7-9D59-0306C22CE898")
    static let rx = CBUUID(string: "844270AB-FE95-4890-9F8B-47EA1D3D77AA")
    static let tx = CBUUID(string: "1E99158F-F772-4FD5-9449-4CFF9EE55C59")
    static let flagPairing: UInt8 = 0x01
    /// The status byte is sent as manufacturer data under 0xFFFF after a marker byte: FF FF 50 <flags>.
    static let marker: UInt8 = 0x50

    /// Reads the gateway's status byte: manufacturer data first, then legacy service data.
    static func flags(_ advertisementData: [String: Any]) -> UInt8 {
        if let m = advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data, m.count >= 4,
           m[m.startIndex] == 0xFF, m[m.startIndex + 1] == 0xFF, m[m.startIndex + 2] == marker {
            return m[m.startIndex + 3]
        }
        let data = (advertisementData[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data])?[service]
        return data?.first ?? 0
    }
    static let restoreId = "studio.virgule.pol.central"
}

@MainActor
protocol BleCentralDelegate: AnyObject {
    func bleStateChanged(poweredOn: Bool, unauthorized: Bool)
    func bleFound(_ peripheral: CBPeripheral, pairing: Bool)
    func bleReady(_ connection: BleConnection)
    func bleBytes(_ data: Data)
    func bleDisconnected(_ peripheral: CBPeripheral)
}

/// One GATT connection carrying the record stream. Writes are queued and sent without response, paced by
/// CoreBluetooth's flow control (`canSendWriteWithoutResponse` / `peripheralIsReady`): the link layer still
/// acknowledges every packet, and call audio needs ~50 writes per second, which acknowledged writes can't sustain.
///
/// Pieces are at most `maximumWriteValueLength(for: .withoutResponse)` (ATT MTU − 3), capped at 500 bytes. The
/// `.withResponse` length is always 512 on iOS whatever the MTU, and longer values become "long writes" (prepare +
/// execute), which older gateways refused: every text longer than a few dozen characters then broke the link and
/// the app reconnected and re-sent it for ever.
@MainActor
final class BleConnection: LinkTransport {
    let peripheral: CBPeripheral
    fileprivate var rx: CBCharacteristic?
    /// Subscribed to the gateway's notifications: the record stream can start.
    fileprivate(set) var ready = false
    private var queue: [Data] = []
    private var queued = 0
    private weak var central: BleCentral?

    fileprivate init(_ p: CBPeripheral, central: BleCentral) { peripheral = p; self.central = central }

    static let maxChunk = 500

    func write(_ data: Data) {
        let n = min(Self.maxChunk, max(20, peripheral.maximumWriteValueLength(for: .withoutResponse)))
        var i = data.startIndex
        while i < data.endIndex { let e = data.index(i, offsetBy: n, limitedBy: data.endIndex) ?? data.endIndex; queue.append(Data(data[i..<e])); i = e }
        queued += data.count
        if queued > 512 * 1024 { close(); return }
        pump()
    }

    fileprivate func pump() {
        guard let c = rx else { return }
        while !queue.isEmpty, peripheral.canSendWriteWithoutResponse {
            let next = queue.removeFirst()
            queued -= next.count
            peripheral.writeValue(next, for: c, type: .withoutResponse)
        }
    }

    fileprivate func didWrite(error: Error?) {
        if error != nil { close() } else { pump() }
    }

    func close() { central?.disconnect(peripheral) }
}

/// CoreBluetooth central: scans only for the Pol service, supports state restoration so iOS can relaunch
/// the app in the background when the gateway sends data.
@MainActor
final class BleCentral: NSObject {
    weak var delegate: BleCentralDelegate?
    private var manager: CBCentralManager!
    private var connections: [UUID: BleConnection] = [:]
    private(set) var poweredOn = false

    override init() {
        super.init()
        // Creating the manager is what shows the Bluetooth permission prompt, so this object is only created
        // when the user starts pairing (or after they already paired).
        manager = CBCentralManager(delegate: self, queue: .main, options: [CBCentralManagerOptionRestoreIdentifierKey: BleSpec.restoreId])
    }

    var authorizationDenied: Bool { CBManager.authorization == .denied || CBManager.authorization == .restricted }

    func scan() {
        guard poweredOn else { return }
        manager.scanForPeripherals(withServices: [BleSpec.service], options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
    }

    func stopScan() { if manager.isScanning { manager.stopScan() } }

    /// CoreBluetooth never times out a connection attempt on its own; a gateway that went away (or rotated its
    /// address) would leave the app "connecting" for ever. Give up after this long and let the caller retry.
    static let connectTimeout: TimeInterval = 15

    func connect(_ p: CBPeripheral) {
        let c = BleConnection(p, central: self)
        connections[p.identifier] = c
        p.delegate = self
        manager.connect(p, options: nil)
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.connectTimeout) { [weak self, weak c] in
            MainActor.assumeIsolated {
                guard let self, let c, self.connections[p.identifier] === c, !c.ready else { return }
                // Cancelling a pending connection reports didDisconnect / didFailToConnect, which retries.
                self.manager.cancelPeripheralConnection(p)
            }
        }
    }

    func disconnect(_ p: CBPeripheral) { manager.cancelPeripheralConnection(p) }
}

extension BleCentral: @preconcurrency CBCentralManagerDelegate, @preconcurrency CBPeripheralDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        poweredOn = central.state == .poweredOn
        delegate?.bleStateChanged(poweredOn: poweredOn, unauthorized: central.state == .unauthorized)
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        // Restored connections are dropped and re-established cleanly: a session cannot be resumed mid-stream.
        for p in (dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral]) ?? [] { central.cancelPeripheralConnection(p) }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        delegate?.bleFound(peripheral, pairing: BleSpec.flags(advertisementData) & BleSpec.flagPairing != 0)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        peripheral.discoverServices([BleSpec.service])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        connections[peripheral.identifier] = nil
        delegate?.bleDisconnected(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        connections[peripheral.identifier] = nil
        delegate?.bleDisconnected(peripheral)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let s = peripheral.services?.first(where: { $0.uuid == BleSpec.service }) else { disconnect(peripheral); return }
        peripheral.discoverCharacteristics([BleSpec.rx, BleSpec.tx], for: s)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let chars = service.characteristics ?? []
        guard let rx = chars.first(where: { $0.uuid == BleSpec.rx }), let tx = chars.first(where: { $0.uuid == BleSpec.tx }) else {
            disconnect(peripheral); return
        }
        connections[peripheral.identifier]?.rx = rx
        peripheral.setNotifyValue(true, for: tx)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.isNotifying, let c = connections[peripheral.identifier] else { disconnect(peripheral); return }
        c.ready = true
        delegate?.bleReady(c)
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        connections[peripheral.identifier]?.pump()
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == BleSpec.tx, let v = characteristic.value else { return }
        delegate?.bleBytes(v)
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        connections[peripheral.identifier]?.didWrite(error: error)
    }
}
