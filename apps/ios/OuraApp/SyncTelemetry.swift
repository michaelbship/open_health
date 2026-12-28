import Foundation
import UserNotifications

/// Shared UserDefaults keys for ring sync identity and state.
/// Keys match prior releases so existing installs preserve state seamlessly.
enum RingPreferences {
    static let preferredPeripheralKey = "ring.peripheral-uuid"
    static let lastSuccessfulSyncKey = "ring.last-successful-sync-at"
    static let syncIncompleteKey = "ring.sync-incomplete"
    static let serialKey = "ring.serial"
    static let keychainMigratedKey = "ring.keychain-after-first-unlock-migrated-v1"

    static var preferredPeripheralID: UUID? {
        get {
            UserDefaults.standard.string(forKey: preferredPeripheralKey)
                .flatMap(UUID.init(uuidString:))
        }
        set {
            if let id = newValue {
                UserDefaults.standard.set(id.uuidString, forKey: preferredPeripheralKey)
            } else {
                UserDefaults.standard.removeObject(forKey: preferredPeripheralKey)
            }
        }
    }

    static var lastSuccessfulSyncAt: Date? {
        get {
            let ts = UserDefaults.standard.double(forKey: lastSuccessfulSyncKey)
            return ts > 0 ? Date(timeIntervalSince1970: ts) : nil
        }
        set {
            if let date = newValue {
                UserDefaults.standard.set(date.timeIntervalSince1970, forKey: lastSuccessfulSyncKey)
            } else {
                UserDefaults.standard.removeObject(forKey: lastSuccessfulSyncKey)
            }
        }
    }

    static var hasIncompleteSync: Bool {
        get { UserDefaults.standard.bool(forKey: syncIncompleteKey) }
        set {
            if newValue {
                UserDefaults.standard.set(true, forKey: syncIncompleteKey)
            } else {
                UserDefaults.standard.removeObject(forKey: syncIncompleteKey)
            }
        }
    }
}

/// Pure scheduling and cooldown rules for background BLE wakeups.
enum BackgroundSyncPolicy {
    static let bgTaskIdentifier = "md.thomas.openoura.bg-sync"
    /// Target cadence for BGAppRefreshTask arming (~3 hours).
    static let bgRefreshInterval: TimeInterval = 3 * 3600
    /// Minimum time after a completed sync before re-arming a passive pending
    /// `central.connect(peripheral)` on background entry, avoiding reconnect loops
    /// that would drain ring battery.
    static let pendingConnectCooldown: TimeInterval = 2 * 3600
    /// Local notification threshold if no sync succeeds for 36 hours.
    static let staleSyncAlertInterval: TimeInterval = 36 * 3600

    static func shouldArmPendingConnect(
        now: Date = Date(),
        lastSuccessfulSyncAt: Date?,
        hasIncompleteSync: Bool,
        hasKey: Bool,
        hasPreferredPeripheral: Bool,
        cooldown: TimeInterval = pendingConnectCooldown
    ) -> Bool {
        guard hasKey, hasPreferredPeripheral else { return false }
        if hasIncompleteSync { return true }
        guard let last = lastSuccessfulSyncAt else { return true }
        return now.timeIntervalSince(last) >= cooldown
    }

    static func nextBGAppRefreshDate(
        from now: Date = Date(),
        interval: TimeInterval = bgRefreshInterval
    ) -> Date {
        now.addingTimeInterval(max(60, interval))
    }
}

/// Compact structured telemetry for each sync attempt/run.
struct SyncScorecard: Codable, Equatable, Sendable {
    let timestamp: Date
    let trigger: String
    let waitMs: Int
    let drainMs: Int
    let events: Int
    let inserted: Int
    let dataAgeHours: Double?
    let health: String
    let outcome: String

    private static let isoFormatter: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()

    /// Body logged under the `[scorecard]` tag in `RingDiag`.
    var formattedBody: String {
        let age = dataAgeHours.map { String(format: "%.1f", max(0, $0)) } ?? "na"
        return "trigger=\(trigger) wait_ms=\(max(0, waitMs)) drain_ms=\(max(0, drainMs)) events=\(max(0, events)) inserted=\(max(0, inserted)) data_age_h=\(age) health=\(health) outcome=\(outcome)"
    }

    /// Full standalone line used in persistent diagnostics dumps across app restarts.
    var formattedRecord: String {
        "\(Self.isoFormatter.string(from: timestamp)) [scorecard] \(formattedBody)"
    }
}

/// Bounded persistent store of recent sync scorecards so background wake outcomes
/// survive app termination and appear in diagnostics dumps.
final class SyncScorecardStore: @unchecked Sendable {
    static let shared = SyncScorecardStore()
    static let defaultKey = "ring.sync-scorecards.v1"
    static let defaultCap = 50

