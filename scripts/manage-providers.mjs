#!/usr/bin/env node
/**
 * On-phone Provider Auto-Installer & Live Updater for Paseolly (targetSdk 28 / Termux SELinux model).
 *
 * Zero external dependencies — uses only Node.js 24 LTS built-ins + bundled `libxz_bin.so` / `libnpm_bin.so`.
 * Streams downloads, `.deb` ar/xz/tar extraction, and ELF `.dynstr`/RUNPATH patching in <16 MB RAM
 * so all 6 AI providers (`gem`, `claude`, `pi`, `opencode`+`bun`, `codex`, `agy`) + `antigravitly`
 * auto-install on first launch and auto-update directly on Android without rebuilding a 400 MB APK.
 *
 * CLI:
 *   node manage-providers.mjs status
 *   node manage-providers.mjs check
 *   node manage-providers.mjs install-missing
 *   node manage-providers.mjs install <id1> [id2...]
 *   node manage-providers.mjs update-all
 */
import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import zlib from "node:zlib";

const TERMUX_BASE = "https://packages.termux.dev/apt/termux-main";
const TERMUX_INDEX_GZ_URL = `${TERMUX_BASE}/dists/stable/main/binary-aarch64/Packages.gz`;
const AGY_MANIFEST_URL =
  "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json";
const CLAUDE_CODE_VERSION = "2.1.112";
const CLAUDE_TARBALL_URL = `https://registry.npmjs.org/@anthropic-ai/claude-code/-/claude-code-${CLAUDE_CODE_VERSION}.tgz`;
const NPM_PI_LATEST_URL = "https://registry.npmjs.org/@earendil-works/pi-coding-agent/latest";
const GITHUB_GEM_PKG_URL = "https://raw.githubusercontent.com/iolmoapp/gem/main/package.json";
const GITHUB_GEM_TARBALL_URL = "https://codeload.github.com/iolmoapp/gem/tar.gz/refs/heads/main";
const GITHUB_ANTIGRAVITLY_PKG_URL = "https://raw.githubusercontent.com/iolmoapp/antigravitly/main/package.json";
const GITHUB_ANTIGRAVITLY_TARBALL_URL = "https://codeload.github.com/iolmoapp/antigravitly/tar.gz/refs/heads/main";
const SHERPA_ONNX_VERSION = "1.13.8";
const SHERPA_TERMUX_URL = `https://github.com/k2-fsa/sherpa-onnx/releases/download/v${SHERPA_ONNX_VERSION}/sherpa-onnx-v${SHERPA_ONNX_VERSION}-android-aarch64-termux-shared.tar.bz2`;
const SHERPA_NODE_TGZ_URL = `https://registry.npmjs.org/sherpa-onnx-node/-/sherpa-onnx-node-${SHERPA_ONNX_VERSION}.tgz`;

// Fastest-first install order so users see immediate progress on first launch.
const ALL_PROVIDER_IDS = ["gem", "claude", "pi", "opencode", "codex", "agy"];

const SONAME_MAP = {
  "libcrypto.so.4": "libcrypto_4.so",
  "libicudata.so.79": "libicudata_79.so",
  "libicui18n.so.79": "libicui18n_79.so",
  "libicuuc.so.79": "libicuuc_79.so",
  "liblzma.so.5": "liblzma_5.so",
  "libssl.so.4": "libssl_4.so",
  "libz.so.1": "libz_1.so",
  "libzstd.so.1": "libzstd_1.so",
};

const LIB_DIR = process.env.PASEOLLY_LIB_DIR || "";
const DAEMON_DIR = process.env.PASEOLLY_DAEMON_DIR || "";
const OVERRIDES_DIR = process.env.PASEOLLY_OVERRIDES_DIR || path.join(os.tmpdir(), "paseolly-overrides");
const HOME_DIR = process.env.HOME || os.homedir();
const TMP_DIR = process.env.TMPDIR || os.tmpdir();
const OVERRIDES_BIN_DIR = path.join(OVERRIDES_DIR, "bin");
const VERSIONS_FILE = path.join(OVERRIDES_DIR, "versions.json");
const SH_SHEBANG = fs.existsSync("/system/bin/sh") ? "#!/system/bin/sh" : "#!/bin/sh";

function emit(obj) {
  process.stdout.write(JSON.stringify(obj) + "\n");
}

function readJsonSafe(filePath, fallback = {}) {
  try {
    return JSON.parse(fs.readFileSync(filePath, "utf8"));
  } catch {
    return fallback;
  }
}

function writeJsonAtomic(filePath, obj) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  const tmp = `${filePath}.tmp.${process.pid}`;
  fs.writeFileSync(tmp, JSON.stringify(obj, null, 2) + "\n", "utf8");
  fs.renameSync(tmp, filePath);
}

function readBundledVersions() {
  if (!DAEMON_DIR) return {};
  return readJsonSafe(path.join(DAEMON_DIR, "bundled-versions.json"), {});
}

function readInstalledVersions() {
  return readJsonSafe(VERSIONS_FILE, {});
}

function saveProviderVersion(key, ver) {
  const cur = readInstalledVersions();
  cur[key] = String(ver || "installed").trim();
  writeJsonAtomic(VERSIONS_FILE, cur);
}

function isProviderInstalled(id) {
  switch (id) {
    case "gem":
      return (
        fs.existsSync(path.join(OVERRIDES_DIR, "providers/gem/bin/gem.mjs")) &&
        fs.existsSync(path.join(OVERRIDES_BIN_DIR, "gem"))
      );
    case "claude":
      return (
        fs.existsSync(path.join(OVERRIDES_DIR, "providers/claude/cli.js")) &&
        fs.existsSync(path.join(OVERRIDES_BIN_DIR, "claude"))
      );
    case "pi":
      return (
        fs.existsSync(
          path.join(OVERRIDES_DIR, "providers/pi/node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js"),
        ) && fs.existsSync(path.join(OVERRIDES_BIN_DIR, "pi"))
      );
    case "opencode":
      return (
        fs.existsSync(path.join(OVERRIDES_BIN_DIR, "bun")) &&
        fs.existsSync(path.join(OVERRIDES_DIR, "providers/opencode/index.js")) &&
        fs.existsSync(path.join(OVERRIDES_BIN_DIR, "opencode"))
      );
    case "codex":
      return fs.existsSync(path.join(OVERRIDES_BIN_DIR, "codex"));
    case "agy":
      return fs.existsSync(path.join(OVERRIDES_BIN_DIR, "agy"));
    case "antigravitly":
      return Boolean(
        fs.existsSync(path.join(OVERRIDES_DIR, "plugins/antigravitly/paseo-plugin.json")) ||
          (DAEMON_DIR && fs.existsSync(path.join(DAEMON_DIR, "plugins/antigravitly/paseo-plugin.json"))),
      );
    case "local-voice":
      return (
        fs.existsSync(path.join(OVERRIDES_DIR, "node_modules/sherpa-onnx-node/package.json")) &&
        fs.existsSync(path.join(OVERRIDES_DIR, "node_modules/sherpa-onnx-android-arm64/sherpa-onnx.node")) &&
        fs.existsSync(path.join(OVERRIDES_DIR, "node_modules/sherpa-onnx-android-arm64/libsherpa-onnx-c-api.so")) &&
        fs.existsSync(path.join(OVERRIDES_DIR, "node_modules/sherpa-onnx-android-arm64/libonnxruntime.so"))
      );
    default:
      return false;
  }
}

