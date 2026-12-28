import CoreBluetooth
import Foundation

/// App-lifetime singleton owner of `CBCentralManager` with CoreBluetooth state
/// restoration (`CBCentralManagerOptionRestoreIdentifierKey`).
///
/// Responsibilities:
/// 1. Instantiated at app launch inside `AppDelegate` so iOS can deliver
///    `centralManager(_:willRestoreState:)` on background relaunch before any SwiftUI
///    view appears.
/// 2. Routes central delegate events to the currently active `BLETransport` (at most
///    one in-flight BLE session at a time).
/// 3. Manages cooldown-gated passive `central.connect(peripheral)` requests so iOS
///    can wake/relaunch the app when the ring next advertises, without looping on
///    disconnect or holding the ring's single BLE link after a sync finishes.
final class CentralManagerCoordinator: NSObject, CBCentralManagerDelegate, @unchecked Sendable {
    static let shared = CentralManagerCoordinator()
    static let restoreIdentifier = "md.thomas.openoura.central"

    let bleQueue = DispatchQueue(label: "md.thomas.openoura.ble", qos: .userInitiated)

    /// Invoked on `bleQueue` when a restored or passively armed background connection
    /// completes with no foreground transport active.
    var onBackgroundPeripheralConnected: ((CBPeripheral, String) -> Void)?

    private var central: CBCentralManager?
    private weak var activeTransport: BLETransport?
    private var restoredPeripherals: [CBPeripheral] = []
    private var pendingBackgroundPeripheral: CBPeripheral?
    private var pendingBackgroundConnectArmed = false
    private var pendingConnectFromRestoration = false
    private var deferredArmRequest: (id: UUID, reason: String)?

    private override init() {
        super.init()
    }

    /// True if CoreBluetooth already holds legacy app-wide Bluetooth authorization
    /// (e.g. an upgraded install from before AccessorySetupKit).
    var hasLegacyBluetoothAuthorization: Bool {
        CBCentralManager.authorization == .allowedAlways
    }

    /// Create the singleton `CBCentralManager` once. Pass `sync: true` from
    /// `application(_:didFinishLaunchingWithOptions:)` so CoreBluetooth sees the
    /// restoration identifier before launch completes.
    func ensureStarted(reason: String, sync: Bool = false) {
        let startBlock = {
            guard self.central == nil else { return }
            dlog("ble", "initializing singleton CBCentralManager restoreID=\(Self.restoreIdentifier) reason=\(reason)")
            self.central = CBCentralManager(
                delegate: self,
                queue: self.bleQueue,
                options: [
                    CBCentralManagerOptionRestoreIdentifierKey: Self.restoreIdentifier,
                    CBCentralManagerOptionShowPowerAlertKey: false,
                ]
            )
        }
        if sync {
            bleQueue.sync(execute: startBlock)
        } else {
            bleQueue.async(execute: startBlock)
        }
    }

    // MARK: - Active Transport Handoff (called on bleQueue)

    func attachOnQueue(_ transport: BLETransport) -> CBCentralManager {
        if central == nil {
            dlog("ble", "lazy-initializing singleton CBCentralManager restoreID=\(Self.restoreIdentifier)")
            central = CBCentralManager(
                delegate: self,
                queue: bleQueue,
                options: [
                    CBCentralManagerOptionRestoreIdentifierKey: Self.restoreIdentifier,
                    CBCentralManagerOptionShowPowerAlertKey: false,
                ]
            )
        }
        // Cancel any passive background pending connect so it cannot race the active sync
        // or keep holding an unrelated peripheral. If the active transport is adopting the
        // exact peripheral that just connected passively, transfer ownership cleanly.
        if let pending = pendingBackgroundPeripheral {
            if transport.ownsOnQueue(pending) {
                pendingBackgroundPeripheral = nil
                pendingBackgroundConnectArmed = false
                pendingConnectFromRestoration = false
            } else {
                cancelPendingBackgroundConnectOnQueue(reason: "active-transport-attach")
            }
        }
        deferredArmRequest = nil
        activeTransport = transport
        return central!
    }

    func detachOnQueue(_ transport: BLETransport) {
        if activeTransport === transport {
            activeTransport = nil
        }
    }

    func isActiveOnQueue(_ transport: BLETransport) -> Bool {
        activeTransport === transport
    }

    func cancelConnection(_ peripheral: CBPeripheral) {
        bleQueue.async {
            self.central?.cancelPeripheralConnection(peripheral)
            if self.pendingBackgroundPeripheral?.identifier == peripheral.identifier {
                self.pendingBackgroundPeripheral = nil
                self.pendingBackgroundConnectArmed = false
                self.pendingConnectFromRestoration = false
            }
        }
    }

    // MARK: - Passive Pending Background Connect

