# OpenMausBot for Android Tablets (Self-Contained Install & Run)

Native Android tablet app (`com.openmausbot.tablet`, `arm64-v8a`) that **bundles the entire OpenMausBot UI, Node 24.22.1 server harness, and an unrooted Android AccessibilityService CUA bridge** inside a single install-and-run APK — no Termux required.

## How every desktop blocker is handled

| Desktop blocker | Solution in this APK |
|---|---|
| **Android 10+ `noexec` (`targetSdk >= 29`)** | Embeds Apache-2.0 **Node `v24.22.1`** (`libnode.so` with `node:sqlite` compiled in, 16 KB aligned) + **`libdshnode.so`** (standalone PIE launcher linked to `libnode.so` with `RUNPATH=$ORIGIN`) + `libc++_shared.so` + `librg.so` in `jniLibs/arm64-v8a/` with `useLegacyPackaging = true` and `android:extractNativeLibs="true"`. Android installs them into the executable `nativeLibraryDir`. |
| **Desktop CUA (`cua-driver`)** | [`MausAccessibilityService.kt`](app/src/main/java/com/openmausbot/tablet/MausAccessibilityService.kt) + [`AndroidCuaBridgeServer.kt`](app/src/main/java/com/openmausbot/tablet/AndroidCuaBridgeServer.kt): unrooted `AccessibilityService` exposing an authenticated `127.0.0.1:8798` HTTP JSON API (`OMB_ANDROID_CUA_URL` / `OMB_ANDROID_CUA_TOKEN`) for live UI tree inspection, `dispatchGesture` tap/long-press/swipe, text entry, global nav (`back`/`home`/`recents`), app launch, and API 30+ `takeScreenshot()` PNGs. |
| **DuckDB Data engine** | `@duckdb/node-bindings` has no Android npm binary, so server boot degrades cleanly when native DuckDB is absent. For full analytics on Android, use **DuckDB-Wasm** (`@duckdb/duckdb-wasm`) inside the Chromium WebView, or optionally cross-compile native `libduckdb.so` via [`scripts/build-duckdb-android.sh`](scripts/build-duckdb-android.sh). |
| **`claude` / `codex` CLIs** | Interactive CLI logins aren't needed for API-key, OAuth-in-browser, OpenRouter, Gemini, OpenAI, Anthropic, or Cloud-desktop engines — all work out of the box inside the embedded Node 24 server. Remote pairing (PC/VPS/tailnet) and optional Termux mode also remain available in the controls menu. |

## Tablet features

- **Zero-setup launch:** Foreground service (`OpenMausBotServerService`) extracts `assets/omb-ui/` & `assets/omb-server/` once per version stamp, boots Node 24 on `127.0.0.1:8799`, waits for `/api/health`, and opens the workspace directly.
- **Keep-alive:** Runs as a `dataSync` Foreground Service with a persistent notification + Stop action so switching apps doesn't kill running bots.
- **Full tablet ergonomics:** multi-window, split-screen, Samsung DeX, persistent cookies & `localStorage`, file upload chooser, Android `DownloadManager` downloads, runtime `RECORD_AUDIO` / `CAMERA` permissions, Chrome Custom Tabs for external links, live **Server logs** dialog, and zoom picker.
- **Hardware keyboard shortcuts:** `Ctrl+R` / `F5` reload, `Ctrl+Shift+S` switch server, `Ctrl+Shift+K` toggle keep screen awake.

## Build from source

Requires Node 24+ (or 22+ for staging), pnpm, Java 17+, Android SDK (`compileSdk = 35`), and Gradle 8.8+.

```bash
# 1. Stage verified Node 24.22.1 arm64-v8a runtime + dist/ + dist-server/
node apps/android-tablet/scripts/stage-android-bundle.mjs

# 2. Build the self-contained debug APK
cd apps/android-tablet
ANDROID_HOME=/opt/android-sdk gradle assembleDebug --no-daemon
```

Output APK: `apps/android-tablet/app/build/outputs/apk/debug/app-debug.apk`.
All staged binaries (`jniLibs/`, `assets/omb-*`) are gitignored and fetched/verified by SHA-256 at build time.