function getStatusSnapshot() {
  const installed = readInstalledVersions();
  const bundled = readBundledVersions();
  const bundledJs = bundled.js || {};
  const providers = {};
  const missing = [];
  for (const id of ALL_PROVIDER_IDS) {
    const ok = isProviderInstalled(id);
    providers[id] = {
      installed: ok,
      version: ok ? installed[id] || "installed" : "",
    };
    if (!ok) missing.push(id);
  }
  const antigravitlyOverride = fs.existsSync(path.join(OVERRIDES_DIR, "plugins/antigravitly/paseo-plugin.json"));
  providers.antigravitly = {
    installed: isProviderInstalled("antigravitly"),
    version: antigravitlyOverride
      ? installed.antigravitly || "updated"
      : bundledJs.antigravitly || "bundled",
    overridden: antigravitlyOverride,
  };
  const localVoiceOk = isProviderInstalled("local-voice");
  providers["local-voice"] = {
    installed: localVoiceOk,
    version: localVoiceOk ? installed["local-voice"] || SHERPA_ONNX_VERSION : "",
    optional: true,
  };
  return { providers, missing };
}

function getXzBinary() {
  if (LIB_DIR && (process.platform === "android" || process.platform === "linux")) {
    const androidXz = path.join(LIB_DIR, "libxz_bin.so");
    if (fs.existsSync(androidXz)) return androidXz;
  }
  return "xz";
}

function getNodeBinary() {
  if (LIB_DIR && (process.platform === "android" || process.platform === "linux")) {
    const androidNode = path.join(LIB_DIR, "libnode_bin.so");
    if (fs.existsSync(androidNode)) return androidNode;
  }
  return process.execPath;
}

function getNpmInvocation() {
  if (LIB_DIR && (process.platform === "android" || process.platform === "linux")) {
    const androidNpm = path.join(LIB_DIR, "libnpm_bin.so");
    if (fs.existsSync(androidNpm)) return { cmd: androidNpm, prefixArgs: [] };
  }
  if (DAEMON_DIR) {
    const npmCli = path.join(DAEMON_DIR, "npm/bin/npm-cli.js");
    if (fs.existsSync(npmCli)) return { cmd: getNodeBinary(), prefixArgs: [npmCli] };
  }
  return { cmd: "npm", prefixArgs: [] };
}

async function fetchJson(url) {
  const res = await fetch(url, {
    headers: { "User-Agent": "Paseolly/1.1.0", Accept: "application/json, */*" },
    redirect: "follow",
  });
  if (!res.ok) throw new Error(`HTTP ${res.status} fetching ${url}`);
  return res.json();
}

async function downloadToFile(url, destPath, { id, label, computeSha512 = false } = {}) {
  fs.mkdirSync(path.dirname(destPath), { recursive: true });
  const tmpPath = `${destPath}.part.${process.pid}`;
  fs.rmSync(tmpPath, { force: true });

  const res = await fetch(url, {
    headers: { "User-Agent": "Paseolly/1.1.0" },
    redirect: "follow",
  });
  if (!res.ok || !res.body) {
    throw new Error(`HTTP ${res.status} downloading ${url}`);
  }
  const total = Number(res.headers.get("content-length") || 0);
  const hash = computeSha512 ? crypto.createHash("sha512") : null;
  const out = fs.createWriteStream(tmpPath);

  let downloaded = 0;
  let lastPct = -1;
  let lastEmitAt = 0;

  try {
    const reader = res.body.getReader();
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value || value.length === 0) continue;
      if (hash) hash.update(value);
      if (!out.write(value)) {
        await new Promise((resolve, reject) => {
          const onDrain = () => {
            out.off("error", onErr);
            resolve();
          };
          const onErr = (err) => {
            out.off("drain", onDrain);
            reject(err);
          };
          out.once("drain", onDrain);
          out.once("error", onErr);
        });
      }
      downloaded += value.length;
      const now = Date.now();
      if (id && total > 0) {
        const pct = Math.min(99, Math.floor((downloaded * 100) / total));
        if (pct !== lastPct && (now - lastEmitAt >= 400 || pct >= 99)) {
          lastPct = pct;
          lastEmitAt = now;
          emit({
            type: "progress",
            id,
            step: `Downloading ${label || id} (${pct}%)…`,
            pct,
          });
        }
      }
    }
    await new Promise((resolve, reject) => {
      out.end((err) => (err ? reject(err) : resolve()));
    });
    fs.renameSync(tmpPath, destPath);
    return hash ? hash.digest("hex") : "";
  } catch (err) {
    out.destroy();
    fs.rmSync(tmpPath, { force: true });
    throw err;
  }
}

let cachedTermuxIndex = null;
async function loadTermuxIndex() {
  if (cachedTermuxIndex) return cachedTermuxIndex;
  const res = await fetch(TERMUX_INDEX_GZ_URL, {
    headers: { "User-Agent": "Paseolly/1.1.0" },
    redirect: "follow",
  });
  if (!res.ok) throw new Error(`HTTP ${res.status} fetching Termux Packages.gz`);
  const gzBuf = Buffer.from(await res.arrayBuffer());
  const text = zlib.gunzipSync(gzBuf).toString("utf8");
  const idx = new Map();
  for (const block of text.trim().split("\n\n")) {
    const rec = {};
    for (const line of block.split("\n")) {
      const sep = line.indexOf(": ");
      if (sep > 0) rec[line.slice(0, sep)] = line.slice(sep + 2);
    }
    if (rec.Package) idx.set(rec.Package, rec);
  }
  cachedTermuxIndex = idx;
  return idx;
}

/** Parses Unix `ar` archive (.deb) headers without reading payload bytes into RAM. */
function findArMember(debPath, namePrefix) {
  const fd = fs.openSync(debPath, "r");
  try {
    const magic = Buffer.alloc(8);
    if (fs.readSync(fd, magic, 0, 8, 0) !== 8 || magic.toString("ascii") !== "!<arch>\n") {
      throw new Error(`Invalid .deb archive magic: ${debPath}`);
    }
    const statSize = fs.fstatSync(fd).size;
    let pos = 8;
    const hdr = Buffer.alloc(60);
    while (pos + 60 <= statSize) {
      if (fs.readSync(fd, hdr, 0, 60, pos) !== 60) break;
      const name = hdr.subarray(0, 16).toString("ascii").trim().replace(/\/$/, "");
      const size = Number.parseInt(hdr.subarray(48, 58).toString("ascii").trim(), 10);
      const dataOffset = pos + 60;
      if (name.startsWith(namePrefix)) {
        return { name, offset: dataOffset, size };
      }
      pos = dataOffset + size + (size % 2);
    }
    throw new Error(`Archive member ${namePrefix}* not found in ${debPath}`);
  } finally {
    fs.closeSync(fd);
  }
}

/**
 * Low-memory streaming USTAR / GNU-LongName / PAX tar extractor.
 * `filterEntry(entryName)` returns destination path to write, or null to skip.
 */
