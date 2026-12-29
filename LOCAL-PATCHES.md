# Local patches on `michaelbship/open_health:release`

Tracks every topic branch merged into `release` relative to `upstream/main` (`Th0rgal/open_health`).
The measure of success is this list shrinking as upstream merges PRs.

| Branch | Scope | Status |
| :--- | :--- | :--- |
| `fix/ble-pairing-02b2-rssi` | iOS + Android BLE `0x02B2` company ID match, skip `connectable=false`, defer distant rings (`rssi < -68`) for 5s, log full `ble` discovery lines | waiting (ready to PR upstream) |
| `feat/android-inapp-pair` | Regenerate Kotlin UniFFI bindings (`RingSession.pair`/`factoryReset`) and wire in-app factory-reset pairing + 1-tap key copy into Android `SyncScreen` | waiting (ready to PR upstream) |
| `ci/android-apk` | GitHub Actions `android-apk.yml` for `lite` APK builds, unit tests, and env-var release signing / GitHub Releases | waiting (ready to PR upstream) |
| `ci/testflight-configurable` | Allow overriding `IOS_BUNDLE_ID` and `IOS_DEVELOPMENT_TEAM` in `testflight.yml` via repo variables | waiting (ready to PR upstream) |
| `fix/uniffi-kotlin-storage-message` | Rename `SyncError::Storage.message` → `detail` so regenerated Kotlin UniFFI bindings don't clash with `Throwable.message` | waiting (ready to PR upstream) |
| `fix/android-health-connect-permissions` | Declare Health Connect `<uses-permission>` entries in `AndroidManifest.xml`, launch `PermissionController` in `AppNav.kt`, and only cache export fingerprint after actual writes | waiting (ready to PR upstream) |
| `fix/ble-redact-auth-key-log` | Redact `0x24` `set_auth_key` frames from Android BLE send diagnostics | waiting (ready to PR upstream) |
| `feat/auto-enable-ring-sensors` | Enable default measurement features (`daytime_hr`, `exercise_hr`, `spo2`, `real_steps`, `cva_ppg`) when OFF during `pair()` and `sync()` | waiting (ready to PR upstream) |
| `feat/android-db-import-export` | Atomic `merge_database` FFI in `oura-core` + Android `SyncScreen` SAF export/import-merge UI with DB lock | waiting (ready to PR upstream) |
| `feat/force-sleep-check-sync` | Additive `RingSession::sync_with_sleep_check(force)` FFI so foreground morning syncs can finalize sleep without risking background sleep splits | waiting (ready to PR upstream) |
| `feat/android-reliable-background-sync` | Android 3h `UPDATE` schedule, 6-min passive `autoConnect` with post-connect wake lock, `CONNECTION_PRIORITY_HIGH`, background Health Connect export, 36h stale-sync alert, bond/key-missing monitor, and sync scorecard telemetry | waiting (ready to PR upstream) |
| `feat/ios-background-sync-ask` | iOS `AfterFirstUnlock` Keychain migration, background/locked sync support, singleton `CBCentralManager` state restoration + `retrievePeripherals` + `BGAppRefreshTask`, `AccessorySetupKit` (iOS 26+ relaunch), background Apple Health export, 36h stale alert, and scorecard telemetry | waiting (ready to PR upstream) |
| `feat/android-companion-device-sync` | Gate `setForeground` on CDM/foreground eligibility, log WorkManager `stopReason` and `connectGatt_null` separately, and add Android `CompanionDeviceManager` + `RingCompanionDeviceService` presence wake with 45m cooldown deferred follow-up | waiting (ready to PR upstream) |
| `LOCAL-PATCHES.md` | This release-line ledger | deliberately local |
