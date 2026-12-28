<p align="center">
  <img src="assets/hero.png" alt="Paseolly — Standalone On-Phone Paseo Daemon for Android" width="100%" />
</p>

<h1 align="center">Paseolly</h1>

<p align="center">
  Run a full native <strong>Paseo daemon</strong> (<code>@getpaseo/server</code>) directly on your Android phone — zero root, zero Termux, Control Center quick toggle, 2-tier hybrid auto-updater, and all 6 AI coding providers pre-installed.
</p>

---

## Highlights

- **100% Native Android ARM64 Paseo Daemon (`127.0.0.1:6767`):** Bundled Node.js 24 LTS, Bun, esbuild, Git, Ripgrep, npm, and patched `host-name.js` running under Android `targetSdk 35` W^X (`specialUse` foreground service — zero 6-hour timeout, zero Bluetooth dependency).
- **Control Center Quick Settings Tile:** Add the **Paseolly** tile to Android / HyperOS Control Center (one tap inside the app on Android 13+) to toggle your on-phone Paseo daemon ON or OFF right from the shade.
- **6 AI Coding Providers Pre-Installed:**
  - **Claude Code**, **Codex**, **OpenCode**, **Pi**, **Antigravity (`agy`)**, and **Gem CLI** (+ pre-installed **Antigravitly** Paseo plugin for multi-account Gemini & Antigravity).
- **Live Host Name Sync & Optional Password:** Defaults to hostname **`Local`** (renaming in Paseolly updates Paseo's daemon hostname immediately) and **no password required** on `127.0.0.1:6767` — or enter your own optional password with the inline copy button.
- **2-Tier Hybrid Auto-Updater:**
  - **In-App JS Tier (`pi`, `gem`, `antigravitly`):** Updates straight on your phone in seconds via bundled `npm` / GitHub tarballs — **never triggers a new APK build**.
  - **Native Binary Tier (`agy`, `codex`, `opencode`, `bun`, `rg`, `node`, `@getpaseo/server`):** A daily GitHub Action compares live native ARM64 versions against `native-versions.json` and **only builds & releases a signed APK if a native binary changed**, which Paseolly installs in-place while preserving all data and sessions.
- **Keep-Alive Ready:** Persistent foreground notification with automatic swipe-dismiss recovery, Boot auto-start, Battery optimization bypass, and OEM Autostart shortcuts.

## Quick Start

1. Download **`Paseolly-v*.apk`** from [GitHub Releases](https://github.com/iolmoapp/paseolly/releases/latest) (Android 8.0+ / API 26+, ARM64).
2. Open **Paseolly**, allow Notifications, and optionally tap **Add Tile** to pin the Control Center ON/OFF switch, plus **Battery** and **Autostart** for rock-solid background persistence.
3. Tap **Open Paseo** → **Add Host → Direct** → enter **`127.0.0.1:6767`** (leave password blank unless you set one in Paseolly), or toggle **Enable Paseo Relay** to copy a remote pairing link.
4. *(Optional)* Tap **Check Updates** inside Paseolly anytime — JS providers update instantly on-device, and native updates prompt an in-place APK upgrade only when needed.

## Building from Source

```bash
# 1. Stage the ARM64 Paseo runtime + all 6 providers (requires Android NDK 27+)
node scripts/prepare-embedded-paseo.mjs

# 2. Run unit tests and assemble signed APK
cd android
./gradlew testReleaseUnitTest assembleRelease
```

## License

MIT License — Copyright (c) 2026 Olmo Pallaroni. See [LICENSE](LICENSE).