async function extractTarStream(readable, filterEntry) {
  let state = "HEADER";
  let stash = Buffer.alloc(0);
  let remaining = 0;
  let padding = 0;
  let currentWriter = null;
  let currentPath = "";
  let currentMode = 0;
  let metaChunks = [];
  let metaType = "";
  let nextLongName = null;
  let nextLongLink = null;
  const extracted = [];

  function parseStr(buf, off, len) {
    let end = off;
    const lim = off + len;
    while (end < lim && buf[end] !== 0) end += 1;
    return buf.subarray(off, end).toString("utf8");
  }

  function parseOctal(buf, off, len) {
    const s = parseStr(buf, off, len).trim();
    if (!s) return 0;
    return Number.parseInt(s, 8) || 0;
  }

  async function writeChunk(ws, chunk) {
    if (!ws.write(chunk)) {
      await new Promise((resolve, reject) => {
        const onDrain = () => {
          ws.off("error", onErr);
          resolve();
        };
        const onErr = (err) => {
          ws.off("drain", onDrain);
          reject(err);
        };
        ws.once("drain", onDrain);
        ws.once("error", onErr);
      });
    }
  }

  async function closeWriter() {
    if (!currentWriter) return;
    const ws = currentWriter;
    currentWriter = null;
    await new Promise((resolve, reject) => {
      ws.end((err) => (err ? reject(err) : resolve()));
    });
    if ((currentMode & 0o111) !== 0 && currentPath) {
      fs.chmodSync(currentPath, 0o755);
    }
    if (currentPath) extracted.push(currentPath);
    currentPath = "";
  }

  function finishMeta() {
    const text = Buffer.concat(metaChunks).toString("utf8");
    metaChunks = [];
    if (metaType === "L") {
      nextLongName = text.replace(/\0+$/, "");
    } else if (metaType === "K") {
      nextLongLink = text.replace(/\0+$/, "");
    } else if (metaType === "x") {
      for (const line of text.split("\n")) {
        const sp = line.indexOf(" ");
        if (sp <= 0) continue;
        const kv = line.slice(sp + 1);
        const eq = kv.indexOf("=");
        if (eq > 0) {
          const k = kv.slice(0, eq);
          const v = kv.slice(eq + 1);
          if (k === "path") nextLongName = v;
          else if (k === "linkpath") nextLongLink = v;
        }
      }
    }
    metaType = "";
  }

  let finished = false;
  for await (const rawChunk of readable) {
    if (finished) continue;
    let chunk = stash.length > 0 ? Buffer.concat([stash, rawChunk]) : rawChunk;
    stash = Buffer.alloc(0);
    let offset = 0;

    while (offset < chunk.length && !finished) {
      if (state === "HEADER") {
        if (chunk.length - offset < 512) {
          stash = chunk.subarray(offset);
          break;
        }
        const hdr = chunk.subarray(offset, offset + 512);
        offset += 512;

        let allZero = true;
        for (let i = 0; i < 512; i += 1) {
          if (hdr[i] !== 0) {
            allZero = false;
            break;
          }
        }
        if (allZero) {
          finished = true;
          break;
        }

        const typeFlag = String.fromCharCode(hdr[156]);
        const rawName = parseStr(hdr, 0, 100);
        const prefix = parseStr(hdr, 345, 155);
        const size = parseOctal(hdr, 124, 12);
        const mode = parseOctal(hdr, 100, 8);
        const pad = size % 512 === 0 ? 0 : 512 - (size % 512);

        if (typeFlag === "L" || typeFlag === "K" || typeFlag === "x" || typeFlag === "g") {
          metaType = typeFlag;
          metaChunks = [];
          remaining = size;
          padding = pad;
          state = remaining > 0 ? "META" : padding > 0 ? "PAD" : "HEADER";
          if (state === "HEADER") finishMeta();
          continue;
        }

        const fullName = (nextLongName || (prefix ? `${prefix}/${rawName}` : rawName))
          .replace(/^\.\//, "")
          .replace(/^\/+/, "");
        nextLongName = null;
        nextLongLink = null;

        if (typeFlag === "0" || typeFlag === "\0") {
          const dest = filterEntry(fullName);
          if (dest) {
            fs.mkdirSync(path.dirname(dest), { recursive: true });
            currentWriter = fs.createWriteStream(dest);
            currentPath = dest;
            currentMode = mode;
            remaining = size;
            padding = pad;
            if (remaining === 0) {
              await closeWriter();
              state = padding > 0 ? "PAD" : "HEADER";
            } else {
              state = "FILE";
            }
            continue;
          }
        }

        remaining = size + pad;
        state = remaining > 0 ? "SKIP" : "HEADER";
      } else if (state === "META") {
        const take = Math.min(remaining, chunk.length - offset);
        metaChunks.push(Buffer.from(chunk.subarray(offset, offset + take)));
        offset += take;
        remaining -= take;
        if (remaining === 0) {
          finishMeta();
          if (padding > 0) {
            remaining = padding;
            padding = 0;
            state = "PAD";
          } else {
            state = "HEADER";
          }
        }
      } else if (state === "FILE") {
        const take = Math.min(remaining, chunk.length - offset);
        await writeChunk(currentWriter, chunk.subarray(offset, offset + take));
        offset += take;
        remaining -= take;
        if (remaining === 0) {
          await closeWriter();
          if (padding > 0) {
            remaining = padding;
            padding = 0;
            state = "PAD";
          } else {
            state = "HEADER";
          }
        }
      } else if (state === "SKIP" || state === "PAD") {
        const take = Math.min(remaining, chunk.length - offset);
        offset += take;
        remaining -= take;
        if (remaining === 0) {
          state = "HEADER";
        }
      }
    }
  }
  await closeWriter();
  return extracted;
}

async function extractDebArchive(debPath, filterEntry) {
  const member = findArMember(debPath, "data.tar");
  const sliceStream = fs.createReadStream(debPath, {
    start: member.offset,
    end: member.offset + member.size - 1,
  });
  sliceStream.on("error", () => {});

  if (member.name.endsWith(".xz")) {
    const xzBin = getXzBinary();
    const xzEnv = { ...process.env };
    if (LIB_DIR && (process.platform === "android" || process.platform === "linux")) {
      xzEnv.LD_LIBRARY_PATH = xzEnv.LD_LIBRARY_PATH ? `${LIB_DIR}:${xzEnv.LD_LIBRARY_PATH}` : LIB_DIR;
    }
    const child = spawn(xzBin, ["-dc"], { stdio: ["pipe", "pipe", "pipe"], env: xzEnv });
    let stderr = "";
    child.stderr.on("data", (d) => {
      stderr += d.toString("utf8");
    });
    const exitPromise = new Promise((resolve, reject) => {
      child.on("error", (err) => {
        sliceStream.destroy();
        reject(err);
      });
      child.on("close", (code) => resolve(code));
    });
    sliceStream.pipe(child.stdin);
    child.stdin.on("error", () => {});
    try {
      const files = await extractTarStream(child.stdout, filterEntry);
      const code = await exitPromise;
      // If tar ended early after the double zero block, xz may exit non-zero with EPIPE; only fail if nothing extracted.
      if (code !== 0 && files.length === 0) {
        throw new Error(`xz decompression failed (${code}): ${stderr.slice(0, 200)}`);
      }
      return files;
    } finally {
      sliceStream.destroy();
    }
  }

  if (member.name.endsWith(".gz")) {
    const gunzip = zlib.createGunzip();
    sliceStream.pipe(gunzip);
    return extractTarStream(gunzip, filterEntry);
  }

  if (member.name.endsWith(".zst") && typeof zlib.createZstdDecompress === "function") {
    const zst = zlib.createZstdDecompress();
    sliceStream.pipe(zst);
    return extractTarStream(zst, filterEntry);
  }

  return extractTarStream(sliceStream, filterEntry);
}

async function extractTarGzFile(tgzPath, filterEntry) {
  const rs = fs.createReadStream(tgzPath);
  const gunzip = zlib.createGunzip();
  rs.pipe(gunzip);
  return extractTarStream(gunzip, filterEntry);
}

function isElf64Aarch64(filePath) {
  const fd = fs.openSync(filePath, "r");
  const hdr = Buffer.alloc(20);
  try {
    if (fs.readSync(fd, hdr, 0, 20, 0) < 20) return false;
  } finally {
    fs.closeSync(fd);
  }
  return (
    hdr[0] === 0x7f &&
    hdr[1] === 0x45 &&
    hdr[2] === 0x4c &&
    hdr[3] === 0x46 &&
    hdr[4] === 2 &&
    hdr.readUInt16LE(18) === 183
  );
}

/**
 * Low-memory in-place ELF64 patcher (<8 MB RAM even on 313 MB codex binary!).
 * Rewrites Termux versioned SONAMEs (`libfoo.so.X` -> `libfoo_X.so`), RUNPATH (`$ORIGIN`),
 * and optional `/data/data/com.termux/files/usr/bin/sh` -> `/system/bin/sh`.
 */
function patchElfInPlace(filePath, { patchShell = false } = {}) {
  const fd = fs.openSync(filePath, "r+");
  try {
    const ehdr = Buffer.alloc(64);
    if (fs.readSync(fd, ehdr, 0, 64, 0) < 64) {
      throw new Error(`Not a 64-bit ELF: ${filePath}`);
    }
    if (ehdr[0] !== 0x7f || ehdr[1] !== 0x45 || ehdr[2] !== 0x4c || ehdr[3] !== 0x46 || ehdr[4] !== 2) {
      throw new Error(`Not a 64-bit ELF: ${filePath}`);
    }

    const e_shoff = Number(ehdr.readBigUInt64LE(40));
    const e_shentsize = ehdr.readUInt16LE(58);
    const e_shnum = ehdr.readUInt16LE(60);

    const shTable = Buffer.alloc(e_shentsize * e_shnum);
    fs.readSync(fd, shTable, 0, shTable.length, e_shoff);

    const sections = [];
    for (let i = 0; i < e_shnum; i += 1) {
      const off = i * e_shentsize;
      sections.push({
        sh_type: shTable.readUInt32LE(off + 4),
        sh_offset: Number(shTable.readBigUInt64LE(off + 24)),
        sh_size: Number(shTable.readBigUInt64LE(off + 32)),
        sh_link: shTable.readUInt32LE(off + 40),
      });
    }

    const availableLibs = new Set(LIB_DIR && fs.existsSync(LIB_DIR) ? fs.readdirSync(LIB_DIR) : []);

    function mapLibName(str) {
      if (SONAME_MAP[str]) return SONAME_MAP[str];
      const m = str.match(/^(lib[^/]+)\.so\.(\d+)$/);
      if (m) {
        const candidate = `${m[1]}_${m[2]}.so`;
        if (candidate.length === str.length && availableLibs.has(candidate)) {
          return candidate;
        }
      }
      return null;
    }

    for (const sec of sections) {
      if (sec.sh_type !== 6) continue; // SHT_DYNAMIC
      const dynSec = Buffer.alloc(sec.sh_size);
      fs.readSync(fd, dynSec, 0, sec.sh_size, sec.sh_offset);

      const strSec = sections[sec.sh_link];
      const dynstr = Buffer.alloc(strSec.sh_size);
      fs.readSync(fd, dynstr, 0, strSec.sh_size, strSec.sh_offset);
      let dirty = false;

      function readStrAt(idx) {
        let end = idx;
        while (end < dynstr.length && dynstr[end] !== 0) end += 1;
        return { str: dynstr.subarray(idx, end).toString("utf8"), start: idx, len: end - idx };
      }

      function writePadded(start, origLen, repl) {
        const repBuf = Buffer.from(repl, "utf8");
        if (repBuf.length > origLen) {
          throw new Error(`ELF string replacement "${repl}" > origLen (${origLen})`);
        }
        repBuf.copy(dynstr, start);
        dynstr.fill(0, start + repBuf.length, start + origLen);
        dirty = true;
      }

      for (let pos = 0; pos < dynSec.length; pos += 16) {
        const d_tag = Number(dynSec.readBigInt64LE(pos));
        const d_val = Number(dynSec.readBigUInt64LE(pos + 8));
        if (d_tag === 0) break;
        if (d_tag === 1 || d_tag === 14) {
          const { str, start, len } = readStrAt(d_val);
          const mapped = mapLibName(str);
          if (mapped) writePadded(start, len, mapped);
        } else if (d_tag === 15 || d_tag === 29) {
          const { str, start, len } = readStrAt(d_val);
          if (str.includes("com.termux")) writePadded(start, len, "$ORIGIN");
        }
      }

      if (dirty) {
        fs.writeSync(fd, dynstr, 0, dynstr.length, strSec.sh_offset);
      }
    }

    if (patchShell) {
      const needle = Buffer.from("/data/data/com.termux/files/usr/bin/sh\0", "utf8");
      const repl = Buffer.alloc(needle.length, 0);
      Buffer.from("/system/bin/sh\0", "utf8").copy(repl, 0);
      const fileSize = fs.fstatSync(fd).size;
      const CHUNK = 4 * 1024 * 1024;
      const OVERLAP = needle.length;
      const buf = Buffer.alloc(CHUNK + OVERLAP);
      let filePos = 0;
      while (filePos < fileSize) {
        const toRead = Math.min(buf.length, fileSize - filePos);
        const n = fs.readSync(fd, buf, 0, toRead, filePos);
        if (n <= 0) break;
        let idx = 0;
        let modified = false;
        while (true) {
          const found = buf.indexOf(needle, idx);
          if (found === -1 || found + needle.length > n) break;
          repl.copy(buf, found);
          modified = true;
          idx = found + needle.length;
        }
        if (modified) {
          fs.writeSync(fd, buf, 0, n, filePos);
        }
        if (filePos + n >= fileSize) break;
        filePos += CHUNK;
      }
    }
  } finally {
    fs.closeSync(fd);
  }
}

function readElfNeeded(filePath) {
  const fd = fs.openSync(filePath, "r");
  try {
    const ehdr = Buffer.alloc(64);
    if (fs.readSync(fd, ehdr, 0, 64, 0) < 64) return [];
    const e_shoff = Number(ehdr.readBigUInt64LE(40));
    const e_shentsize = ehdr.readUInt16LE(58);
    const e_shnum = ehdr.readUInt16LE(60);
    const shTable = Buffer.alloc(e_shentsize * e_shnum);
    fs.readSync(fd, shTable, 0, shTable.length, e_shoff);
    const sections = [];
    for (let i = 0; i < e_shnum; i += 1) {
      const off = i * e_shentsize;
      sections.push({
        sh_type: shTable.readUInt32LE(off + 4),
        sh_offset: Number(shTable.readBigUInt64LE(off + 24)),
        sh_size: Number(shTable.readBigUInt64LE(off + 32)),
        sh_link: shTable.readUInt32LE(off + 40),
      });
    }
    const needed = [];
    for (const sec of sections) {
      if (sec.sh_type !== 6) continue;
      const dynSec = Buffer.alloc(sec.sh_size);
      fs.readSync(fd, dynSec, 0, sec.sh_size, sec.sh_offset);
      const strSec = sections[sec.sh_link];
      const dynstr = Buffer.alloc(strSec.sh_size);
      fs.readSync(fd, dynstr, 0, strSec.sh_size, strSec.sh_offset);
      for (let pos = 0; pos < dynSec.length; pos += 16) {
        const d_tag = Number(dynSec.readBigInt64LE(pos));
        const d_val = Number(dynSec.readBigUInt64LE(pos + 8));
        if (d_tag === 0) break;
        if (d_tag === 1) {
          let end = d_val;
          while (end < dynstr.length && dynstr[end] !== 0) end += 1;
          needed.push(dynstr.subarray(d_val, end).toString("utf8"));
        }
      }
    }
    return needed;
  } finally {
    fs.closeSync(fd);
  }
}

function buildEnvPreamble() {
  const fallbackLib = LIB_DIR;
  const fallbackDaemon = DAEMON_DIR;
  return [
    `LIB_DIR="\${PASEOLLY_LIB_DIR:-${fallbackLib}}"`,
    `DAEMON_DIR="\${PASEOLLY_DAEMON_DIR:-${fallbackDaemon}}"`,
    `[ -n "$LIB_DIR" ] && export LD_LIBRARY_PATH="$LIB_DIR\${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"`,
    `if [ -z "$OPENSSL_CONF" ]; then`,
    `  if [ -n "$DAEMON_DIR" ] && [ -f "$DAEMON_DIR/openssl.cnf" ]; then export OPENSSL_CONF="$DAEMON_DIR/openssl.cnf"; else export OPENSSL_CONF="/dev/null"; fi`,
    `fi`,
    `[ -z "$SSL_CERT_FILE" ] && [ -n "$DAEMON_DIR" ] && [ -f "$DAEMON_DIR/cert.pem" ] && export SSL_CERT_FILE="$DAEMON_DIR/cert.pem"`,
    `[ -z "$NODE_EXTRA_CA_CERTS" ] && [ -n "$DAEMON_DIR" ] && [ -f "$DAEMON_DIR/cert.pem" ] && export NODE_EXTRA_CA_CERTS="$DAEMON_DIR/cert.pem"`,
  ].join("\n");
}

function buildNodeExecLine(scriptPath) {
  return [
    buildEnvPreamble(),
    `NODE_BIN="$LIB_DIR/libnode_bin.so"`,
    `[ ! -x "$NODE_BIN" ] && NODE_BIN="${getNodeBinary()}"`,
    `exec "$NODE_BIN" "${scriptPath}" "$@"`,
    "",
  ].join("\n");
}

function writeWrapper(binName, scriptBody) {
  fs.mkdirSync(OVERRIDES_BIN_DIR, { recursive: true });
  const dst = path.join(OVERRIDES_BIN_DIR, binName);
  const tmp = `${dst}.tmp.${process.pid}`;
  fs.writeFileSync(tmp, `${SH_SHEBANG}\n${scriptBody}`, { mode: 0o755 });
  fs.chmodSync(tmp, 0o755);
  fs.renameSync(tmp, dst);
}

function replaceDirAtomic(stageDir, targetDir) {
  fs.mkdirSync(path.dirname(targetDir), { recursive: true });
  const backupDir = `${targetDir}.old.${process.pid}`;
  fs.rmSync(backupDir, { recursive: true, force: true });
  if (fs.existsSync(targetDir)) {
    fs.renameSync(targetDir, backupDir);
  }
  try {
    fs.renameSync(stageDir, targetDir);
  } catch (err) {
    if (fs.existsSync(backupDir) && !fs.existsSync(targetDir)) {
      fs.renameSync(backupDir, targetDir);
    }
    throw err;
  }
  fs.rmSync(backupDir, { recursive: true, force: true });
}

// --- Provider Installers ---

async function installGem() {
  const id = "gem";
  const stage = path.join(TMP_DIR, `stage-gem-${process.pid}`);
  const tgz = path.join(TMP_DIR, `gem-${process.pid}.tar.gz`);
  fs.rmSync(stage, { recursive: true, force: true });
  fs.mkdirSync(stage, { recursive: true });
  try {
    emit({ type: "progress", id, step: "Downloading Gem CLI…", pct: 10 });
    await downloadToFile(GITHUB_GEM_TARBALL_URL, tgz, { id, label: "Gem CLI" });
    emit({ type: "progress", id, step: "Extracting Gem CLI…", pct: 80 });
    await extractTarGzFile(tgz, (entry) => {
      const idx = entry.indexOf("/");
      const rel = idx >= 0 ? entry.slice(idx + 1) : entry;
      if (!rel || rel.includes("..")) return null;
      return path.join(stage, rel);
    });
    if (!fs.existsSync(path.join(stage, "bin/gem.mjs"))) {
      throw new Error("Gem archive missing bin/gem.mjs");
    }
    const ver = String(readJsonSafe(path.join(stage, "package.json")).version || "1.0.0").trim();
    const target = path.join(OVERRIDES_DIR, "providers/gem");
    replaceDirAtomic(stage, target);

    // Keep ~/.local/share/gem pointing at installed Gem CLI
    const localShare = path.join(HOME_DIR, ".local/share");
    fs.mkdirSync(localShare, { recursive: true });
    const gemLink = path.join(localShare, "gem");
    try {
      fs.rmSync(gemLink, { recursive: true, force: true });
      fs.symlinkSync(target, gemLink);
    } catch {}

    writeWrapper("gem", buildNodeExecLine(path.join(target, "bin/gem.mjs")));
    saveProviderVersion("gem", ver);
    emit({ type: "done", id, version: ver });
    return ver;
  } finally {
    fs.rmSync(tgz, { force: true });
    fs.rmSync(stage, { recursive: true, force: true });
  }
}

async function installClaude() {
  const id = "claude";
  const stage = path.join(TMP_DIR, `stage-claude-${process.pid}`);
  const tgz = path.join(TMP_DIR, `claude-${process.pid}.tgz`);
  fs.rmSync(stage, { recursive: true, force: true });
  fs.mkdirSync(stage, { recursive: true });
  try {
    emit({ type: "progress", id, step: `Downloading Claude Code ${CLAUDE_CODE_VERSION}…`, pct: 5 });
    await downloadToFile(CLAUDE_TARBALL_URL, tgz, { id, label: `Claude ${CLAUDE_CODE_VERSION}` });
    emit({ type: "progress", id, step: "Extracting Claude Code…", pct: 85 });
    await extractTarGzFile(tgz, (entry) => {
      const rel = entry.startsWith("package/") ? entry.slice("package/".length) : entry;
      if (!rel || rel.includes("..") || rel.startsWith("vendor/")) return null;
      return path.join(stage, rel);
    });
    if (!fs.existsSync(path.join(stage, "cli.js"))) {
      throw new Error("Claude Code tarball missing cli.js");
    }
    const target = path.join(OVERRIDES_DIR, "providers/claude");
    replaceDirAtomic(stage, target);
    writeWrapper("claude", buildNodeExecLine(path.join(target, "cli.js")));
    saveProviderVersion("claude", CLAUDE_CODE_VERSION);
    emit({ type: "done", id, version: CLAUDE_CODE_VERSION });
    return CLAUDE_CODE_VERSION;
  } finally {
    fs.rmSync(tgz, { force: true });
    fs.rmSync(stage, { recursive: true, force: true });
  }
}

async function installPi() {
  const id = "pi";
  const stage = path.join(TMP_DIR, `stage-pi-${process.pid}`);
  fs.rmSync(stage, { recursive: true, force: true });
  fs.mkdirSync(stage, { recursive: true });
  try {
    emit({ type: "progress", id, step: "Installing Pi Agent via npm…", pct: 20 });
    fs.writeFileSync(
      path.join(stage, "package.json"),
      JSON.stringify({
        name: "paseolly-pi-live",
        private: true,
        dependencies: { "@earendil-works/pi-coding-agent": "latest" },
      }),
    );
    const { cmd, prefixArgs } = getNpmInvocation();
    const env = { ...process.env };
    if (LIB_DIR) env.LD_LIBRARY_PATH = env.LD_LIBRARY_PATH ? `${LIB_DIR}:${env.LD_LIBRARY_PATH}` : LIB_DIR;
    const child = spawn(
      cmd,
      [...prefixArgs, "install", "--omit=dev", "--omit=optional", "--ignore-scripts", "--no-audit", "--no-fund"],
      { cwd: stage, env, stdio: ["ignore", "pipe", "pipe"] },
    );
    let out = "";
    child.stdout.on("data", (d) => {
      out += d.toString("utf8");
    });
    child.stderr.on("data", (d) => {
      out += d.toString("utf8");
    });
    const code = await new Promise((resolve, reject) => {
      child.on("error", reject);
      child.on("close", resolve);
    });
    const cli = path.join(stage, "node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js");
    if (code !== 0 || !fs.existsSync(cli)) {
      throw new Error(`npm install Pi failed (${code}): ${out.slice(-200)}`);
    }
    const ver = String(
      readJsonSafe(path.join(stage, "node_modules/@earendil-works/pi-coding-agent/package.json")).version || "latest",
    ).trim();
    const target = path.join(OVERRIDES_DIR, "providers/pi");
    replaceDirAtomic(stage, target);
    writeWrapper(
      "pi",
      buildNodeExecLine(path.join(target, "node_modules/@earendil-works/pi-coding-agent/dist/bundle/cli.js")),
    );
    saveProviderVersion("pi", ver);
    emit({ type: "done", id, version: ver });
    return ver;
  } finally {
    fs.rmSync(stage, { recursive: true, force: true });
  }
}

async function installCodex() {
  const id = "codex";
  const idx = await loadTermuxIndex();
  const rec = idx.get("codex");
  if (!rec?.Filename) throw new Error("Termux package codex not found");
  const ver = String(rec.Version || "latest").split("-")[0];
  const debPath = path.join(TMP_DIR, `codex-${process.pid}.deb`);
  const codexDir = path.join(OVERRIDES_DIR, "providers/codex");
  const tmpBin = path.join(codexDir, `codex.tmp.${process.pid}`);
  fs.mkdirSync(codexDir, { recursive: true });
  fs.mkdirSync(OVERRIDES_BIN_DIR, { recursive: true });
  try {
    emit({ type: "progress", id, step: `Downloading Codex ${ver}…`, pct: 5 });
    await downloadToFile(`${TERMUX_BASE}/${rec.Filename}`, debPath, { id, label: `Codex ${ver}` });
    emit({ type: "progress", id, step: `Unpacking Codex ${ver}…`, pct: 92 });
    const extracted = await extractDebArchive(debPath, (entry) =>
      entry === "data/data/com.termux/files/usr/bin/codex" ? tmpBin : null,
    );
    if (extracted.length === 0 || !fs.existsSync(tmpBin)) {
      throw new Error("codex binary missing from Termux .deb");
    }
    emit({ type: "progress", id, step: `Patching Codex ${ver} for Android…`, pct: 97 });
    patchElfInPlace(tmpBin, { patchShell: true });
    fs.chmodSync(tmpBin, 0o755);
    const binDst = path.join(codexDir, "codex");
    fs.renameSync(tmpBin, binDst);
    writeWrapper("codex", `${buildEnvPreamble()}\nexec "${binDst}" "$@"\n`);
    saveProviderVersion("codex", ver);
    emit({ type: "done", id, version: ver });
    return ver;
  } finally {
    fs.rmSync(debPath, { force: true });
    fs.rmSync(tmpBin, { force: true });
  }
}

async function installOpenCode() {
  const id = "opencode";
  const idx = await loadTermuxIndex();
  const bunRec = idx.get("bun");
  const ocRec = idx.get("opencode");
  if (!bunRec?.Filename) throw new Error("Termux package bun not found");
  if (!ocRec?.Filename) throw new Error("Termux package opencode not found");
  const bunVer = String(bunRec.Version || "latest").split("-")[0];
  const ocVer = String(ocRec.Version || "latest").split("-")[0];

  const bunDeb = path.join(TMP_DIR, `bun-${process.pid}.deb`);
  const ocDeb = path.join(TMP_DIR, `opencode-${process.pid}.deb`);
  const bunDir = path.join(OVERRIDES_DIR, "providers/bun");
  const tmpBun = path.join(bunDir, `bun.tmp.${process.pid}`);
  const stageOc = path.join(TMP_DIR, `stage-opencode-${process.pid}`);
  fs.mkdirSync(bunDir, { recursive: true });
  fs.mkdirSync(OVERRIDES_BIN_DIR, { recursive: true });
  fs.rmSync(stageOc, { recursive: true, force: true });
  fs.mkdirSync(stageOc, { recursive: true });

  try {
    const installed = readInstalledVersions();
    const bunBinDst = path.join(bunDir, "bun");
    if (!fs.existsSync(bunBinDst) || installed.bun !== bunVer) {
      emit({ type: "progress", id, step: `Downloading Bun ${bunVer} (for OpenCode)…`, pct: 5 });
      await downloadToFile(`${TERMUX_BASE}/${bunRec.Filename}`, bunDeb, { id, label: `Bun ${bunVer}` });
      emit({ type: "progress", id, step: `Unpacking Bun ${bunVer}…`, pct: 50 });
      const extractedBun = await extractDebArchive(bunDeb, (entry) =>
        entry === "data/data/com.termux/files/usr/bin/bun" ? tmpBun : null,
      );
      if (extractedBun.length === 0 || !fs.existsSync(tmpBun)) {
        throw new Error("bun binary missing from Termux .deb");
      }
      patchElfInPlace(tmpBun, { patchShell: true });
      fs.chmodSync(tmpBun, 0o755);
      fs.renameSync(tmpBun, bunBinDst);
      saveProviderVersion("bun", bunVer);
    }
    writeWrapper("bun", `${buildEnvPreamble()}\nexec "${bunBinDst}" "$@"\n`);

    emit({ type: "progress", id, step: `Downloading OpenCode ${ocVer}…`, pct: 55 });
    await downloadToFile(`${TERMUX_BASE}/${ocRec.Filename}`, ocDeb, { id, label: `OpenCode ${ocVer}` });
    emit({ type: "progress", id, step: `Unpacking OpenCode ${ocVer}…`, pct: 90 });

    const prefix = "data/data/com.termux/files/usr/lib/opencode/";
    await extractDebArchive(ocDeb, (entry) => {
      if (!entry.startsWith(prefix)) return null;
      const rel = entry.slice(prefix.length);
      if (!rel || rel.includes("..") || rel.includes("/")) return null;
      if (rel.endsWith(".dll") || rel.endsWith(".dylib") || rel.startsWith("bun-app-archive-")) return null;
      return path.join(stageOc, rel);
    });

    // Patch JS paths and Android ARM64 native addons in place
    for (const name of fs.readdirSync(stageOc)) {
      const p = path.join(stageOc, name);
      if (!fs.lstatSync(p).isFile()) continue;
      if (name.endsWith(".so") || name.endsWith(".node") || name.startsWith("opencode-pty-")) {
        if (!isElf64Aarch64(p)) {
          fs.rmSync(p, { force: true });
          continue;
        }
        const needed = readElfNeeded(p);
        if (needed.some((d) => d.includes(".so.6") || d.includes("libpthread"))) {
          fs.rmSync(p, { force: true });
          continue;
        }
        patchElfInPlace(p, { patchShell: name.startsWith("opencode-pty-") });
        fs.chmodSync(p, 0o755);
      } else if (name.endsWith(".js")) {
        let text = fs.readFileSync(p, "utf8");
        text = text.replaceAll('"/data/data/com.termux/files/usr/lib/opencode/chunk-', '"./chunk-');
        text = text.replace(
          /"\/data\/data\/com\.termux\/files\/usr\/lib\/opencode\/([^"]+)"/g,
          '(new URL("./$1",import.meta.url).pathname)',
        );
        text = text.replace("#!/data/data/com.termux/files/usr/bin/env bun", "#!/usr/bin/env bun");
        fs.writeFileSync(p, text, "utf8");
      }
    }

    if (!fs.existsSync(path.join(stageOc, "index.js"))) {
      throw new Error("OpenCode archive missing index.js");
    }
    const target = path.join(OVERRIDES_DIR, "providers/opencode");
    replaceDirAtomic(stageOc, target);

    writeWrapper(
      "opencode",
      [
        buildEnvPreamble(),
        `export OPENCODE_DISABLE_AUTOUPDATE=1`,
        `[ -z "$OPENCODE_PTY_SOCKET_DIR" ] && [ -n "$TMPDIR" ] && export OPENCODE_PTY_SOCKET_DIR="$TMPDIR"`,
        `exec "${bunBinDst}" --smol --no-install --no-env-file --no-warnings "--config=${path.join(target, "bunfig.toml")}" "--user-agent=opencode/latest/${ocVer}/cli" "${path.join(target, "index.js")}" "$@"`,
        "",
      ].join("\n"),
    );
    saveProviderVersion("opencode", ocVer);
    emit({ type: "done", id, version: ocVer });
    return ocVer;
  } finally {
    fs.rmSync(bunDeb, { force: true });
    fs.rmSync(ocDeb, { force: true });
    fs.rmSync(tmpBun, { force: true });
    fs.rmSync(stageOc, { recursive: true, force: true });
  }
}

