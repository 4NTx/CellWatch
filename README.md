# CellWatch

CellWatch is a lightweight Android utility that monitors cellular data health in the background and recovers stalled connections automatically. It targets the common failure mode where signal bars still show LTE or 5G, yet traffic stops flowing due to a dead tower handover, a stuck PDN session, or a broken carrier DNS resolver.

Built with Kotlin, Android Views (XML + ViewBinding), Material 3 dark theme, and Coroutines. No Jetpack Compose, OkHttp/Retrofit, Room/SQLite, Hilt/Dagger, root, or Shizuku.

## How recovery works

Before taking any action, CellWatch checks safety preconditions: it skips checks when Wi-Fi is validated, airplane mode is on, mobile data is disabled, a voice/VoIP call is active, or (optionally) a VPN is connected. It also pauses probing while driving (Android Auto or rapid PCI handovers require 4 confirmations spaced 8s apart instead of 2 spaced 5s apart).

| Step | Action | Trigger / Behavior | Backend |
| --- | --- | --- | --- |
| L0.5 | Private DNS fallback | Runs when DNS fails while a direct IP probe (`1.1.1.1`) succeeds. Applies `1dot1dot1dot1.cloudflare-dns.com` or `dns.google`. | ADB Daemon (or manual setup) |
| L1 | Mobile data cycle | Turns mobile data off and back on, then logs whether the PDN IP address or serving PCI changed. | Accessibility or ADB Daemon |
| L2 | Network mode switch | Re-negotiates radio registration using the configured target (default: `LTE Only (4G)`; options: `5G + LTE`, `5G / 4G / 3G Auto`). | ADB Daemon |
| L2.5 | Optional 3G test | Disabled by default. Tests 3G for 15 seconds and rolls back automatically if connectivity does not recover. | ADB Daemon |
| L3 | Airplane mode cycle | Cycles airplane mode with synchronous crash-recovery state persisted before changing radio settings. | Accessibility or ADB Daemon |
| Backoff | Exponential cooldown | Doubles cooldown after each failed full escalation (`baseCooldown * 2^(n-1)`) and enters safe pause at the configured failure limit. | All |

## Operating modes

CellWatch runs in three tiers (in `AUTO` mode it selects the highest available tier):

- **Accessibility Service (standalone, no PC):** Toggles Mobile Data and Airplane Mode through Quick Settings tiles. Persists across reboots and works without root or a computer. Requires an unlocked screen when toggling tiles; if locked, recovery waits and resumes on `ACTION_USER_PRESENT`.
- **ADB Daemon (optional, no root, no companion apps):** Launched once per reboot via USB or wireless debugging (`app_process` reading directly from the installed APK). Enables screen-off recovery, Private DNS writes, network mode switching (L2/L2.5), and OEM hidden radio menus.
- **Manual:** Monitoring and alerts only, until Accessibility is enabled or the ADB Daemon is started.

Quick Settings tile labels are matched across Samsung One UI, Xiaomi HyperOS/MIUI, and Pixel/AOSP builds in English, Portuguese, Spanish, German, and French.

## Installation and permissions

Download the latest release APK from [GitHub Releases](https://github.com/4NTx/CellWatch/releases/latest) and install it on your device.

In the app's **Setup** tab, grant the five core permissions:

1. **Accessibility Service** -- Automates Mobile Data and Airplane Mode toggles in Quick Settings. On Android 13+, sideloaded apps may need *App info > More (three dots) > Allow restricted settings* first (or `.\scripts\adb_tools.ps1 -Action AllowRestricted`).
2. **Unrestricted Battery** -- Prevents Android and OEM task killers from stopping the foreground service. On Samsung One UI and similar aggressive OEMs, also lock the app in Recents or add it to *Never sleeping apps*.
3. **Notifications** -- Shows the ongoing monitoring status and recovery alerts on Android 13+.
4. **Phone State** -- Reads active carrier/network type and prevents interrupting active voice calls.
5. **Precise Location** -- Required by Android to read serving cell tower telemetry (LTE/NR band, PCI, RSRP, SINR).

Additional setup tips:

- **Permanent Private DNS:** Even without the ADB Daemon, setting Private DNS in Android network settings to `1dot1dot1dot1.cloudflare-dns.com` (Cloudflare) or `dns.google` (Google) resolves most carrier DNS stalls without restarting the modem.
- **Xiaomi / Redmi / POCO (HyperOS & MIUI):** On Xiaomi-family devices, a dedicated card appears in **Setup** with direct shortcuts to **Autostart**, **Battery Saver** (set to *No restrictions*), and **Other Permissions**. Also lock CellWatch in Recents so HyperOS does not revoke Accessibility. If using the optional ADB Daemon, enable **USB debugging (Security settings)** in Developer Options.
- **Optional ADB Daemon:** Enable Developer Options and USB or wireless debugging, then run `.\scripts\adb_tools.ps1 -Action StartDaemon` (or copy the shell command from the **Setup** tab).
- **In-app updates:** Supports checking `4NTx/CellWatch` releases over HTTPS and installing local APKs in place (requires *Install unknown apps* permission).

## Building from source

Requirements: JDK 17 or 21, Android SDK with platform `android-35` and build-tools `34.0.0`.

```bash
# Run unit tests and build a release APK
./gradlew testDebugUnitTest assembleRelease --no-daemon
```

Release signing reads `signing/keystore.properties` and a local keystore (`signing/*.jks`), both excluded by `.gitignore`. On Windows PowerShell 5.1, use the helper script:

```powershell
.\scripts\build_release.ps1
```

This runs unit tests, builds debug and release APKs into `releases\v<version>\`, verifies signatures with `apksigner` and package metadata with `aapt2`, and writes `SHA256SUMS.txt` and `RELEASE_NOTES.md`.

ADB helper CLI (Windows PowerShell 5.1):

```powershell
.\scripts\adb_tools.ps1 -Action Status
.\scripts\adb_tools.ps1 -Action Install
.\scripts\adb_tools.ps1 -Action AllowRestricted
.\scripts\adb_tools.ps1 -Action StartDaemon
.\scripts\adb_tools.ps1 -Action ApplyCloudflareDns
.\scripts\adb_tools.ps1 -Action RestoreAutoDns
```

## Architecture

CellWatch separates pure domain logic (`domain/`), persistence (`data/`), Android/OEM integrations (`platform/`), wiring (`di/`), and Views (`ui/`). See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the layer diagram, dependency rules, memory/disk caps, and crash-recovery design.

## Limitations

- Cannot create bandwidth or fix packet loss on a physically saturated cell tower.
- Band locking and hidden radio engineering menus depend on the device OEM and firmware.
- Accessibility mode requires the screen to be unlocked to open Quick Settings and tap tiles; use the optional ADB Daemon for screen-off execution and network mode changes.
- The ADB Daemon does not survive a reboot and must be restarted over USB or wireless debugging if you rely on it.

## Compatibility

- Android 10 through 16+ (`minSdk 29`, `targetSdk 35`).
- Samsung One UI, Xiaomi / Redmi / POCO (HyperOS & MIUI), Pixel/AOSP, and generic Android builds.
- Carrier-agnostic, with EARFCN/NR-ARFCN decoding for global 3GPP LTE and 5G NR bands.
- Previously shipped under package ID `com.signalguard.s24`. That technical ID (along with provider authorities and `SharedPreferences` names) is kept unchanged so existing installs upgrade in place without losing configuration or logs.

## License

MIT. See [LICENSE](LICENSE).