    private let defaults: UserDefaults
    private let key: String
    private let cap: Int
    private let lock = NSLock()
    private let emitToLog: Bool

    init(
        defaults: UserDefaults = .standard,
        key: String = SyncScorecardStore.defaultKey,
        cap: Int = SyncScorecardStore.defaultCap,
        emitToLog: Bool = true
    ) {
        self.defaults = defaults
        self.key = key
        self.cap = max(1, cap)
        self.emitToLog = emitToLog
    }

    func record(_ entry: SyncScorecard) {
        if emitToLog {
            dlog("scorecard", entry.formattedBody)
        }
        lock.lock()
        defer { lock.unlock() }
        var entries = loadUnlocked()
        entries.append(entry)
        if entries.count > cap {
            entries.removeFirst(entries.count - cap)
        }
        saveUnlocked(entries)
    }

    func recent() -> [SyncScorecard] {
        lock.lock()
        defer { lock.unlock() }
        return loadUnlocked()
    }

    func clear() {
        lock.lock()
        defer { lock.unlock() }
        defaults.removeObject(forKey: key)
    }

    func formattedDump() -> String? {
        let entries = recent()
        guard !entries.isEmpty else { return nil }
        return entries.map(\.formattedRecord).joined(separator: "\n")
    }

    private func loadUnlocked() -> [SyncScorecard] {
        guard let data = defaults.data(forKey: key),
              let decoded = try? JSONDecoder().decode([SyncScorecard].self, from: data) else {
            return []
        }
        return decoded
    }

    private func saveUnlocked(_ entries: [SyncScorecard]) {
        guard let data = try? JSONEncoder().encode(entries) else { return }
        defaults.set(data, forKey: key)
    }
}

/// Schedules a single local notification 36 hours after each successful sync.
/// Zero background execution is required to alert the wearer if syncs stall.
final class StaleSyncNotifier: @unchecked Sendable {
    static let shared = StaleSyncNotifier()
    static let notificationIdentifier = "md.thomas.openoura.stale-sync"
    static let staleThreshold: TimeInterval = BackgroundSyncPolicy.staleSyncAlertInterval
    static let minimumTriggerInterval: TimeInterval = 60

    private init() {}

    /// Pure calculation helper for when the 36-hour stale reminder should fire.
    static func triggerInterval(
        from lastSyncAt: Date,
        now: Date = Date(),
        threshold: TimeInterval = staleThreshold
    ) -> TimeInterval {
        let fireDate = lastSyncAt.addingTimeInterval(threshold)
        return max(minimumTriggerInterval, fireDate.timeIntervalSince(now))
    }

    /// Politely ask for notification permission only when undetermined.
    /// Never prompts repeatedly if the user already declined.
    func requestAuthorizationIfNeeded() {
        guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else { return }
        let center = UNUserNotificationCenter.current()
        center.getNotificationSettings { settings in
            guard settings.authorizationStatus == .notDetermined else { return }
            center.requestAuthorization(options: [.alert, .sound]) { granted, error in
                if let error {
                    dlog("notify", "authorization request failed: \(error.localizedDescription)")
                } else {
                    dlog("notify", "stale-sync notification permission granted=\(granted)")
                    if granted, let last = RingPreferences.lastSuccessfulSyncAt {
                        self.reschedule(after: last)
                    }
                }
            }
        }
    }

    /// Reset the 36-hour stale-sync reminder after a completed sync.
    func reschedule(after syncDate: Date = Date()) {
        guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else { return }
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [Self.notificationIdentifier])
        center.getNotificationSettings { settings in
            let allowed: Bool
            switch settings.authorizationStatus {
            case .authorized, .provisional, .ephemeral:
                allowed = true
            default:
                allowed = false
            }
            guard allowed else { return }

            let interval = Self.triggerInterval(from: syncDate)
            let content = UNMutableNotificationContent()
            content.title = "Open Oura hasn’t synced in 36 hours"
            content.body = "Open the app or place your ring near this iPhone to keep your data up to date."
            content.sound = .default

            let trigger = UNTimeIntervalNotificationTrigger(timeInterval: interval, repeats: false)
            let request = UNNotificationRequest(
                identifier: Self.notificationIdentifier,
                content: content,
                trigger: trigger
            )
            center.add(request) { error in
                if let error {
                    dlog("notify", "failed to schedule stale-sync reminder: \(error.localizedDescription)")
                } else {
                    dlog("notify", "scheduled stale-sync reminder in \(String(format: "%.1f", interval / 3600))h")
                }
            }
        }
    }

    func cancel() {
        guard ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] == nil else { return }
        UNUserNotificationCenter.current()
            .removePendingNotificationRequests(withIdentifiers: [Self.notificationIdentifier])
    }
}