async function installAgy() {
  const id = "agy";
  emit({ type: "progress", id, step: "Checking Antigravity (agy) manifest…", pct: 2 });
  const manifest = await fetchJson(AGY_MANIFEST_URL);
  const ver = String(manifest.version || "latest").trim();
  const tgzUrl = manifest.url;
  const expectedSha512 = manifest.sha512 || "";
  if (!tgzUrl) throw new Error("Antigravity manifest missing url");

  const tgz = path.join(TMP_DIR, `agy-${process.pid}.tar.gz`);
  const tmpBin = path.join(OVERRIDES_BIN_DIR, `agy.tmp.${process.pid}`);
  fs.mkdirSync(OVERRIDES_BIN_DIR, { recursive: true });
  try {
    emit({ type: "progress", id, step: `Downloading Antigravity ${ver}…`, pct: 5 });
    const actualSha512 = await downloadToFile(tgzUrl, tgz, {
      id,
      label: `Antigravity ${ver}`,
      computeSha512: Boolean(expectedSha512),
    });
    if (expectedSha512 && actualSha512 !== expectedSha512) {
      throw new Error("Antigravity SHA-512 checksum mismatch");
    }
    emit({ type: "progress", id, step: `Unpacking Antigravity ${ver}…`, pct: 95 });
    const extracted = await extractTarGzFile(tgz, (entry) => {
      if (entry === "antigravity" || entry === "bin/agy" || entry === "agy") return tmpBin;
      return null;
    });
    if (extracted.length === 0 || !fs.existsSync(tmpBin)) {
      throw new Error("Antigravity archive missing binary");
    }
    fs.chmodSync(tmpBin, 0o755);
    const dst = path.join(OVERRIDES_BIN_DIR, "agy");
    fs.renameSync(tmpBin, dst);
    saveProviderVersion("agy", ver);
    emit({ type: "done", id, version: ver });
    return ver;
  } finally {
    fs.rmSync(tgz, { force: true });
    fs.rmSync(tmpBin, { force: true });
  }
}

