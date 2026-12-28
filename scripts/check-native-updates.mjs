#!/usr/bin/env node
/**
 * Fast (~5s) Native-Tier Version Checker for Paseolly's 2-Tier Hybrid Auto-Updater.
 *
 * Checks ONLY the Native APK Tier (components that cannot self-update in writable Android
 * storage under targetSdk 35 W^X):
 *   - `@getpaseo/server` (npm `latest`)
 *   - Termux ARM64 `nodejs-lts`, `git`, `bun`, `codex`, `opencode`, `ripgrep`
 *   - Official Google Android ARM64 `agy` manifest
 *
 * Pure-JS components (`pi`, `gem`, `antigravitly`) are intentionally EXCLUDED here so
 * GitHub Actions NEVER builds a new ~400 MB APK when only JS providers updated — those
 * update in seconds directly on-device via Paseolly's In-App JS Updater.
 */
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, "..");

const TERMUX_INDEX_URL = "https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages";
const AGY_MANIFEST_URL =
  "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json";
const NATIVE_TERMUX_PKGS = ["nodejs-lts", "git", "bun", "codex", "opencode", "ripgrep"];

function curlText(url) {
  return execFileSync("curl", ["-fsSL", url], { encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
}

function fetchLatestNativeVersions() {
  // 1. Latest @getpaseo/server on npm
  const paseoMeta = JSON.parse(curlText("https://registry.npmjs.org/@getpaseo/server/latest"));
  const paseoVersion = String(paseoMeta.version || "").trim();

  // 2. Latest Google Android ARM64 agy
  const agyManifest = JSON.parse(curlText(AGY_MANIFEST_URL));
  const agyVersion = String(agyManifest.version || "").trim();

  // 3. Termux ARM64 Packages index
  const indexText = curlText(TERMUX_INDEX_URL);
  const termux = {};
  for (const block of indexText.trim().split("\n\n")) {
    let pkg = "";
    let ver = "";
    for (const line of block.split("\n")) {
      if (line.startsWith("Package: ")) pkg = line.slice(9).trim();
      else if (line.startsWith("Version: ")) ver = line.slice(9).trim();
    }
    if (pkg && NATIVE_TERMUX_PKGS.includes(pkg)) {
      termux[pkg] = ver;
    }
  }

  return {
    paseo: paseoVersion,
    agy: agyVersion,
    "nodejs-lts": termux["nodejs-lts"] || "",
    git: termux.git || "",
    bun: termux.bun || "",
    codex: termux.codex || "",
    opencode: termux.opencode || "",
    ripgrep: termux.ripgrep || "",
  };
}

function readBaseline(baselineArg) {
  if (baselineArg && baselineArg.startsWith("http")) {
    try {
      return JSON.parse(curlText(baselineArg));
    } catch {
      return {};
    }
  }
  const p = baselineArg ? path.resolve(baselineArg) : path.join(REPO_ROOT, "native-versions.json");
  if (!fs.existsSync(p)) return {};
  try {
    return JSON.parse(fs.readFileSync(p, "utf8"));
  } catch {
    return {};
  }
}

function bumpPatch(tag) {
  const m = String(tag || "v1.0.0").match(/^v?(\d+)\.(\d+)\.(\d+)/);
  if (!m) return "1.0.1";
  return `${m[1]}.${m[2]}.${Number(m[3]) + 1}`;
}

function main() {
  const args = process.argv.slice(2);
  let baselineArg = "";
  let currentTag = "";
  let currentCode = 1;
  let forceBuild = false;
  for (let i = 0; i < args.length; i += 1) {
    if (args[i] === "--baseline" && args[i + 1]) baselineArg = args[++i];
    else if (args[i] === "--current-tag" && args[i + 1]) currentTag = args[++i];
    else if (args[i] === "--current-code" && args[i + 1]) currentCode = Number(args[++i]) || 1;
    else if (args[i] === "--force") forceBuild = true;
  }

  const baselineRaw = readBaseline(baselineArg);
  const current = baselineRaw.native || baselineRaw || {};
  const latest = fetchLatestNativeVersions();

  const changed = [];
  for (const key of Object.keys(latest)) {
    if (!latest[key]) continue;
    if ((current[key] || "") !== latest[key]) {
      changed.push({ name: key, from: current[key] || "none", to: latest[key] });
    }
  }

  const needsBuild = forceBuild || changed.length > 0;
  const nextVersion = currentTag ? bumpPatch(currentTag) : "1.0.1";
  const nextCode = currentCode + 1;
  const summary = changed.length > 0
    ? changed.map((c) => `${c.name}: ${c.from} -> ${c.to}`).join(", ")
    : forceBuild
      ? "Manual forced rebuild"
      : "No native-tier updates (JS providers update on-device)";

  const result = {
    needsBuild,
    changed,
    current,
    latest,
    nextVersion,
    nextCode,
    summary,
  };

  const ghOutput = process.env.GITHUB_OUTPUT;
  if (ghOutput) {
    fs.appendFileSync(
      ghOutput,
      [
        `needs_build=${needsBuild ? "true" : "false"}`,
        `next_version=${nextVersion}`,
        `next_version_code=${nextCode}`,
        `summary=${summary.replace(/\r?\n/g, " ")}`,
      ].join("\n") + "\n",
    );
  }

  console.log(JSON.stringify(result, null, 2));
}

main();
