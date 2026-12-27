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
| `LOCAL-PATCHES.md` | This release-line ledger | deliberately local |