async function installAntigravitly() {
  const id = "antigravitly";
  const stage = path.join(TMP_DIR, `stage-antigravitly-${process.pid}`);
  const tgz = path.join(TMP_DIR, `antigravitly-${process.pid}.tar.gz`);
  fs.rmSync(stage, { recursive: true, force: true });
  fs.mkdirSync(stage, { recursive: true });
  try {
    emit({ type: "progress", id, step: "Downloading Antigravitly plugin…", pct: 15 });
    await downloadToFile(GITHUB_ANTIGRAVITLY_TARBALL_URL, tgz, { id, label: "Antigravitly" });
    emit({ type: "progress", id, step: "Extracting Antigravitly plugin…", pct: 85 });
    await extractTarGzFile(tgz, (entry) => {
      const idx = entry.indexOf("/");
      const rel = idx >= 0 ? entry.slice(idx + 1) : entry;
      if (!rel || rel.includes("..")) return null;
      return path.join(stage, rel);
    });
    if (!fs.existsSync(path.join(stage, "paseo-plugin.json"))) {
      throw new Error("Antigravitly archive missing paseo-plugin.json");
    }
    const ver = String(readJsonSafe(path.join(stage, "package.json")).version || "latest").trim();
    const target = path.join(OVERRIDES_DIR, "plugins/antigravitly");
    replaceDirAtomic(stage, target);
    saveProviderVersion("antigravitly", ver);
    emit({ type: "done", id, version: ver });
    return ver;
  } finally {
    fs.rmSync(tgz, { force: true });
    fs.rmSync(stage, { recursive: true, force: true });
  }
}

