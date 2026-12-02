# Better MyHyundai — EU CCS2/GSPA Client for Hyundai Tucson NX4

[![Android CI & Release](https://github.com/caniculabv/better-myhyundai-eu/actions/workflows/android-ci.yml/badge.svg)](https://github.com/caniculabv/better-myhyundai-eu/actions/workflows/android-ci.yml)

A native Android client for European **Hyundai Tucson NX4 (2024–2026 ccNC & MHEV)** vehicles communicating **directly with Hyundai EU CCS2 & GSPA endpoints** — with zero intermediary server and strict **12V auxiliary battery protection** (`non-waking` cached reads by default + a `15/day` live modem wake-up quota guard).

---

## Screenshots

| OLED Dashboard | Smart Parking & Walk-Back Compass | Settings, Driver Profiles & ccNC OTA |
| :---: | :---: | :---: |
| ![OLED Dashboard](docs/screenshots/dashboard.png) | ![Smart Parking Assistant](docs/screenshots/parking_and_trips.png) | ![Settings](docs/screenshots/settings.png) |

---

## Features

### OLED Dashboard & Adaptive Icon
- **Material 3 Dark-Slate/Navy Spotlight UI** calibrated for single-screen `412×891 dp` viewports (Samsung Galaxy S25 Edge) with full Light & Dark mode support.
- **Facelifted Ecotronic Gray Tucson NX4** studio hero graphic with dynamic animated window & hazard-light overlays (`TucsonHeroOverlayView`).
- **Parametric Jewel LED Adaptive Icon** with One UI monochrome theming support.

### Remote Controls
- **Biometric-Protected Commands (`BiometricPrompt`)**: Door Unlock and Remote Window Venting require biometric/device credential confirmation; Door Lock, Window Closing, Hazard Lights, and Horn & Lights execute with encrypted 4-digit PIN -> `controlToken` authorization (`PUT /api/v1/user/pin`).
- **Remote Window Vent & Close**: Direct EU CCS2 actuation (`POST /api/v2/spa/vehicles/{id}/ccs2/control/window`) with immediate entitlement/unsupported-trim error handling.

### Smart Parking & Diagnostic Alerts
- **Smart Parking Assistant**: Automatic reverse-geocoded street address (`Geocoder`), automatic *"Parked since..."* timer, configurable **Parking Meter Expiry Alarm** (`1h`, `2h`, custom), and **Live Walk-Back Compass** with distance counter.
- **Vehicle Health & Diagnostic Center**: Parses cached cluster warnings (engine/powertrain, ABS/ESC, low washer fluid, 4-corner TPMS tire pressures, 12V battery, maintenance countdown) with zero car wake-up.

### ccNC Telemetry & Monitoring
- **Daily & Monthly Trip History**: Cached driving statistics (`/ccs2/drivinghistory` / `/tripinfo`) with distance, duration, average/top speed, and month-by-month navigation.
- **ccNC Firmware & OTA Update Tracker**: Non-waking `GET /gspa/v1/device-info/vehicles/{id}/software-version` polling with heads-up notifications when an OTA update is ready or installed.
- **Valet Mode & Driver Profile Monitor**: Active profile badge (`Driver 1`, `Driver 2`, `Guest`, `Valet Mode`) with custom local names & circular avatar photos, plus configurable **Geofence Radius** and **Max Speed** alerts.
- **Open-Meteo Parked Weather** & **Redacted Diagnostics Export** (strips tokens, PINs, VINs, emails, UUIDs, and GPS).

### Android OS Integrations
- **Bluetooth Walk-Away Auto-Lock**: Listens for paired car `ACL_DISCONNECTED` and locks doors after a configurable delay (`15s` / `30s` / `60s`) if still unlocked.
- **4×2 Status Widget** & **4×1 Slim Control Widget**.
- **Quick Settings Tiles** (Lock, Unlock, Flash Hazards) & **Long-Press Launcher Shortcuts**.
- **Share-to-Tucson ccNC Navigation**: Share `geo:` links, Google Maps, or Waze pins directly to your Tucson's head unit (`sendpoi`).
- **Samsung Modes & Routines**: Local broadcast actions (`ACTION_SYNC_CACHE`, `ACTION_LOCK_CAR`).

---

## Architecture

- **`DirectEuApiClient`**: Direct Hyundai EU SPA / CCS2 / GSPA / CCI REST client with `StampGenerator`, `TokenAuthenticator` (mutex-guarded `refresh_token` rotation), and `RedactingLoggingInterceptor`.
- **`CommandStateMachine`**: Single-flight asynchronous command orchestrator with biometric/PIN gating, 3s notification record polling, and cached-state fallback verification.
- **`RateLimitGuard`**: Enforces daily wake-up quotas (`15/day`) and cooldowns to protect the 12V battery.
- **`SnapshotCache`**: Local JSON persistence for instant cold-start rendering without waking the vehicle.
- **`BatteryWatchdogWorker`**: Periodic 2-hour cache-only `WorkManager` watchdog for night-time unlocked door alerts, 12V battery drops (`< 70%`), ccNC OTA updates, and Valet/Guest boundary alerts.

---

## Local Build & Authentication

1. Open `android-app/` in Android Studio or build via CLI with JDK 17:
   ```bash
   cd android-app
   ./gradlew assembleDebug
   ```
2. Sign in inside **Settings → Advanced** using your Hyundai EU account (RSA sign-in, Browser OAuth fallback, or `refresh_token` import) and save your 4-digit Bluelink PIN.

---

## CI/CD Release Signing Secrets

To enable signed `assembleRelease` builds on `v*` tag pushes in `.github/workflows/android-ci.yml`, configure these four GitHub Actions secrets:

| Secret | Description |
| :--- | :--- |
| `RELEASE_KEYSTORE_BASE64` | Base64-encoded `.jks` release keystore (`base64 -i release-keystore.jks \| tr -d '\n'`) |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Key alias inside the keystore |
| `KEY_PASSWORD` | Key password |
