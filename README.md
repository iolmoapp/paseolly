<p align="center">
  <img src="assets/hero.png" alt="Paseolly — Standalone On-Phone Paseo Daemon for Android" width="100%" />
</p>

<h1 align="center">Paseolly</h1>

<p align="center">
  Run a full native <strong>Paseo daemon</strong> (<code>@getpaseo/server</code>) directly on your Android phone — zero root, zero Termux, lean ~94 MB APK, Control Center quick toggle, automatic on-phone install &amp; updates for all 6 AI coding providers, and optional on-demand local <strong>Whisper Turbo &amp; Kokoro</strong> voice.
</p>

---

## Highlights

- **Lean Core Android ARM64 Paseo Daemon (`127.0.0.1:6767`):** Pre-installs only the core runtime that cannot self-bootstrap — Node.js 24 LTS, Git, Ripgrep, `xz`, minimal Bionic audio `ffmpeg` (1.8 MB), esbuild, npm, `@getpaseo/server`, native `node-pty`, and `antigravitly` — keeping the APK **~95 MB** (down from 400 MB) and 100% 16 KB page-aligned.
- **On-Demand Local Voice (`sherpa-onnx` · Whisper Turbo + Kokoro):** Tap **Install** under **Local Voice** to download the native Android ARM64 `sherpa-onnx` runtime (~24 MB) on demand so the APK stays lean. Paired with the bundled Bionic audio `ffmpeg`, it unlocks 100% local speech-to-text (**Whisper Turbo**), dictation (`.m4a`/`.webm` → 16 kHz WAV), and text-to-speech (**Kokoro**) for Paseo Voice Mode, **Vocally**, and **Ringly**.
- **Auto-Installed on First Open (All 6 AI Providers):** Uses Android's Termux-proven `targetSdk 28` execution model (sideload-compatible on Android 8–16 / HyperOS) so **Claude Code**, **Codex**, **OpenCode** (+ Bun), **Pi**, **Antigravity (`agy`)**, and **Gem CLI** download, patch, and install automatically into app storage upon first launch — with live per-provider progress.
- **Embedded Computerly Phone Control (`127.0.0.1:17421`):** Bundles the Computerly MCP server (~86 KB) + an embedded Android `AccessibilityService` using TalkBack's API 33+ prefetch batching (`FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST | FLAG_PREFETCH_SIBLINGS`) and auto-registers `computerly` across all 6 AI providers on startup — zero separate APK, zero root, zero USB, zero Shizuku.
- **Control Center Quick Settings Tile:** Add the **Paseolly** tile to Android / HyperOS Control Center (one tap inside the app on Android 13+) to toggle your on-phone Paseo daemon ON or OFF right from the shade.
- **Live Host Name Sync & Optional Password:** Defaults to hostname **`Local`** (renaming in Paseolly updates Paseo's daemon hostname immediately) and **no password required** on `127.0.0.1:6767` — or enter your own optional password with the inline copy button.
- **2-Tier Hybrid Auto-Updater:**
  - **On-Phone Tier (All 6 Providers + Antigravitly):** Checks & updates `claude`, `codex`, `opencode` (+ `bun`), `pi`, `agy`, `gem`, and `antigravitly` directly on your phone — **never triggers a new APK build**.
  - **Core Runtime APK Tier (`@getpaseo/server`, `node`, `git`, `rg`, `xz`):** A daily GitHub Action compares live core runtime versions against `native-versions.json` and **only builds & releases a signed APK if the core runtime changed**, which Paseolly installs in-place while preserving all installed providers, data, and sessions.
- **Keep-Alive Ready:** Persistent foreground notification with automatic swipe-dismiss recovery, Boot auto-start, Battery optimization bypass, and OEM Autostart shortcuts.

## Quick Start

1. Download **`Paseolly-v*.apk`** from [GitHub Releases](https://github.com/iolmoapp/paseolly/releases/latest) (Android 8.0+ / API 26+, ARM64).
2. Open **Paseolly**, allow Notifications, and optionally tap **Add Tile** to pin the Control Center ON/OFF switch, plus **Battery** and **Autostart** for rock-solid background persistence.
3. Wait while Paseolly automatically installs all 6 AI coding providers in the background (Paseo daemon itself boots immediately in ~2 seconds).
4. Tap **Open Paseo** → **Add Host → Direct** → enter **`127.0.0.1:6767`** (leave password blank unless you set one in Paseolly), or toggle **Enable Paseo Relay** to copy a remote pairing link.
5. *(Optional)* Tap **Check Updates** inside Paseolly anytime — all 6 providers update directly on-phone, and core runtime updates prompt an in-place APK upgrade only when needed.

## Building from Source

```bash
# 1. Stage the lean core ARM64 Paseo runtime (requires Android NDK 27+)
node scripts/prepare-embedded-paseo.mjs

# 2. Run unit tests and assemble signed APK
cd android
./gradlew testReleaseUnitTest assembleRelease
```

## License

MIT License — Copyright (c) 2026 Olmo Pallaroni. See [LICENSE](LICENSE).