function runSubprocess(cmd, args, opts = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { stdio: ["ignore", "pipe", "pipe"], ...opts });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => {
      if (stdout.length < 4000) stdout += d.toString("utf8");
    });
    child.stderr.on("data", (d) => {
      if (stderr.length < 4000) stderr += d.toString("utf8");
    });
    child.on("error", reject);
    child.on("close", (code) => resolve({ code, stdout, stderr }));
  });
}

function syncLocalVoiceDaemonLinks(installed) {
  if (!DAEMON_DIR) return;
  const daemonNm = path.join(DAEMON_DIR, "node_modules");
  if (!fs.existsSync(daemonNm)) return;
  for (const pkg of ["sherpa-onnx-node", "sherpa-onnx-android-arm64"]) {
    const linkPath = path.join(daemonNm, pkg);
    const targetPath = path.join(OVERRIDES_DIR, "node_modules", pkg);
    try {
      fs.rmSync(linkPath, { recursive: true, force: true });
    } catch {}
    if (installed && fs.existsSync(targetPath)) {
      try {
        fs.symlinkSync(targetPath, linkPath);
      } catch {}
    }
  }
}

async function installLocalVoice() {
  const id = "local-voice";
  const bundledAddon = path.join(DAEMON_DIR, "native/sherpa-onnx-android-arm64/sherpa-onnx.node");
  if (!DAEMON_DIR || !fs.existsSync(bundledAddon)) {
    throw new Error("Bundled Android sherpa-onnx.node bridge missing — update Paseolly APK first");
  }

  const bz2Path = path.join(TMP_DIR, `sherpa-termux-${process.pid}.tar.bz2`);
  const nodeTgz = path.join(TMP_DIR, `sherpa-node-${process.pid}.tgz`);
  const extractDir = path.join(TMP_DIR, `sherpa-extract-${process.pid}`);
  const stageNative = path.join(TMP_DIR, `stage-sherpa-native-${process.pid}`);
  const stageJs = path.join(TMP_DIR, `stage-sherpa-js-${process.pid}`);

  for (const p of [extractDir, stageNative, stageJs]) {
    fs.rmSync(p, { recursive: true, force: true });
    fs.mkdirSync(p, { recursive: true });
  }

  try {
    emit({ type: "progress", id, step: `Downloading Local Voice ${SHERPA_ONNX_VERSION} (~24 MB)…`, pct: 5 });
    await downloadToFile(SHERPA_TERMUX_URL, bz2Path, { id, label: `Local Voice ${SHERPA_ONNX_VERSION}` });

    emit({ type: "progress", id, step: "Unpacking ONNX & sherpa-onnx libraries…", pct: 55 });
    const tarBin = fs.existsSync("/system/bin/tar") ? "/system/bin/tar" : "tar";
    const tarRes = await runSubprocess(tarBin, ["-xjf", bz2Path, "-C", extractDir]);
    if (tarRes.code !== 0) {
      throw new Error(`tar -xjf failed (${tarRes.code}): ${(tarRes.stderr || tarRes.stdout).slice(0, 200)}`);
    }

    const topEntries = fs.readdirSync(extractDir);
    const rootDir =
      topEntries.length === 1 && fs.statSync(path.join(extractDir, topEntries[0])).isDirectory()
        ? path.join(extractDir, topEntries[0])
        : extractDir;
    const extractedLibDir = path.join(rootDir, "lib");

    const requiredLibs = ["libonnxruntime.so", "libsherpa-onnx-c-api.so"];
    const optionalLibs = ["libsherpa-onnx-cxx-api.so"];
    for (const libName of [...requiredLibs, ...optionalLibs]) {
      const src = path.join(extractedLibDir, libName);
      if (!fs.existsSync(src)) {
        if (requiredLibs.includes(libName)) {
          throw new Error(`sherpa-onnx archive missing lib/${libName}`);
        }
        continue;
      }
      const dst = path.join(stageNative, libName);
      fs.copyFileSync(fs.realpathSync(src), dst);
      patchElfInPlace(dst, { patchShell: false });
      fs.chmodSync(dst, 0o755);
    }

    fs.copyFileSync(bundledAddon, path.join(stageNative, "sherpa-onnx.node"));
    fs.chmodSync(path.join(stageNative, "sherpa-onnx.node"), 0o755);
    fs.writeFileSync(
      path.join(stageNative, "package.json"),
      JSON.stringify(
        {
          name: "sherpa-onnx-android-arm64",
          version: SHERPA_ONNX_VERSION,
          main: "sherpa-onnx.node",
        },
        null,
        2,
      ) + "\n",
      "utf8",
    );

    emit({ type: "progress", id, step: "Downloading sherpa-onnx-node JS wrapper…", pct: 64 });
    await downloadToFile(SHERPA_NODE_TGZ_URL, nodeTgz, { id, label: "sherpa-onnx-node" });
    await extractTarGzFile(nodeTgz, (entry) => {
      const rel = entry.startsWith("package/") ? entry.slice("package/".length) : entry;
      if (!rel || rel.includes("..") || rel.endsWith(".d.ts")) return null;
      return path.join(stageJs, rel);
    });
    if (!fs.existsSync(path.join(stageJs, "package.json"))) {
      throw new Error("sherpa-onnx-node archive missing package.json");
    }

    const nmDir = path.join(OVERRIDES_DIR, "node_modules");
    const targetNative = path.join(nmDir, "sherpa-onnx-android-arm64");
    const targetJs = path.join(nmDir, "sherpa-onnx-node");
    replaceDirAtomic(stageNative, targetNative);
    replaceDirAtomic(stageJs, targetJs);
    syncLocalVoiceDaemonLinks(true);
    // Clean up any stale non-Bionic ffmpeg override so core libffmpeg_bin.so is always used.
    fs.rmSync(path.join(OVERRIDES_BIN_DIR, "ffmpeg"), { force: true });

    emit({ type: "progress", id, step: "Verifying native sherpa-onnx runtime…", pct: 95 });
    const verifyEnv = {
      ...process.env,
      NODE_PATH: nmDir,
      LD_LIBRARY_PATH: LIB_DIR ? `${targetNative}:${LIB_DIR}` : targetNative,
    };
    const check = await runSubprocess(
      getNodeBinary(),
      [
        "-e",
        'const s=require("sherpa-onnx-node"); if(typeof s.OfflineTts!=="function"||typeof s.OfflineRecognizer!=="function"||typeof s.Vad!=="function"){process.exit(2);} console.log(s.version||"ok");',
      ],
      { env: verifyEnv },
    );
    if (check.code !== 0) {
      throw new Error(`Native sherpa-onnx load check failed (${check.code}): ${(check.stderr || check.stdout).slice(0, 220)}`);
    }

    const verifiedVer = check.stdout.trim() || SHERPA_ONNX_VERSION;
    saveProviderVersion(id, verifiedVer);
    emit({ type: "done", id, version: verifiedVer });
    return verifiedVer;
  } finally {
    fs.rmSync(bz2Path, { force: true });
    fs.rmSync(nodeTgz, { force: true });
    fs.rmSync(extractDir, { recursive: true, force: true });
    fs.rmSync(stageNative, { recursive: true, force: true });
    fs.rmSync(stageJs, { recursive: true, force: true });
  }
}

