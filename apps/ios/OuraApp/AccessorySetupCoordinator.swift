import CoreBluetooth
import Foundation
import UIKit
#if canImport(AccessorySetupKit)
import AccessorySetupKit
#endif

/// Manages iOS 18+/26+ `AccessorySetupKit` (`ASAccessorySession`) authorization for
/// the wearer's Oura ring. Per Apple TN3115, on iOS 26+ CoreBluetooth state restoration
/// only relaunches a memory-evicted app for accessories authorized via AccessorySetupKit.
///
/// Works independently of factory-reset pairing so both brand-new pairings and existing
/// keyed rings (with a pasted 16-byte auth key) can authorize background wake in one tap.
@MainActor
final class AccessorySetupCoordinator: ObservableObject {
    static let shared = AccessorySetupCoordinator()

    @Published private(set) var isSupported: Bool = false
    @Published private(set) var isActivated: Bool = false
    @Published private(set) var hasAuthorizedAccessory: Bool = false
    @Published private(set) var authorizedBluetoothIdentifier: UUID?
    @Published private(set) var authorizedDisplayName: String?
    @Published private(set) var isPresentingPicker: Bool = false
    @Published private(set) var lastError: String?

    var onAccessoryAuthorized: ((UUID) -> Void)?

    #if canImport(AccessorySetupKit)
    private var sessionStorage: Any?
    private var activating = false
    private var activationWaiters: [CheckedContinuation<Bool, Never>] = []
    private var pickerWaiter: CheckedContinuation<UUID?, Never>?
    #endif

