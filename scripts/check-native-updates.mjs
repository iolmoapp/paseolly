#!/usr/bin/env node
/**
 * Fast (~5s) Core-Runtime Version Checker for Paseolly's 2-Tier Hybrid Auto-Updater.
 *
 * Checks ONLY the Core APK Runtime (components that must live inside the APK):
 *   - `@getpaseo/server` (npm `latest`)
 *   - Termux ARM64 `nodejs-lts`, `git`, `ripgrep`, `xz-utils`
 *
 * All 6 AI provider harnesses (`claude`, `codex`, `opencode`+`bun`, `pi`, `agy`, `gem`) plus
 * `antigravitly` install automatically on first open and update directly on-device via
 * `scripts/manage-providers.mjs` — so GitHub Actions ONLY builds a new lean APK when the
 * core Paseo/Node/Git runtime updates!
 */
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, "..");

const TERMUX_INDEX_URL = "https://packages.termux.dev/apt/termux-main/dists/stable/main/binary-aarch64/Packages";
const CORE_TERMUX_PKGS = ["nodejs-lts", "git", "ripgrep", "xz-utils"];

function curlText(url) {
  return execFileSync("curl", ["-fsSL", url], { encoding: "utf8", maxBuffer: 64 * 1024 * 1024 });
}

function fetchLatestCoreVersions() {
  const paseoMeta = JSON.parse(curlText("https://registry.npmjs.org/@getpaseo/server/latest"));
  const paseoVersion = String(paseoMeta.version || "").trim();

  const indexText = curlText(TERMUX_INDEX_URL);
  const termux = {};
  for (const block of indexText.trim().split("\n\n")) {
    let pkg = "";
    let ver = "";
    for (const line of block.split("\n")) {
      if (line.startsWith("Package: ")) pkg = line.slice(9).trim();
      else if (line.startsWith("Version: ")) ver = line.slice(9).trim();
    }
    if (pkg && CORE_TERMUX_PKGS.includes(pkg)) {
      termux[pkg] = ver;
    }
  }

  return {
    paseo: paseoVersion,
    "nodejs-lts": termux["nodejs-lts"] || "",
    git: termux.git || "",
    ripgrep: termux.ripgrep || "",
    "xz-utils": termux["xz-utils"] || "",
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
  const m = String(tag || "v1.1.0").match(/^v?(\d+)\.(\d+)\.(\d+)/);
  if (!m) return "1.1.1";
  return `${m[1]}.${m[2]}.${Number(m[3]) + 1}`;
}

function main() {
  const args = process.argv.slice(2);
  let baselineArg = "";
  let currentTag = "";
  let currentCode = 2;
  let forceBuild = false;
  for (let i = 0; i < args.length; i += 1) {
    if (args[i] === "--baseline" && args[i + 1]) baselineArg = args[++i];
    else if (args[i] === "--current-tag" && args[i + 1]) currentTag = args[++i];
    else if (args[i] === "--current-code" && args[i + 1]) currentCode = Number(args[++i]) || 2;
    else if (args[i] === "--force") forceBuild = true;
  }

  const baselineRaw = readBaseline(baselineArg);
  const current = baselineRaw.native || baselineRaw || {};
  const latest = fetchLatestCoreVersions();

  const changed = [];
  for (const key of Object.keys(latest)) {
    if (!latest[key]) continue;
    if ((current[key] || "") !== latest[key]) {
      changed.push({ name: key, from: current[key] || "none", to: latest[key] });
    }
  }

  const needsBuild = forceBuild || changed.length > 0;
  const nextVersion = currentTag ? bumpPatch(currentTag) : "1.1.1";
  const nextCode = currentCode + 1;
  const summary = changed.length > 0
    ? changed.map((c) => `${c.name}: ${c.from} -> ${c.to}`).join(", ")
    : forceBuild
      ? "Manual forced rebuild"
      : "No core-runtime updates (all 6 AI providers update on-device)";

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