function removeLocalVoice() {
  const id = "local-voice";
  syncLocalVoiceDaemonLinks(false);
  fs.rmSync(path.join(OVERRIDES_DIR, "node_modules/sherpa-onnx-android-arm64"), { recursive: true, force: true });
  fs.rmSync(path.join(OVERRIDES_DIR, "node_modules/sherpa-onnx-node"), { recursive: true, force: true });
  fs.rmSync(path.join(OVERRIDES_BIN_DIR, "ffmpeg"), { force: true });
  const cur = readInstalledVersions();
  delete cur[id];
  writeJsonAtomic(VERSIONS_FILE, cur);
  emit({ type: "done", id, removed: true });
}

const INSTALLERS = {
  gem: installGem,
  claude: installClaude,
  pi: installPi,
  opencode: installOpenCode,
  codex: installCodex,
  agy: installAgy,
  antigravitly: installAntigravitly,
  "local-voice": installLocalVoice,
};

async function checkLatestVersions() {
  const status = getStatusSnapshot();
  const [termuxIdx, agyManifest, piMeta, gemPkg, antigravitlyPkg] = await Promise.all([
    loadTermuxIndex().catch(() => new Map()),
    fetchJson(AGY_MANIFEST_URL).catch(() => ({})),
    fetchJson(NPM_PI_LATEST_URL).catch(() => ({})),
    fetchJson(GITHUB_GEM_PKG_URL).catch(() => ({})),
    fetchJson(GITHUB_ANTIGRAVITLY_PKG_URL).catch(() => ({})),
  ]);

  const latest = {
    claude: CLAUDE_CODE_VERSION,
    codex: String(termuxIdx.get("codex")?.Version || "").split("-")[0],
    opencode: String(termuxIdx.get("opencode")?.Version || "").split("-")[0],
    agy: String(agyManifest.version || "").trim(),
    pi: String(piMeta.version || "").trim(),
    gem: String(gemPkg.version || "").trim(),
    antigravitly: String(antigravitlyPkg.version || "").trim(),
  };

  const outdated = [];
  for (const id of [...ALL_PROVIDER_IDS, "antigravitly"]) {
    const cur = status.providers[id];
    const lat = latest[id] || "";
    if (!cur?.installed || (lat && cur.version !== lat)) {
      outdated.push(id);
    }
  }

  return {
    providers: status.providers,
    missing: status.missing,
    latest,
    outdated,
  };
}

