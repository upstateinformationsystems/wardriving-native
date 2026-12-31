// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later
import CoreBluetooth
import CoreLocation

/// GATES G9: iOS background execution + state restoration.
///
/// `bluetooth-central` (in Info.plist UIBackgroundModes) lets Core Bluetooth keep
/// our radio link alive off-screen, and state preservation & restoration lets iOS
/// relaunch the app into the background when a peripheral event occurs — the exact
/// "mesh radio in a pocket" behaviour the Wardriving survey needs.
///
/// Combined with `location` background mode + `allowsBackgroundLocationUpdates`,
/// the app delivers continuous GPS for grid mapping while locked or backgrounded
/// (Apple's documented navigation / continuous-tracking category).

final class BackgroundTracker: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, CLLocationManagerDelegate {

    /// **Must** match a restoration id across relaunches so iOS can hand the
    /// central-manager state back after it relaunches the app into the background.
    private static let centralRestorationId = "org.wardriving.background.central"

    private(set) var central: CBCentralManager!
    private let location = CLLocationManager()

    /// UI hooks (main-thread work is dispatched by the consumer).
    var onState: ((Bool) -> Void)?
    var onFix: ((CLLocation) -> Void)?

    override init() {
        super.init()
        configureCentral()
        configureLocation()
    }

    // MARK: - Core Bluetooth with state restoration

    private func configureCentral() {
        // Passing CBCentralManagerOptionRestoreIdentifierKey opts into state
        // preservation & restoration: iOS keeps scanning/connections/subscriptions
        // working on our behalf after termination and relaunches the app in the
        // background to deliver events.
        central = CBCentralManager(
            delegate: self,
            queue: nil,
            options: [
                CBCentralManagerOptionRestoreIdentifierKey: Self.centralRestorationId,
            ]
        )
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        onState?(central.state == .poweredOn)
        guard central.state == .poweredOn else { return }
        // Scan for the Meshtastic GATT service (0x1234-based UUID in the next
        // milestone). With a restoration id, the scan request is preserved across
        // termination.
        central.scanForPeripherals(withServices: nil, options: nil)
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        // iOS relaunched us in the background to hand back state. Re-scan /
        // reconnect from the restored peripherals list.
        let restored = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
        for p in restored where p.state == .connected {
            p.delegate = self
        }
        onState?(true)
        central.scanForPeripherals(withServices: nil, options: nil)
    }

    // MARK: - Continuous background location

    private func configureLocation() {
        location.delegate = self
        location.desiredAccuracy = kCLLocationAccuracyBest
        // The blue background-location indicator shows while this is true and the
        // app is backgrounded. MUST be paired with UIBackgroundModes=location or
        // it is a fatal error.
        location.allowsBackgroundLocationUpdates = true
        // false (was true): Apple warns a Core-Location pause ends location
        // access for When-In-Use apps until the next launch — fatal for a
        // driving tracker that idles at lights. See SurveyController.bootstrap.
        location.pausesLocationUpdatesAutomatically = false
        location.activityType = .automotiveNavigation
    }

    func requestPermission() {
        // "Always" is required to track while the phone is locked/off-screen.
        location.requestAlwaysAuthorization()
    }

    func startTracking() {
        location.startUpdatingLocation()
    }

    func locationManager(_ manager: CLLocationManager,
                         didUpdateLocations locations: [CLLocation]) {
        guard let fix = locations.last, fix.horizontalAccuracy >= 0 else { return }
        // Feed the location into the survey engine's position source; the broad-
        // cast ping format is core/BridgeText `0|lat|lon`.
        onFix?(fix)
    }
}
