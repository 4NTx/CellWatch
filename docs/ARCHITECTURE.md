# CellWatch Architecture

CellWatch is a native Kotlin Android application (`minSdk 29`, `targetSdk 35`) using XML + ViewBinding, Material 3 OLED dark theming, and Kotlin Coroutines. It avoids heavy frameworks (no Compose, OkHttp/Retrofit, Room/SQLite, or Hilt/Dagger) and has no root or Shizuku dependencies.

## Package Layout

Base package: `com.signalguard.s24` (kept fixed for in-place upgrades over earlier installs).

```text
com.signalguard.s24
├── SignalGuardApp.kt           # Application entry point initializing AppContainer
├── di/
│   └── AppContainer.kt         # Manual constructor dependency injection
├── domain/
│   ├── model/Models.kt         # Immutable state, config, probe, telemetry, and radio models
│   ├── radio/
│   │   ├── BandDecoder.kt      # Pure Kotlin 3GPP LTE/NR EARFCN & NR-ARFCN decoder
│   │   ├── NetworkContracts.kt # ProbeProvider and TelemetryProvider interfaces
│   │   ├── PciHealthTracker.kt # Thread-safe 32-entry LRU per-cell health tracker
│   │   └── RadioExecutor.kt    # Radio action execution interface
│   └── watchdog/
│       ├── WatchdogPolicy.kt   # Pure functions: preconditions, intervals, strikes, backoff
│       └── WatchdogEngine.kt   # Coroutine state machine and escalation ladder
├── data/
│   ├── ConfigStore.kt          # SharedPreferences-backed WatchdogConfig + StateFlow
│   ├── CrashRecoveryStore.kt   # Synchronous commit() store for in-flight radio rollback
│   └── EventLogger.kt          # 500-entry ring buffer + 256 KB x 2 NDJSON rotation
├── platform/
│   ├── accessibility/
│   │   └── QuickSettingsAccessibilityService.kt  # Multi-OEM/locale QS tile automation
│   ├── daemon/
│   │   ├── DaemonBinderProvider.kt               # Binder handoff ContentProvider (UID-checked)
│   │   ├── DaemonMain.kt                         # app_process entry point from read-only APK
│   │   └── RadioControlImpl.kt                   # AIDL implementation for shell-level actions
│   ├── probe/
│   │   ├── CellularProbe.kt                      # Hostname DNS vs direct IP probe classifier
│   │   └── DeviceTelemetry.kt                    # Call, Wi-Fi, VPN, PDN IP, and cell snapshots
│   ├── radio/
│   │   └── RadioBackendManager.kt                # 3-tier execution router + hidden menu launcher
│   ├── service/
│   │   ├── WatchdogService.kt                    # Foreground specialUse service
│   │   └── BootReceiver.kt                       # BOOT_COMPLETED and MY_PACKAGE_REPLACED handler
│   ├── tile/
│   │   └── QuickResetTileService.kt              # Quick Settings manual reset tile
│   └── updater/
│       └── AppUpdateManager.kt                   # HTTPS GitHub Releases + local APK installer
└── ui/
    ├── MainUiState.kt          # Screen state snapshot
    ├── MainViewModel.kt        # State aggregation and actions
    ├── MainActivity.kt         # Three-tab XML/ViewBinding UI (Home, Setup, Advanced)
    └── LogAdapter.kt           # RecyclerView adapter for structured event logs
```

AIDL contract: `app/src/main/aidl/com/signalguard/s24/daemon/IRadioControlService.aidl`.

## Dependency Rule

Dependencies flow inward toward `domain/`:

```text
  ui  ──────────────┐
                    ▼
  platform ───►  domain  ◄───  data
                    ▲
  di / AppContainer ┘  (wires concrete implementations at startup)
```

- `domain/watchdog/WatchdogPolicy.kt`, `domain/radio/BandDecoder.kt`, and `domain/radio/PciHealthTracker.kt` have zero Android framework dependencies and run directly in pure JVM unit tests.
- `domain/watchdog/WatchdogEngine.kt` depends only on abstractions (`ProbeProvider`, `TelemetryProvider`, `RadioExecutor`, `Clock`, `Delayer`) and stores.
- `platform/` implements hardware, OS, IPC, and network integrations.
- `di/AppContainer.kt` constructs singletons once per process without reflection or code generation.

## Three-Tier Radio Execution

`RadioBackendManager` resolves the active backend according to `BackendMode`:

| Priority (`AUTO`) | Backend | Private DNS (L0.5) | Mobile Data (L1) | Network Mode (L2/L2.5) | Airplane Cycle (L3) | Screen Off |
| :---: | --- | :---: | :---: | :---: | :---: | :---: |
| 1 | `SELF_DAEMON` | Yes | Yes | Yes | Yes | Yes |
| 2 | `ACCESSIBILITY` | No | Yes | No | Yes | No (waits for unlock) |
| 3 | `ASSISTANT_ONLY` | No | No | No | No | No |

- `SELF_DAEMON` runs via `app_process` directly from the read-only installed APK path, complying with Android 14/15/16 W^X restrictions. It delivers its Binder through `DaemonBinderProvider` (`com.signalguard.s24.daemon`), which enforces caller UID validation in code.
- Legacy `ROOT_SU` and `SHIZUKU` values persisted by older versions are automatically migrated to `BackendMode.AUTO` inside `ConfigStore`.
- `QuickSettingsAccessibilityService` matches Quick Settings tiles across Samsung One UI and Pixel/AOSP layouts in EN, PT, ES, DE, and FR.

## Fixed Technical Identifiers

To keep in-place upgrades working over earlier releases:

- `applicationId` / `namespace`: `com.signalguard.s24`
- `DaemonBinderProvider` authority: `com.signalguard.s24.daemon`
- `FileProvider` authority: `com.signalguard.s24.fileprovider`
- `SharedPreferences`: `signalguard_config`, `signalguard_crash_recovery`

## Resource Caps

- **EventLogger:** 500 entries maximum in the in-memory ring buffer; NDJSON persistence rotates between two files of 256 KB each (512 KB total disk cap).
- **PciHealthTracker:** 32 entries maximum with least-recently-used eviction by `lastSeenMs`.
- **AppUpdateManager:** Clears stale APK files from `cacheDir/updates/` before saving a new download or staged local APK.

## Crash Recovery

Before any disruptive radio operation (mobile data toggle, 3G fallback test, or airplane mode cycle), the engine persists the pending restore action and original network mode/subscription ID in `CrashRecoveryStore` using synchronous `SharedPreferences.Editor.commit()`.

If the process is killed mid-cycle, `WatchdogService` reads the pending state on restart and invokes the matching rollback (`ensureDataEnabled`, `ensureAirplaneDisabled`, or restoring the previous network mode) before resuming normal monitoring.