async function runInstallList(ids) {
  const installed = [];
  const failed = [];
  for (const id of ids) {
    const fn = INSTALLERS[id];
    if (!fn) continue;
    try {
      const ver = await fn();
      installed.push({ id, version: ver });
    } catch (err) {
      const msg = err?.message || String(err);
      emit({ type: "error", id, error: msg });
      failed.push({ id, error: msg });
    }
  }
  emit({ type: "summary", installed, failed });
  if (failed.length > 0 && installed.length === 0) {
    process.exitCode = 1;
  }
}

async function main() {
  const [cmd, ...rest] = process.argv.slice(2);
  fs.mkdirSync(OVERRIDES_DIR, { recursive: true });
  fs.mkdirSync(OVERRIDES_BIN_DIR, { recursive: true });
  fs.mkdirSync(TMP_DIR, { recursive: true });

  if (cmd === "status") {
    emit(getStatusSnapshot());
    return;
  }
  if (cmd === "check") {
    emit(await checkLatestVersions());
    return;
  }
  if (cmd === "install-missing") {
    const { missing } = getStatusSnapshot();
    if (missing.length === 0) {
      emit({ type: "summary", installed: [], failed: [] });
      return;
    }
    await runInstallList(missing);
    return;
  }
  if (cmd === "update-all") {
    const { outdated } = await checkLatestVersions();
    if (outdated.length === 0) {
      emit({ type: "summary", installed: [], failed: [] });
      return;
    }
    await runInstallList(outdated);
    return;
  }
  if (cmd === "install") {
    const targets = rest.length > 0 ? rest : ALL_PROVIDER_IDS;
    await runInstallList(targets);
    return;
  }
  if (cmd === "remove") {
    const target = rest[0] || "";
    if (target === "local-voice") {
      removeLocalVoice();
      return;
    }
    console.error(`Unsupported remove target: ${target}`);
    process.exit(2);
  }
  console.error("Usage: manage-providers.mjs <status|check|install-missing|update-all|install [ids...]|remove local-voice>");
  process.exit(2);
}

main().catch((err) => {
  emit({ type: "fatal", error: err?.message || String(err) });
  process.exit(1);
});