    /// Arms a zero-timeout passive `central.connect(peripheral)` so iOS wakes or
    /// relaunches the app when the ring next advertises. Caller must enforce cooldown
    /// via `BackgroundSyncPolicy.shouldArmPendingConnect`.
    func armPendingBackgroundConnect(peripheralID: UUID, reason: String) {
        bleQueue.async {
            guard self.activeTransport == nil else {
                dlog("ble", "skipping passive connect arm (\(reason)): active transport in flight")
                return
            }
            if self.central == nil {
                self.deferredArmRequest = (peripheralID, reason)
                self.central = CBCentralManager(
                    delegate: self,
                    queue: self.bleQueue,
                    options: [
                        CBCentralManagerOptionRestoreIdentifierKey: Self.restoreIdentifier,
                        CBCentralManagerOptionShowPowerAlertKey: false,
                    ]
                )
                return
            }
            guard let central = self.central else { return }
            guard central.state == .poweredOn else {
                self.deferredArmRequest = (peripheralID, reason)
                dlog("ble", "deferring passive connect arm (\(reason)): central state=\(Self.stateName(of: central.state))")
                return
            }
            self.armPendingOnQueue(central: central, peripheralID: peripheralID, reason: reason)
        }
    }

    func cancelPendingBackgroundConnect(reason: String) {
        bleQueue.async {
            self.deferredArmRequest = nil
            self.cancelPendingBackgroundConnectOnQueue(reason: reason)
        }
    }

    private func cancelPendingBackgroundConnectOnQueue(reason: String) {
        guard let pending = pendingBackgroundPeripheral else {
            pendingBackgroundConnectArmed = false
            pendingConnectFromRestoration = false
            return
        }
        if activeTransport?.ownsOnQueue(pending) != true {
            central?.cancelPeripheralConnection(pending)
        }
        pendingBackgroundPeripheral = nil
        pendingBackgroundConnectArmed = false
        pendingConnectFromRestoration = false
        dlog("ble", "cancelled passive pending connect reason=\(reason)")
    }

    private func armPendingOnQueue(central: CBCentralManager, peripheralID: UUID, reason: String) {
        guard activeTransport == nil else { return }
        if pendingBackgroundConnectArmed, pendingBackgroundPeripheral?.identifier == peripheralID {
            dlog("ble", "passive pending connect already armed id=\(peripheralID.uuidString.suffix(12))")
            return
        }
        if let existing = pendingBackgroundPeripheral, existing.identifier != peripheralID {
            central.cancelPeripheralConnection(existing)
            pendingBackgroundPeripheral = nil
            pendingBackgroundConnectArmed = false
        }

        let candidate = central.retrieveConnectedPeripherals(withServices: [RingUUID.service])
            .first(where: { $0.identifier == peripheralID })
            ?? central.retrievePeripherals(withIdentifiers: [peripheralID]).first

        guard let peripheral = candidate else {
            dlog("ble", "cannot arm passive connect (\(reason)): peripheral \(peripheralID.uuidString.suffix(12)) unknown to CoreBluetooth")
            return
        }

        pendingBackgroundPeripheral = peripheral
        pendingBackgroundConnectArmed = true
        pendingConnectFromRestoration = false

        if peripheral.state == .connected {
            dlog("ble", "passive arm (\(reason)) found ring already connected id=\(peripheral.identifier.uuidString.suffix(12)); triggering sync")
            pendingBackgroundConnectArmed = false
            let trigger = reason.hasPrefix("bg_refresh") ? "bg_refresh" : "background"
            onBackgroundPeripheralConnected?(peripheral, trigger)
            return
        }

        dlog("ble", "armed passive pending connect id=\(peripheral.identifier.uuidString.suffix(12)) reason=\(reason)")
        central.connect(peripheral, options: nil)
    }

    // MARK: - CBCentralManagerDelegate

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
        restoredPeripherals = peripherals
        let summary = peripherals.map {
            "\($0.identifier.uuidString.suffix(12)):\(Self.peripheralStateName($0.state))"
        }.joined(separator: ",")
        dlog("ble", "willRestoreState peripherals=\(peripherals.count) [\(summary)]")

