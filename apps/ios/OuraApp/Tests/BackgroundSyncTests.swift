import Security
import XCTest
@testable import OuraApp

final class BackgroundSyncTests: XCTestCase {
    // MARK: - Pending Connect Cooldown & Arming Policy

    func testDoesNotReArmImmediatelyAfterSuccessfulSync() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        // 1 second after a completed sync: must NOT re-arm (avoids reconnect loops).
        XCTAssertFalse(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: now.addingTimeInterval(-1),
                hasIncompleteSync: false,
                hasKey: true,
                hasPreferredPeripheral: true
            )
        )
        // 1h 59m after a completed sync: still inside the 2h cooldown.
        XCTAssertFalse(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: now.addingTimeInterval(-(2 * 3600 - 60)),
                hasIncompleteSync: false,
                hasKey: true,
                hasPreferredPeripheral: true
            )
        )
    }

    func testArmsWhenStaleOrIncompleteAndConfigured() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        // Exactly at 2h cooldown boundary: arms.
        XCTAssertTrue(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: now.addingTimeInterval(-2 * 3600),
                hasIncompleteSync: false,
                hasKey: true,
                hasPreferredPeripheral: true
            )
        )
        // Never synced yet (nil timestamp) with key + preferred peripheral: arms.
        XCTAssertTrue(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: nil,
                hasIncompleteSync: false,
                hasKey: true,
                hasPreferredPeripheral: true
            )
        )
        // Incomplete sync overrides cooldown so an interrupted drain resumes eagerly.
        XCTAssertTrue(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: now.addingTimeInterval(-30),
                hasIncompleteSync: true,
                hasKey: true,
                hasPreferredPeripheral: true
            )
        )
    }

    func testNeverArmsWithoutKeyOrPreferredPeripheral() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        XCTAssertFalse(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: nil,
                hasIncompleteSync: true,
                hasKey: false,
                hasPreferredPeripheral: true
            )
        )
        XCTAssertFalse(
            BackgroundSyncPolicy.shouldArmPendingConnect(
                now: now,
                lastSuccessfulSyncAt: nil,
                hasIncompleteSync: true,
                hasKey: true,
                hasPreferredPeripheral: false
            )
        )
    }

    func testNextBGAppRefreshDateDefaultsToThreeHours() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let next = BackgroundSyncPolicy.nextBGAppRefreshDate(from: now)
        XCTAssertEqual(next.timeIntervalSince(now), 3 * 3600, accuracy: 0.001)
        XCTAssertEqual(BackgroundSyncPolicy.bgTaskIdentifier, "md.thomas.openoura.bg-sync")
    }

    // MARK: - Scorecard Formatting & Persistence

    func testScorecardFormattingIncludesAllRequiredFields() {
        let entry = SyncScorecard(
            timestamp: Date(timeIntervalSince1970: 1_800_000_000),
            trigger: "restored",
            waitMs: 412,
            drainMs: 3250,
            events: 128,
            inserted: 96,
            dataAgeHours: 1.25,
            health: "ok",
            outcome: "ok"
        )
        XCTAssertEqual(
            entry.formattedBody,
            "trigger=restored wait_ms=412 drain_ms=3250 events=128 inserted=96 data_age_h=1.2 health=ok outcome=ok"
        )
        XCTAssertTrue(entry.formattedRecord.contains("[scorecard] " + entry.formattedBody))

        let missingAge = SyncScorecard(
            timestamp: Date(timeIntervalSince1970: 1_800_000_000),
            trigger: "bg_refresh",
            waitMs: 18000,
            drainMs: 0,
            events: 0,
            inserted: 0,
            dataAgeHours: nil,
            health: "na",
            outcome: "not_found"
        )
        XCTAssertEqual(
            missingAge.formattedBody,
            "trigger=bg_refresh wait_ms=18000 drain_ms=0 events=0 inserted=0 data_age_h=na health=na outcome=not_found"
        )
    }

    func testScorecardStorePersistsAcrossInstancesAndRespectsCap() {
        let suiteName = "md.thomas.openoura.tests.scorecard.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let key = "test.scorecards"
        let writer = SyncScorecardStore(defaults: defaults, key: key, cap: 3, emitToLog: false)
        for idx in 1...5 {
            writer.record(
                SyncScorecard(
                    timestamp: Date(timeIntervalSince1970: Double(1_800_000_000 + idx)),
                    trigger: "background",
                    waitMs: idx * 100,
                    drainMs: idx * 500,
                    events: idx * 10,
                    inserted: idx * 5,
                    dataAgeHours: Double(idx),
                    health: "ok",
                    outcome: "ok"
                )
            )
        }

        // Reload from a fresh store instance backed by the same UserDefaults to prove persistence.
        let reader = SyncScorecardStore(defaults: defaults, key: key, cap: 3, emitToLog: false)
        let persisted = reader.recent()
        XCTAssertEqual(persisted.count, 3)
        XCTAssertEqual(persisted.map(\.events), [30, 40, 50])
        let dump = reader.formattedDump() ?? ""
        XCTAssertTrue(dump.contains("events=50"))
        XCTAssertFalse(dump.contains("events=10"))
    }

    // MARK: - 36-Hour Stale-Sync Notification Scheduling

    func testStaleSyncTriggerIntervalCalculation() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        // Immediately after sync: full 36 hours (129,600s).
        XCTAssertEqual(
            StaleSyncNotifier.triggerInterval(from: now, now: now),
            36 * 3600,
            accuracy: 0.001
        )
        // 10 hours after sync: 26 hours remaining.
        XCTAssertEqual(
            StaleSyncNotifier.triggerInterval(from: now.addingTimeInterval(-10 * 3600), now: now),
            26 * 3600,
            accuracy: 0.001
        )
        // Already past 36 hours: clamps cleanly to minimum trigger interval (60s) so UNTimeIntervalNotificationTrigger never crashes.
        XCTAssertEqual(
            StaleSyncNotifier.triggerInterval(from: now.addingTimeInterval(-40 * 3600), now: now),
            StaleSyncNotifier.minimumTriggerInterval,
            accuracy: 0.001
        )
    }

    // MARK: - Keychain Accessibility & Background Source Classification

    func testKeychainSaveQueryUsesAfterFirstUnlockThisDeviceOnly() {
        let hex = "0123456789abcdef0123456789abcdef"
        let query = Keychain.saveQuery(for: hex)
        XCTAssertEqual(query[kSecClass as String] as? String, kSecClassGenericPassword as String)
        XCTAssertEqual(query[kSecAttrAccount as String] as? String, Keychain.account)
        XCTAssertEqual(query[kSecValueData as String] as? Data, Data(hex.utf8))
        XCTAssertEqual(
            query[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )
    }

    @MainActor
    func testBackgroundSourceClassification() {
        XCTAssertTrue(RingSync.isBackgroundSource("background"))
        XCTAssertTrue(RingSync.isBackgroundSource("restored"))
        XCTAssertTrue(RingSync.isBackgroundSource("bg_refresh"))
        XCTAssertFalse(RingSync.isBackgroundSource("manual"))
        XCTAssertFalse(RingSync.isBackgroundSource("automatic"))
        XCTAssertFalse(RingSync.isBackgroundSource("resume"))
    }
}