    private init() {
        #if canImport(AccessorySetupKit)
        if #available(iOS 18.0, *) {
            isSupported = true
        }
        #endif
    }

    func activate() {
        #if canImport(AccessorySetupKit)
        guard #available(iOS 18.0, *) else { return }
        guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else { return }
        guard !isActivated, !activating else { return }
        activating = true

        let session = ASAccessorySession()
        if #available(iOS 26.0, *) {
            let settings = ASPickerDisplaySettings.default
            settings.discoveryTimeout = .short
            session.pickerDisplaySettings = settings
        }
        sessionStorage = session
        dlog("ask", "activating ASAccessorySession")
        session.activate(on: .main) { [weak self] event in
            Task { @MainActor [weak self] in
                self?.handle(event: event)
            }
        }
        #endif
    }

    /// Presents the iOS AccessorySetupKit picker to authorize an Oura ring.
    /// Returns the authorized Bluetooth peripheral UUID when selected, or nil if cancelled/failed.
    @discardableResult
    func presentPicker() async -> UUID? {
        #if canImport(AccessorySetupKit)
        guard #available(iOS 18.0, *) else { return nil }
        lastError = nil

        if !isActivated {
            activate()
            let ready = await waitForActivation(timeout: 3.0)
            guard ready else {
                lastError = "Accessory Setup session did not activate."
                dlog("ask", "picker aborted: session failed to activate")
                return nil
            }
        }

        guard let session = sessionStorage as? ASAccessorySession else { return nil }
        if isPresentingPicker {
            dlog("ask", "picker already active")
            return authorizedBluetoothIdentifier
        }

        // Match strictly on the Oura ring primary service UUID so the Ring 5 charging
        // case (same 0x02B2 company ID, different service UUID) does not appear in the picker.
        let descriptor = ASDiscoveryDescriptor()
        descriptor.bluetoothServiceUUID = RingUUID.service
        let item = ASPickerDisplayItem(
            name: "Oura Ring",
            productImage: Self.ringPickerImage(),
            descriptor: descriptor
        )

        isPresentingPicker = true
        return await withCheckedContinuation { (continuation: CheckedContinuation<UUID?, Never>) in
            pickerWaiter = continuation
            dlog("ask", "presenting AccessorySetupKit picker for service \(RingUUID.service.uuidString)")
            session.showPicker(for: [item]) { [weak self] error in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    if let error {
                        self.isPresentingPicker = false
                        let nsError = error as NSError
                        if nsError.domain == ASErrorDomain,
                           nsError.code == ASError.Code.userCancelled.rawValue {
                            dlog("ask", "picker cancelled by user")
                        } else {
                            self.lastError = error.localizedDescription
                            dlog("ask", "showPicker failed: \(error)")
                        }
                        self.finishPicker(with: nil)
                    }
                }
            }
        }
        #else
        return nil
        #endif
    }

    /// Removes the currently authorized Oura ring accessory from AccessorySetupKit so
    /// the wearer can switch rings or re-authorize cleanly.
    func removeAuthorizedAccessory() async {
        #if canImport(AccessorySetupKit)
        guard #available(iOS 18.0, *),
              let session = sessionStorage as? ASAccessorySession else { return }
        let targets = session.accessories
        guard !targets.isEmpty else { return }
        for accessory in targets {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                session.removeAccessory(accessory) { error in
                    if let error {
                        dlog("ask", "removeAccessory failed: \(error.localizedDescription)")
                    } else {
                        dlog("ask", "removed authorized accessory \(accessory.displayName)")
                    }
                    continuation.resume()
                }
            }
        }
        refreshAccessories(from: session)
        #endif
    }

    #if canImport(AccessorySetupKit)
    @available(iOS 18.0, *)
    private func waitForActivation(timeout: TimeInterval) async -> Bool {
        if isActivated { return true }
        return await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            activationWaiters.append(continuation)
            DispatchQueue.main.asyncAfter(deadline: .now() + timeout) { [weak self] in
                guard let self, !self.isActivated else { return }
                let waiters = self.activationWaiters
                self.activationWaiters.removeAll()
                for w in waiters { w.resume(returning: false) }
            }
        }
    }

    @available(iOS 18.0, *)
    private func handle(event: ASAccessoryEvent) {
        guard let session = sessionStorage as? ASAccessorySession else { return }
        switch event.eventType {
        case .activated:
            activating = false
            isActivated = true
            refreshAccessories(from: session)
            let waiters = activationWaiters
            activationWaiters.removeAll()
            for w in waiters { w.resume(returning: true) }
            dlog("ask", "activated accessories=\(session.accessories.count) authorized=\(authorizedBluetoothIdentifier.map { String($0.uuidString.suffix(12)) } ?? "none")")

        case .invalidated:
            activating = false
            isActivated = false
            isPresentingPicker = false
            sessionStorage = nil
            let waiters = activationWaiters
            activationWaiters.removeAll()
            for w in waiters { w.resume(returning: false) }
            finishPicker(with: nil)
            dlog("ask", "session invalidated: \(event.error?.localizedDescription ?? "clean")")

        case .accessoryAdded, .accessoryChanged, .migrationComplete:
            refreshAccessories(from: session, preferred: event.accessory)
            if let id = event.accessory?.bluetoothIdentifier ?? authorizedBluetoothIdentifier {
                RingPreferences.preferredPeripheralID = id
                dlog("ask", "authorized ring name='\(event.accessory?.displayName ?? authorizedDisplayName ?? "Oura Ring")' id=\(id.uuidString.suffix(12))")
                onAccessoryAuthorized?(id)
                finishPicker(with: id)
            }

        case .accessoryRemoved:
            refreshAccessories(from: session)
            dlog("ask", "accessory removed; remaining=\(session.accessories.count)")

        case .pickerDidPresent:
            isPresentingPicker = true
            dlog("ask", "picker presented")

        case .pickerDidDismiss:
            isPresentingPicker = false
            refreshAccessories(from: session)
            dlog("ask", "picker dismissed authorized=\(hasAuthorizedAccessory)")
            finishPicker(with: authorizedBluetoothIdentifier)

        case .pickerSetupFailed:
            isPresentingPicker = false
            lastError = event.error?.localizedDescription ?? "Ring authorization failed."
            dlog("ask", "picker setup failed: \(lastError ?? "?")")
            finishPicker(with: nil)

        default:
            break
        }
    }

    @available(iOS 18.0, *)
    private func refreshAccessories(from session: ASAccessorySession, preferred: ASAccessory? = nil) {
        let candidates = ([preferred].compactMap { $0 } + session.accessories)
            .filter { $0.state == .authorized && $0.bluetoothIdentifier != nil }
        let chosen = candidates.first(where: { $0.descriptor.bluetoothServiceUUID == RingUUID.service })
            ?? candidates.first
        hasAuthorizedAccessory = chosen != nil
        authorizedBluetoothIdentifier = chosen?.bluetoothIdentifier
        authorizedDisplayName = chosen?.displayName
        if let id = chosen?.bluetoothIdentifier {
            RingPreferences.preferredPeripheralID = id
        }
    }

    private func finishPicker(with id: UUID?) {
        guard let waiter = pickerWaiter else { return }
        pickerWaiter = nil
        waiter.resume(returning: id)
    }

    /// Clean, crisp vector-rendered ring emblem for the iOS AccessorySetupKit sheet.
    private static func ringPickerImage() -> UIImage {
        let size = CGSize(width: 240, height: 240)
        let renderer = UIGraphicsImageRenderer(size: size)
        return renderer.image { ctx in
            let rect = CGRect(origin: .zero, size: size)
            let cg = ctx.cgContext
            cg.clear(rect)

            let center = CGPoint(x: size.width / 2, y: size.height / 2)
            let outerRadius: CGFloat = 86
            let ringWidth: CGFloat = 26

            // Outer metallic ring stroke
            cg.setStrokeColor(UIColor(red: 0.24, green: 0.25, blue: 0.27, alpha: 1.0).cgColor)
            cg.setLineWidth(ringWidth)
            cg.addArc(center: center, radius: outerRadius - ringWidth / 2, startAngle: 0, endAngle: .pi * 2, clockwise: false)
            cg.strokePath()

            // Subtle inner highlight
            cg.setStrokeColor(UIColor(white: 0.85, alpha: 0.65).cgColor)
            cg.setLineWidth(3)
            cg.addArc(center: center, radius: outerRadius - ringWidth + 2, startAngle: 0, endAngle: .pi * 2, clockwise: false)
            cg.strokePath()

            // Subtle outer bevel
            cg.setStrokeColor(UIColor(white: 0.55, alpha: 0.6).cgColor)
            cg.setLineWidth(2)
            cg.addArc(center: center, radius: outerRadius - 1, startAngle: 0, endAngle: .pi * 2, clockwise: false)
            cg.strokePath()
        }
    }
    #endif
}