        // Retain connecting/connected peripherals so CoreBluetooth delivers didConnect
        // once the central transitions to .poweredOn.
        let preferred = RingPreferences.preferredPeripheralID
        if let match = peripherals.first(where: { $0.identifier == preferred }) ?? peripherals.first {
            if match.state == .connecting || match.state == .connected {
                pendingBackgroundPeripheral = match
                pendingBackgroundConnectArmed = match.state == .connecting
                pendingConnectFromRestoration = true
            }
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        dlog("ble", "central state → \(Self.stateName(of: central.state))")
        activeTransport?.handleCentralStateUpdateOnQueue(central.state)

        guard central.state == .poweredOn else { return }

        if !restoredPeripherals.isEmpty {
            let restored = restoredPeripherals
            restoredPeripherals = []
            let preferred = RingPreferences.preferredPeripheralID
            let target = restored.first(where: { $0.identifier == preferred }) ?? restored.first
            for other in restored where other !== target {
                if activeTransport?.ownsOnQueue(other) != true {
                    central.cancelPeripheralConnection(other)
                }
            }
            if let target, activeTransport == nil {
                switch target.state {
                case .connected:
                    dlog("ble", "restored peripheral already connected id=\(target.identifier.uuidString.suffix(12)); starting restored background sync")
                    pendingBackgroundPeripheral = target
                    pendingBackgroundConnectArmed = false
                    pendingConnectFromRestoration = false
                    onBackgroundPeripheralConnected?(target, "restored")
                    return
                case .connecting:
                    dlog("ble", "restored peripheral still connecting id=\(target.identifier.uuidString.suffix(12)); awaiting didConnect")
                    pendingBackgroundPeripheral = target
                    pendingBackgroundConnectArmed = true
                    pendingConnectFromRestoration = true
                    return
                default:
                    dlog("ble", "restored peripheral id=\(target.identifier.uuidString.suffix(12)) state=\(Self.peripheralStateName(target.state))")
                    pendingBackgroundPeripheral = nil
                    pendingBackgroundConnectArmed = false
                    pendingConnectFromRestoration = false
                }
            }
        }

        if let deferred = deferredArmRequest, activeTransport == nil {
            deferredArmRequest = nil
            armPendingOnQueue(central: central, peripheralID: deferred.id, reason: deferred.reason)
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        activeTransport?.handleDiscoverOnQueue(peripheral, advertisementData: advertisementData, rssi: RSSI)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        if let active = activeTransport, active.ownsOnQueue(peripheral) {
            if pendingBackgroundPeripheral?.identifier == peripheral.identifier {
                pendingBackgroundPeripheral = nil
                pendingBackgroundConnectArmed = false
                pendingConnectFromRestoration = false
            }
            active.handleConnectOnQueue(peripheral)
            return
        }

        let isExpectedBackground = pendingBackgroundPeripheral?.identifier == peripheral.identifier
            || RingPreferences.preferredPeripheralID == peripheral.identifier
        if activeTransport == nil, isExpectedBackground {
            let trigger = pendingConnectFromRestoration ? "restored" : "background"
            pendingBackgroundPeripheral = peripheral
            pendingBackgroundConnectArmed = false
            pendingConnectFromRestoration = false
            dlog("ble", "passive background connect completed id=\(peripheral.identifier.uuidString.suffix(12)) trigger=\(trigger)")
            onBackgroundPeripheralConnected?(peripheral, trigger)
            return
        }

        dlog("ble", "unexpected didConnect id=\(peripheral.identifier.uuidString.suffix(12)) with no owner; disconnecting to free ring link")
        central.cancelPeripheralConnection(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if let active = activeTransport, active.ownsOnQueue(peripheral) {
            active.handleFailToConnectOnQueue(peripheral, error: error)
            return
        }
        if pendingBackgroundPeripheral?.identifier == peripheral.identifier {
            dlog("ble", "passive background connect failed id=\(peripheral.identifier.uuidString.suffix(12)): \(error.map(String.init(describing:)) ?? "none")")
            pendingBackgroundPeripheral = nil
            pendingBackgroundConnectArmed = false
            pendingConnectFromRestoration = false
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if let active = activeTransport, active.ownsOnQueue(peripheral) {
            active.handleDisconnectOnQueue(peripheral, error: error)
            return
        }
        if pendingBackgroundPeripheral?.identifier == peripheral.identifier {
            dlog("ble", "passive peripheral disconnected id=\(peripheral.identifier.uuidString.suffix(12)): \(error.map(String.init(describing:)) ?? "clean")")
            pendingBackgroundPeripheral = nil
            pendingBackgroundConnectArmed = false
            pendingConnectFromRestoration = false
        }
    }

    // MARK: - Formatting

    static func stateName(of state: CBManagerState) -> String {
        switch state {
        case .poweredOn: return "poweredOn"
        case .poweredOff: return "poweredOff"
        case .unauthorized: return "unauthorized (check Settings > Privacy > Bluetooth)"
        case .unsupported: return "unsupported"
        case .resetting: return "resetting"
        case .unknown: return "unknown (still initializing)"
        @unknown default: return "state \(state.rawValue)"
        }
    }

    static func peripheralStateName(_ state: CBPeripheralState) -> String {
        switch state {
        case .disconnected: return "disconnected"
        case .connecting: return "connecting"
        case .connected: return "connected"
        case .disconnecting: return "disconnecting"
        @unknown default: return "state(\(state.rawValue))"
        }
    }
}
