# OpenMausBot for Android Tablets

Native Android tablet wrapper (`com.openmausbot.tablet`) for running the full OpenMausBot workspace on Android tablets (Galaxy Tab, Pixel Tablet, Lenovo Tab, OnePlus Pad, etc.), including split-screen, multi-window, Samsung DeX, and hardware keyboard shortcuts.

## Two ways to run it

1. **Connected to a computer/VPS (recommended):** point the app at any running OpenMausBot server over HTTPS, Tailscale, or trusted home Wi-Fi (`http://192.168.x.x:8799`).
2. **Local harness on this tablet (Termux):** run the Node harness directly inside Termux using [`termux/setup-openmausbot-termux.sh`](termux/setup-openmausbot-termux.sh), then tap **This tablet (Termux)** (`http://127.0.0.1:8799`).

> Android cannot run desktop CUA control natively inside an APK; bots can still use Cloud desktops, Local VMs, or remote computers.

## Features

- Full desktop/tablet OpenMausBot UI in a hardware-accelerated WebView (`#121212` dark theme, no white flash)
- Multi-window, split-screen, resizeable activity, and Samsung DeX support without reloading state
- Server connection hub with `/api/health` pre-flight check, saved server switching, and `openmausbot://connect?url=...` deep links
- Persistent cookies & `localStorage`, file upload chooser, Android `DownloadManager` integration, microphone/camera runtime permissions
- Chrome Custom Tabs for external links while keeping same-origin navigation inside the app
- Floating tablet controls button + hardware keyboard shortcuts:
  - `Ctrl+R` / `F5`: Reload
  - `Ctrl+Shift+S`: Switch server
  - `Ctrl+Shift+K`: Toggle keep screen awake

## Build from source

Requires Java 17+, Android SDK (`compileSdk = 35`), and Gradle 8.8+.

```bash
cd apps/android-tablet
ANDROID_HOME=/opt/android-sdk gradle assembleDebug
```

Output APK: `apps/android-tablet/app/build/outputs/apk/debug/app-debug.apk`.
