# Astralis XCore for Android — v1.3.0

Ultra-low-power OLED (`#000000`) V2Ray/Xray client for **Android 10+ (API 29+)** powered by **`AndroidLibXrayLite v26.12.11` (`Xray-core v26`)** and **`hev-socks5-tunnel 2.21.0`**.

## Release Asset
- **`Astralis-XCore-v1.3.0.apk`** (`31.99 MB`, `arm64-v8a` & `armeabi-v7a`)
- **SHA-256:** `2daeed68926040251441f6d4a8c560a6b45ba456c64510979eecd8dab41b7063`
- **APK Signature:** Scheme v2 verified (`debug` signing key for sideloading)

## What's Included
- **Native Saturn Hero Button** — procedural Canvas port with smooth `DISCONNECTED` (`0 FPS` idle), `CONNECTING` (golden pulse wave), and `CONNECTED` (`~30 FPS` orbital drift) states, pausing at `0 FPS` in background/other tabs/screen-off.
- **Full `Xray-core v26` Compatibility** — preserves VLESS post-quantum `encryption` (`mlkem768x25519plus`), VMess `security` (`scy`), `xhttp` `extra`, and `alpn` (`h2` + `http/1.1`).
- **Reliable Tunnel & DNS Stack** — `mapdns` (`10.10.14.2` → `198.18.0.0/15`), TCP `dns-out` (`1.1.1.1`), `hev-socks5-tunnel 2.21.0` timeout keys, `UploadFixMode.OFF` default on Android (optional `PACKET_UP` / `STREAM_UP` in `Proxies`), and automatic collision-free loopback ports (`10828`/`10829` + free-port fallback).
- **Clean Grouped Subscriptions** — collapsible per-subscription cards with `Manual Nodes` separation, `↻` update (preserves stars, recency & delays), remaining traffic + progress bar, and remaining days.
- **Smart Dashboard & Starred Nodes** — orders nodes by `LAST` connected → starred (recent → lowest ping) → others (recent → lowest ping).
- **TCP Ping & Real Delay** — batch `TCP Ping All` & `Real Delay All` (`Libv2ray.measureOutboundDelay`, HTTPS 204), plus tap-to-test single node delay.
- **Notification & Memory Release** — tap notification body to disconnect (default; toggleable in Settings), explicit `Open` / `Disconnect` buttons, optional minimal `NOTIF SPEED` readout (`0 Hz` when screen off), and isolated `:vpn` process that exits completely on disconnect to release Go/C memory immediately.
- **Clean Bottom-Only Navigation** — top tab bar removed for a cleaner layout.
