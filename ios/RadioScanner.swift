// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import CoreBluetooth
import Foundation

/// Discovers Meshtastic radios via CoreBluetooth — the iOS analog of Android's
/// RadioFinder. Same scan filter: the Meshtastic primary GATT service UUID.
final class RadioScanner: NSObject, CBCentralManagerDelegate {
    /// The Meshtastic primary GATT service UUID (same constant as RadioFinder.kt).
    static let meshServiceUUID = CBUUID(string: "6BA1B218-15A8-461F-9FA8-5DCAE273EAFD")

    struct Found: Identifiable, Hashable {
        let name: String
        let id: UUID          // CoreBluetooth peripheral identifier — passed to Kotlin
        let rssi: Int
    }

    private(set) var found: [UUID: Found] = [:]
    var onFound: (([Found]) -> Void)?
    var poweredOn = false { didSet { onPower?(poweredOn) } }
    var onPower: ((Bool) -> Void)?

    private var central: CBCentralManager!
    private var scanning = false

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
    }

    func startScan() {
        found.removeAll()
        scanning = true
        guard poweredOn else { return }
        central.scanForPeripherals(withServices: [Self.meshServiceUUID],
                                    options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
    }

    func stopScan() {
        scanning = false
        if poweredOn { central.stopScan() }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        poweredOn = central.state == .poweredOn
        if poweredOn && scanning {
            central.scanForPeripherals(withServices: [Self.meshServiceUUID],
                                        options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let name = peripheral.name
            ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? "Meshtastic_\(peripheral.identifier.uuidString.prefix(4))"
        // Rotation de-dup: Meshtastic nodes rotate their BLE random address, so the
        // SAME node can re-advertise under a NEW CBPeripheral identifier. With
        // AllowDuplicates=false the stale entry would otherwise linger and the picker
        // could offer a dead identifier. Drop any older entry sharing this name so the
        // list only ever shows each node's CURRENT identifier.
        found = found.filter { $0.value.name != name }
        found[peripheral.identifier] = Found(name: name, id: peripheral.identifier, rssi: RSSI.intValue)
        let sorted = found.values.sorted { a, b in
            if a.name.hasPrefix("Meshtastic_a29a") != b.name.hasPrefix("Meshtastic_a29a") {
                return a.name.hasPrefix("Meshtastic_a29a")
            }
            return a.rssi > b.rssi
        }
        onFound?(sorted)
    }
}
