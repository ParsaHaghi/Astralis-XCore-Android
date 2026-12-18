# Astralis XCore — Android

Ultra-low-power native Kotlin V2Ray/Xray client for **Android 10+ (API 29+)** built around **`Xray-core v26`** (`AndroidLibXrayLite v26.12.11`) and **`hev-socks5-tunnel 2.21.0`**, focused on **`XHTTP`** and **`WebSocket (WS)`** across `VLESS` (including post-quantum `mlkem768x25519plus`), `VMess`, and `Trojan`.

> The Windows desktop client lives in a separate project so this repository stays focused exclusively on the Android app and its releases.

## Highlights

- **Ultra-Low-Power OLED (`#000000`) UI** — true-black surfaces with zero heavy Compose/Retrofit/Room runtime overhead.
- **Native Procedural Saturn Hero (`SaturnHeroView.kt`)** — smooth `DISCONNECTED → CONNECTING → CONNECTED` animation ported to native Android `Canvas` (~2 MB pre-rendered bitmaps, no WebView). Drops to **0 FPS** when disconnected, on other tabs, in background, or when the screen is off; throttled to `~30 FPS` when connected.
- **Clean Subscription Management** — separate collapsible cards per subscription (plus `Manual Nodes`), per-sub and batch **update (`↻`)**, **remaining traffic**, **usage bar**, **remaining days**, and delete with confirmation. Updating a subscription preserves stars, connection recency, and saved delays.
- **Smart Dashboard Sorting & Starred Nodes** — star (`★`) any node; Dashboard orders nodes as:
  1. Last connected config (`LAST`)
  2. Starred configs (most recently connected first, then lowest ping)
  3. Remaining configs (most recently connected first, then lowest ping)
- **TCP Ping & Real Delay (`Libv2ray.measureOutboundDelay`)** — batch `TCP Ping All` and `Real Delay All` (HTTPS 204 test via inbound-free ephemeral Xray config) plus single-node tap-to-test.
- **Isolated `:vpn` Process & Zero Residual Memory** — `AstralisVpnService` runs in `android:process=":vpn"` with `START_NOT_STICKY` and exits completely on disconnect so Go/C heap memory is returned to Android immediately.
- **Minimal Notification Controls** — tap notification body to **disconnect** by default (switchable to `OPEN APP` in Settings), explicit **Open** & **Disconnect** action buttons, and an optional **`NOTIF SPEED`** minimal readout (`↓ / ↑`) that pauses at `0 Hz` when the screen is off.
- **Xray v26 & Tunnel Compatibility** — preserves `vlessEncryption` (`mlkem768x25519plus`), `vmessSecurity` (`scy`), `xhttp extra`, `alpn`, `mapdns` (`10.10.14.2` → `198.18.0.0/15`), TCP `dns-out` (`1.1.1.1`), collision-free loopback ports (`10828`/`10829` with dynamic free-port fallback), and non-destructive **`UPLOAD FIX`** toggle (`OFF` by default on Android, `PACKET_UP` / `STREAM_UP` optional).

## Release Download (`v1.3.0`)

Upload the staged files from `RELEASE_ASSETS/` to your GitHub Release:
- **APK:** `Astralis-XCore-v1.3.0.apk` (`31.99 MB` / `33,539,118` bytes)
- **ABIs:** `arm64-v8a`, `armeabi-v7a`
- **Requirements:** Android 10.0+ (`minSdk = 29`, `targetSdk = 35`)
- **SHA-256:** `2daeed68926040251441f6d4a8c560a6b45ba456c64510979eecd8dab41b7063`
- **Signing:** APK Signature Scheme v2 verified (`debug` signing config for sideloading; configure a release keystore for production distribution).

## Project Structure

```text
.
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   ├── libs/                       # Place libv2ray.aar & hev-socks5-tunnel.aar here
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/astralis/xcore/
│       │   ├── core/               # Config builder, parsers, store, subscription, RealDelay
│       │   ├── model/              # Profiles, subscriptions, prefs, runtime snapshot
│       │   ├── ui/                 # MainActivity, SaturnHeroView, SparklineView
│       │   └── vpn/                # Isolated :vpn service & VpnStateBridge
│       └── res/
├── .github/workflows/android-release.yml
├── build.gradle.kts
├── gradle.properties
├── settings.gradle.kts
├── RELEASE_NOTES.md
└── LICENSE
```

## Building From Source

### Prerequisites
- **JDK 17**
- **Gradle 8.9** (or Android Studio Ladybug+)
- **Android SDK** with `platforms;android-35` and `build-tools;35.0.0`

### 1. Download Native AAR Dependencies
Place these two official upstream AARs inside `app/libs/`:
1. **`libv2ray.aar`** from [`2dust/AndroidLibXrayLite` (`v26.12.11`)](https://github.com/2dust/AndroidLibXrayLite/releases/tag/v26.12.11)
2. **`hev-socks5-tunnel.aar`** from [`heiher/hev-socks5-tunnel` (`2.21.0`)](https://github.com/heiher/hev-socks5-tunnel/releases/tag/2.21.0)

### 2. Compile Release APK
```bash
gradle --no-daemon assembleRelease
```
Output: `app/build/outputs/apk/release/app-release.apk`

## Credits
- [XTLS/Xray-core](https://github.com/XTLS/Xray-core)
- [2dust/AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)
- [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)

## License
[MIT](LICENSE)
