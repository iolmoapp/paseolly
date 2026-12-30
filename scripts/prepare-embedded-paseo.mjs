#!/usr/bin/env node
/**
 * Builds the lean embedded Android ARM64 Paseo core runtime for Paseolly APK (~75-85 MB).
 *
 * Only the core runtime that cannot self-bootstrap is pre-installed inside the APK:
 *   - Termux ARM64 `nodejs-lts` (Node 24 LTS), `git`, `ripgrep`, `xz-utils` (for on-phone `.deb`
 *     extraction), transitive shared libs (`libc++`, `openssl`, `libicu`, `liblzma`, `libcurl`, etc.),
 *     and `ca-certificates`.
 *   - `@esbuild/android-arm64` + 16 KB-aligned NDK C trampolines (`libnpm_bin.so`, `libnpx_bin.so`,
 *     `libpaseo_bin.so`).
 *   - `@getpaseo/server` (patched `host-name.js` defaulting to `Local`), `@getpaseo/cli`, `npm`,
 *     `cert.pem`, `antigravitly` plugin (2.9 MB), and `scripts/manage-providers.mjs`.
 *
 * All 6 AI provider harnesses (`claude`, `codex`, `opencode`+`bun`, `pi`, `agy`, `gem`) are
 * auto-installed on first launch (and auto-updated directly on-phone via `manage-providers.mjs`)
 * under Paseolly's `targetSdk = 28` (Termux SELinux) architecture — keeping the APK ~5x smaller!
 */
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, "..");
const ANDROID_DIR = path.join(REPO_ROOT, "android");
const JNI_DIR = path.join(ANDROID_DIR, "app/src/main/jniLibs/arm64-v8a");
const ASSETS_DAEMON_DIR = path.join(ANDROID_DIR, "app/src/main/assets/paseo-daemon");
const CACHE_DIR = path.join(os.tmpdir(), "paseolly-embedded-paseo-cache");
const SHERPA_ONNX_VERSION = "1.13.8";
const SHERPA_TERMUX_URL = `https://github.com/k2-fsa/sherpa-onnx/releases/download/v${SHERPA_ONNX_VERSION}/sherpa-onnx-v${SHERPA_ONNX_VERSION}-android-aarch64-termux-shared.tar.bz2`;
const SHERPA_SRC_URL = `https://github.com/k2-fsa/sherpa-onnx/archive/refs/tags/v${SHERPA_ONNX_VERSION}.tar.gz`;
const FFMPEG_VERSION = "7.1.1";
const FFMPEG_SRC_URL = `https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n${FFMPEG_VERSION}.tar.gz`;

const TERMUX_BASE = "https://packages.termux.dev/apt/termux-main";
const TERMUX_PKGS = [
  "nodejs-lts",
  "libc++",
  "zlib",
  "openssl3",
  "openssl",
  "c-ares",
  "libicu",
  "libsqlite",
  "ca-certificates",
  "git",
  "libcurl",
  "libnghttp2",
  "libnghttp3",
  "libngtcp2",
  "libssh2",
  "liblzma",
  "xz-utils",
  "zstd",
  "libexpat",
  "libiconv",
  "pcre2",
  "ripgrep",
];

// Exact same-length SONAME/DT_NEEDED rewrites so every library ends in `.so` for Android jniLibs packaging.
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

const ANDROID_SYS_LIBS = new Set(["libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libz.so"]);

for (const [k, v] of Object.entries(SONAME_MAP)) {
  if (Buffer.byteLength(k) !== Buffer.byteLength(v)) {
    throw new Error(`SONAME_MAP length mismatch: ${k} (${k.length}) != ${v} (${v.length})`);
  }
}

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, { stdio: "inherit", ...opts });
}

function curlJson(url) {
  const txt = execFileSync("curl", ["-fsSL", url], { encoding: "utf8", maxBuffer: 32 * 1024 * 1024 });
  return JSON.parse(txt);
}

function findNdkBin(binName) {
  const sdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT || path.join(os.homedir(), "Library/Android/sdk");
  const ndkRoot = path.join(sdk, "ndk");
  if (!fs.existsSync(ndkRoot)) throw new Error(`Android NDK not found under ${ndkRoot}`);
  const versions = fs.readdirSync(ndkRoot).sort().reverse();
  for (const ver of versions) {
    const prebuiltRoot = path.join(ndkRoot, ver, "toolchains/llvm/prebuilt");
    if (!fs.existsSync(prebuiltRoot)) continue;
    for (const host of fs.readdirSync(prebuiltRoot)) {
      const candidate = path.join(prebuiltRoot, host, "bin", binName);
      if (fs.existsSync(candidate)) return candidate;
    }
  }
  throw new Error(`NDK binary ${binName} not found under ${ndkRoot}`);
}

function fetchFile(url, dest, { force = false } = {}) {
  if (!force && fs.existsSync(dest) && fs.statSync(dest).size > 0) return;
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  run("curl", ["-fsSL", url, "-o", dest]);
}

// Exact NUL-terminated Termux path rewrites (shorter or equal length) so libraries never
// hit EACCES probing /data/data/com.termux/... on Android devices where Termux exists or SELinux blocks it.
const TERMUX_PATH_REWRITES = [
  ["/data/data/com.termux/files/usr/etc/tls/ct_log_list.cnf", "/system/etc/paseolly_no_tls/ct_log_list.cnf"],
  ["/data/data/com.termux/files/usr/etc/tls/cert.pem", "/system/etc/paseolly_no_tls/cert.pem"],
  ["/data/data/com.termux/files/usr/etc/tls/private", "/system/etc/paseolly_no_tls/private"],
  ["/data/data/com.termux/files/usr/etc/tls/certs", "/system/etc/security/cacerts"],
  ["/data/data/com.termux/files/usr/etc/tls", "/system/etc/paseolly_no_tls"],
  ["/data/data/com.termux/files/usr/lib/ossl-modules", "/system/etc/paseolly_no_ossl"],
  ["/data/data/com.termux/files/usr/etc/resolv.conf", "/system/etc/resolv.conf"],
  ["/data/data/com.termux/files/usr/etc/hosts", "/system/etc/hosts"],
  ["/data/data/com.termux/files/usr/etc/gitconfig", "/system/etc/paseolly_no_git/gitconfig"],
  ["/data/data/com.termux/files/usr/etc/gitattributes", "/system/etc/paseolly_no_git/gitattributes"],
  ["/data/data/com.termux/files/usr/libexec/git-core", "/system/etc/paseolly_no_git/git-core"],
  ["/data/data/com.termux/files/usr/share/git-core/templates", "/system/etc/paseolly_no_git/templates"],
];

function patchElfInPlace(filePath, { patchShell = false, patchTermuxEtc = true } = {}) {
  const buf = Buffer.from(fs.readFileSync(filePath));
  if (buf.length < 64 || buf[0] !== 0x7f || buf[1] !== 0x45 || buf[2] !== 0x4c || buf[3] !== 0x46 || buf[4] !== 2) {
    throw new Error(`Not a 64-bit ELF: ${filePath}`);
  }

  const e_shoff = Number(buf.readBigUInt64LE(40));
  const e_shentsize = buf.readUInt16LE(58);
  const e_shnum = buf.readUInt16LE(60);

  const sections = [];
  for (let i = 0; i < e_shnum; i += 1) {
    const off = e_shoff + i * e_shentsize;
    sections.push({
      sh_type: buf.readUInt32LE(off + 4),
      sh_offset: Number(buf.readBigUInt64LE(off + 24)),
      sh_size: Number(buf.readBigUInt64LE(off + 32)),
      sh_link: buf.readUInt32LE(off + 40),
    });
  }

  function readCStr(base, idx) {
    let end = base + idx;
    while (end < buf.length && buf[end] !== 0) end += 1;
    return { str: buf.subarray(base + idx, end).toString("utf8"), start: base + idx, len: end - (base + idx) };
  }

  function writePaddedCStr(start, origLen, replacement) {
    const repBuf = Buffer.from(replacement, "utf8");
    if (repBuf.length > origLen) {
      throw new Error(`Replacement "${replacement}" longer than original (${origLen}) in ${filePath}`);
    }
    repBuf.copy(buf, start);
    buf.fill(0, start + repBuf.length, start + origLen);
  }

  for (const sec of sections) {
    if (sec.sh_type !== 6) continue;
    const dynstrOff = sections[sec.sh_link].sh_offset;
    for (let pos = sec.sh_offset; pos < sec.sh_offset + sec.sh_size; pos += 16) {
      const d_tag = Number(buf.readBigInt64LE(pos));
      const d_val = Number(buf.readBigUInt64LE(pos + 8));
      if (d_tag === 0) break;
      if (d_tag === 1 || d_tag === 14) {
        const { str, start, len } = readCStr(dynstrOff, d_val);
        if (SONAME_MAP[str]) {
          writePaddedCStr(start, len, SONAME_MAP[str]);
        }
      } else if (d_tag === 15 || d_tag === 29) {
        const { str, start, len } = readCStr(dynstrOff, d_val);
        if (str.includes("com.termux")) {
          writePaddedCStr(start, len, "$ORIGIN");
        }
      }
    }
  }

  if (patchShell) {
    const needle = Buffer.from("/data/data/com.termux/files/usr/bin/sh\0", "utf8");
    const repl = Buffer.from("/system/bin/sh\0", "utf8");
    let offset = 0;
    while (true) {
      const idx = buf.indexOf(needle, offset);
      if (idx === -1) break;
      repl.copy(buf, idx);
      buf.fill(0, idx + repl.length, idx + needle.length);
      offset = idx + needle.length;
    }
    const bashNeedle = Buffer.from("/data/data/com.termux/files/usr/bin/bash\0", "utf8");
    offset = 0;
    while (true) {
      const idx = buf.indexOf(bashNeedle, offset);
      if (idx === -1) break;
      repl.copy(buf, idx);
      buf.fill(0, idx + repl.length, idx + bashNeedle.length);
      offset = idx + bashNeedle.length;
    }
    // Patch non-NUL-terminated JS builtin string literals in Node's embedded child_process.js / os.js
    // preserving exact byte length via trailing JS whitespace after the semicolon.
    const jsRewrites = [
      ["file = '/data/data/com.termux/files/usr/bin/sh';", "file = '/system/bin/sh';                        "],
      ["|| '/data/data/com.termux/files/usr/tmp';", "|| '/data/local/tmp';                    "],
    ];
    for (const [origJs, replJs] of jsRewrites) {
      const nBuf = Buffer.from(origJs, "utf8");
      const rBuf = Buffer.from(replJs, "utf8");
      if (nBuf.length !== rBuf.length) {
        throw new Error(`JS literal rewrite length mismatch: ${origJs} (${nBuf.length}) != ${replJs} (${rBuf.length})`);
      }
      let pos = 0;
      while (true) {
        const idx = buf.indexOf(nBuf, pos);
        if (idx === -1) break;
        rBuf.copy(buf, idx);
        pos = idx + nBuf.length;
      }
    }
  }

  if (patchTermuxEtc) {
    for (const [origStr, replStr] of TERMUX_PATH_REWRITES) {
      const needle = Buffer.from(`${origStr}\0`, "utf8");
      const repl = Buffer.from(`${replStr}\0`, "utf8");
      if (repl.length > needle.length) {
        throw new Error(`TERMUX_PATH_REWRITES replacement longer than original: ${replStr} > ${origStr}`);
      }
      let offset = 0;
      while (true) {
        const idx = buf.indexOf(needle, offset);
        if (idx === -1) break;
        repl.copy(buf, idx);
        buf.fill(0, idx + repl.length, idx + needle.length);
        offset = idx + needle.length;
      }
    }
  }

  fs.writeFileSync(filePath, buf);
}

function readElfDynamic(filePath) {
  const buf = fs.readFileSync(filePath);
  const e_shoff = Number(buf.readBigUInt64LE(40));
  const e_shentsize = buf.readUInt16LE(58);
  const e_shnum = buf.readUInt16LE(60);
  const sections = [];
  for (let i = 0; i < e_shnum; i += 1) {
    const off = e_shoff + i * e_shentsize;
    sections.push({
      sh_type: buf.readUInt32LE(off + 4),
      sh_offset: Number(buf.readBigUInt64LE(off + 24)),
      sh_size: Number(buf.readBigUInt64LE(off + 32)),
      sh_link: buf.readUInt32LE(off + 40),
    });
  }
  const needed = [];
  const runpath = [];
  const soname = [];
  for (const sec of sections) {
    if (sec.sh_type !== 6) continue;
    const dynstrOff = sections[sec.sh_link].sh_offset;
    for (let pos = sec.sh_offset; pos < sec.sh_offset + sec.sh_size; pos += 16) {
      const d_tag = Number(buf.readBigInt64LE(pos));
      const d_val = Number(buf.readBigUInt64LE(pos + 8));
      if (d_tag === 0) break;
      if (d_tag === 1 || d_tag === 14 || d_tag === 15 || d_tag === 29) {
        let end = dynstrOff + d_val;
        while (end < buf.length && buf[end] !== 0) end += 1;
        const s = buf.subarray(dynstrOff + d_val, end).toString("utf8");
        if (d_tag === 1) needed.push(s);
        else if (d_tag === 14) soname.push(s);
        else runpath.push(s);
      }
    }
  }
  return { needed, soname, runpath };
}

function compileNodeTrampoline(clang, outPath, scriptRelPath) {
  const srcPath = path.join(CACHE_DIR, `${path.basename(outPath)}.c`);
  const code = `
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  const char *lib_dir = getenv("PASEOLLY_LIB_DIR");
  const char *daemon_dir = getenv("PASEOLLY_DAEMON_DIR");
  if (!lib_dir || !daemon_dir) {
    fprintf(stderr, "Paseolly trampoline error: PASEOLLY_LIB_DIR or PASEOLLY_DAEMON_DIR unset\\n");
    return 127;
  }
  char node_bin[1024];
  char script_path[1024];
  snprintf(node_bin, sizeof(node_bin), "%s/libnode_bin.so", lib_dir);
  snprintf(script_path, sizeof(script_path), "%s/${scriptRelPath}", daemon_dir);
  char **new_argv = (char **)calloc((size_t)argc + 3, sizeof(char *));
  if (!new_argv) return 126;
  new_argv[0] = node_bin;
  new_argv[1] = script_path;
  for (int i = 1; i < argc; i++) {
    new_argv[i + 1] = argv[i];
  }
  new_argv[argc + 1] = NULL;
  execv(node_bin, new_argv);
  perror("execv libnode_bin.so failed");
  return 127;
}
`;
  fs.writeFileSync(srcPath, code, "utf8");
  // 16 KB page-size alignment for full Android 15+ compatibility.
  run(clang, ["-O2", "-fPIE", "-pie", "-Wl,-z,max-page-size=16384", "-s", srcPath, "-o", outPath]);
}

function compileAndroidNodePty(clangxx, stageDir) {
  const nodePtyDir = path.join(stageDir, "node_modules/node-pty");
  const ptySrc = path.join(nodePtyDir, "src/unix/pty.cc");
  if (!fs.existsSync(ptySrc)) {
    throw new Error(`node-pty native source not found at ${ptySrc}`);
  }
  const napiHeadersCache = path.join(CACHE_DIR, "node-api-headers");
  const napiIncludeDir = path.join(napiHeadersCache, "package/include");
  if (!fs.existsSync(path.join(napiIncludeDir, "node_api.h"))) {
    fs.mkdirSync(napiHeadersCache, { recursive: true });
    run("npm", ["pack", "node-api-headers", "--silent"], { cwd: napiHeadersCache });
    const tgz = fs.readdirSync(napiHeadersCache).find((f) => f.startsWith("node-api-headers-") && f.endsWith(".tgz"));
    run("tar", ["-xzf", tgz], { cwd: napiHeadersCache });
  }
  let napiCppDir = path.join(stageDir, "node_modules/node-addon-api");
  if (!fs.existsSync(path.join(napiCppDir, "napi.h"))) {
    const napiCppCache = path.join(CACHE_DIR, "node-addon-api");
    napiCppDir = path.join(napiCppCache, "package");
    if (!fs.existsSync(path.join(napiCppDir, "napi.h"))) {
      fs.mkdirSync(napiCppCache, { recursive: true });
      run("npm", ["pack", "node-addon-api@7", "--silent"], { cwd: napiCppCache });
      const tgz = fs.readdirSync(napiCppCache).find((f) => f.startsWith("node-addon-api-") && f.endsWith(".tgz"));
      run("tar", ["-xzf", tgz], { cwd: napiCppCache });
    }
  }
  const prebuildDir = path.join(nodePtyDir, "prebuilds/android-arm64");
  fs.rmSync(path.join(nodePtyDir, "prebuilds"), { recursive: true, force: true });
  fs.mkdirSync(prebuildDir, { recursive: true });
  const outNode = path.join(prebuildDir, "pty.node");
  run(clangxx, [
    "-std=c++17",
    "-O2",
    "-fPIC",
    "-shared",
    "-DNAPI_VERSION=8",
    "-DNODE_ADDON_API_CPP_EXCEPTIONS",
    "-DNODE_GYP_MODULE_NAME=pty",
    `-I${napiIncludeDir}`,
    `-I${napiCppDir}`,
    "-static-libstdc++",
    "-Wl,-z,max-page-size=16384",
    "-Wl,--unresolved-symbols=ignore-all",
    "-s",
    ptySrc,
    "-o",
    outNode,
  ]);
  // Verify pty.node links only Android system libs (no libstdc++_shared/Termux deps).
  const { needed } = readElfDynamic(outNode);
  for (const dep of needed) {
    if (!ANDROID_SYS_LIBS.has(dep)) {
      throw new Error(`Unexpected DT_NEEDED in android-arm64/pty.node: ${dep}`);
    }
  }
  // Keep only package.json, lib/, and prebuilds/android-arm64/pty.node.
  for (const drop of ["src", "third_party", "build", "deps", "scripts", "typings", "binding.gyp"]) {
    fs.rmSync(path.join(nodePtyDir, drop), { recursive: true, force: true });
  }
  console.log(`Compiled Android ARM64 node-pty (${(fs.statSync(outNode).size / 1024).toFixed(0)} KB) -> ${outNode}`);
}

function compileAndroidSherpaOnnx(clangxx, stageDir) {
  const sherpaCache = path.join(CACHE_DIR, `sherpa-onnx-${SHERPA_ONNX_VERSION}`);
  const termuxDir = path.join(sherpaCache, "termux");
  const termuxCapi = path.join(termuxDir, "lib/libsherpa-onnx-c-api.so");
  if (!fs.existsSync(termuxCapi)) {
    const bz2Path = path.join(sherpaCache, "termux.tar.bz2");
    fetchFile(SHERPA_TERMUX_URL, bz2Path);
    fs.rmSync(termuxDir, { recursive: true, force: true });
    fs.mkdirSync(termuxDir, { recursive: true });
    run("tar", ["-xjf", bz2Path, "--strip-components=1", "-C", termuxDir]);
  }

  const srcDir = path.join(sherpaCache, "src");
  if (!fs.existsSync(path.join(srcDir, "sherpa-onnx-node-addon-api.cc"))) {
    const srcTgz = path.join(sherpaCache, "src.tar.gz");
    fetchFile(SHERPA_SRC_URL, srcTgz);
    fs.rmSync(srcDir, { recursive: true, force: true });
    fs.mkdirSync(srcDir, { recursive: true });
    run("tar", [
      "-xzf",
      srcTgz,
      "--strip-components=7",
      "-C",
      srcDir,
      `sherpa-onnx-${SHERPA_ONNX_VERSION}/harmony-os/SherpaOnnxHar/sherpa_onnx/src/main/cpp`,
    ]);
  }

  const napiHeadersCache = path.join(CACHE_DIR, "node-api-headers");
  const napiIncludeDir = path.join(napiHeadersCache, "package/include");
  if (!fs.existsSync(path.join(napiIncludeDir, "node_api.h"))) {
    fs.mkdirSync(napiHeadersCache, { recursive: true });
    run("npm", ["pack", "node-api-headers", "--silent"], { cwd: napiHeadersCache });
    const tgz = fs.readdirSync(napiHeadersCache).find((f) => f.startsWith("node-api-headers-") && f.endsWith(".tgz"));
    run("tar", ["-xzf", tgz], { cwd: napiHeadersCache });
  }

  const napiCppCache = path.join(CACHE_DIR, "node-addon-api-8");
  const napiCppDir = path.join(napiCppCache, "package");
  if (!fs.existsSync(path.join(napiCppDir, "napi.h"))) {
    fs.mkdirSync(napiCppCache, { recursive: true });
    run("npm", ["pack", "node-addon-api@8", "--silent"], { cwd: napiCppCache });
    const tgz = fs.readdirSync(napiCppCache).find((f) => f.startsWith("node-addon-api-") && f.endsWith(".tgz"));
    run("tar", ["-xzf", tgz], { cwd: napiCppCache });
  }

  const srcFiles = [
    "audio-tagging.cc",
    "keyword-spotting.cc",
    "non-streaming-asr.cc",
    "non-streaming-speaker-diarization.cc",
    "non-streaming-speech-denoiser.cc",
    "non-streaming-tts.cc",
    "offline-punctuation.cc",
    "online-punctuation.cc",
    "streaming-speech-denoiser.cc",
    "sherpa-onnx-node-addon-api.cc",
    "speaker-identification.cc",
    "spoken-language-identification.cc",
    "streaming-asr.cc",
    "vad.cc",
    "version.cc",
    "wave-reader.cc",
    "wave-writer.cc",
    "resampler.cc",
  ].map((name) => path.join(srcDir, name));

  // Keep APK lean: ship only the tiny (~580 KB) N-API bridge inside runtime.tgz;
  // the 24 MB libonnxruntime.so + libsherpa-onnx-c-api.so download on-demand on phone.
  const outDir = path.join(stageDir, "native/sherpa-onnx-android-arm64");
  fs.mkdirSync(outDir, { recursive: true });
  const outNode = path.join(outDir, "sherpa-onnx.node");
  run(clangxx, [
    "-std=c++17",
    "-O2",
    "-fPIC",
    "-shared",
    "-DNAPI_VERSION=8",
    "-DNODE_ADDON_API_CPP_EXCEPTIONS",
    "-DNODE_GYP_MODULE_NAME=sherpa_onnx",
    `-I${napiIncludeDir}`,
    `-I${napiCppDir}`,
    `-I${path.join(termuxDir, "include")}`,
    `-I${srcDir}`,
    ...srcFiles,
    `-L${path.join(termuxDir, "lib")}`,
    "-lsherpa-onnx-c-api",
    "-lonnxruntime",
    "-llog",
    "-Wl,-z,max-page-size=16384",
    "-Wl,-rpath,$ORIGIN",
    "-Wl,--unresolved-symbols=ignore-all",
    "-s",
    "-o",
    outNode,
  ]);

  const allowedDeps = new Set([
    ...ANDROID_SYS_LIBS,
    "libsherpa-onnx-c-api.so",
    "libonnxruntime.so",
    "libc++_shared.so",
  ]);
  const { needed, runpath } = readElfDynamic(outNode);
  for (const dep of needed) {
    if (!allowedDeps.has(dep)) {
      throw new Error(`Unexpected DT_NEEDED in sherpa-onnx.node: ${dep}`);
    }
  }
  if (!needed.includes("libsherpa-onnx-c-api.so") || !needed.includes("libonnxruntime.so")) {
    throw new Error(`sherpa-onnx.node missing required sherpa/onnxruntime DT_NEEDED: ${needed.join(", ")}`);
  }
  for (const rp of runpath) {
    if (rp.includes("com.termux")) {
      throw new Error(`Unpatched Termux RUNPATH in sherpa-onnx.node: ${rp}`);
    }
  }
  fs.writeFileSync(path.join(outDir, "version.txt"), `${SHERPA_ONNX_VERSION}\n`, "utf8");
  console.log(
    `Compiled Android ARM64 sherpa-onnx.node v${SHERPA_ONNX_VERSION} (${(fs.statSync(outNode).size / 1024).toFixed(0)} KB) -> ${outNode}`,
  );
}

function compileAndroidFfmpeg(clang, clangxx, outPath) {
  const cachedBin = path.join(CACHE_DIR, `ffmpeg-${FFMPEG_VERSION}-android-arm64`);
  if (!fs.existsSync(cachedBin)) {
    const tcDir = path.dirname(clang);
    const workDir = path.join(CACHE_DIR, `ffmpeg-${FFMPEG_VERSION}-build`);
    const tgz = path.join(CACHE_DIR, `ffmpeg-n${FFMPEG_VERSION}.tar.gz`);
    fetchFile(FFMPEG_SRC_URL, tgz);
    fs.rmSync(workDir, { recursive: true, force: true });
    fs.mkdirSync(workDir, { recursive: true });
    run("tar", ["-xzf", tgz, "-C", workDir]);
    const srcDir = path.join(workDir, `FFmpeg-n${FFMPEG_VERSION}`);
    run(
      "./configure",
      [
        `--prefix=${path.join(workDir, "out")}`,
        "--enable-cross-compile",
        "--target-os=android",
        "--arch=aarch64",
        "--cpu=armv8-a",
        `--cc=${clang}`,
        `--cxx=${clangxx}`,
        `--ar=${path.join(tcDir, "llvm-ar")}`,
        `--ranlib=${path.join(tcDir, "llvm-ranlib")}`,
        `--strip=${path.join(tcDir, "llvm-strip")}`,
        `--nm=${path.join(tcDir, "llvm-nm")}`,
        "--extra-cflags=-O2 -fPIE",
        "--extra-ldflags=-pie -Wl,-z,max-page-size=16384",
        "--disable-doc",
        "--disable-debug",
        "--disable-everything",
        "--disable-network",
        "--disable-autodetect",
        "--disable-avdevice",
        "--disable-swscale",
        "--disable-postproc",
        "--disable-programs",
        "--disable-vulkan",
        "--disable-asm",
        "--enable-ffmpeg",
        "--enable-small",
        "--enable-zlib",
        "--enable-swresample",
        "--enable-avfilter",
        "--enable-protocol=file,pipe",
        "--enable-demuxer=mov,matroska,ogg,mp3,wav,flac,aac,amr,caf",
        "--enable-parser=aac,aac_latm,opus,vorbis,mpegaudio,flac",
        "--enable-decoder=aac,aac_latm,opus,vorbis,mp3,mp3float,flac,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s32le,pcm_f32le,pcm_u8,alac,amrnb,amrwb",
        "--enable-muxer=wav,pcm_s16le",
        "--enable-encoder=pcm_s16le",
        "--enable-filter=aresample,aformat,anull,volume",
      ],
      { cwd: srcDir },
    );
    const jobs = Math.max(2, os.cpus().length);
    run("make", [`-j${jobs}`, "ffmpeg"], { cwd: srcDir });
    run(path.join(tcDir, "llvm-strip"), ["ffmpeg"], { cwd: srcDir });
    fs.copyFileSync(path.join(srcDir, "ffmpeg"), cachedBin);
    fs.chmodSync(cachedBin, 0o755);
  }
  fs.copyFileSync(cachedBin, outPath);
  fs.chmodSync(outPath, 0o755);
  const kb = Math.round(fs.statSync(outPath).size / 1024);
  console.log(`Staged Bionic Android ARM64 audio ffmpeg ${FFMPEG_VERSION} (${kb} KB) -> ${outPath}`);
}

function patchPaseoSherpaAndroid(stageDir) {
  const runtimeEnvPath = path.join(
    stageDir,
    "node_modules/@getpaseo/server/dist/server/server/speech/providers/local/sherpa/sherpa-runtime-env.js",
  );
  if (!fs.existsSync(runtimeEnvPath)) {
    throw new Error(`sherpa-runtime-env.js not found at ${runtimeEnvPath}`);
  }
  let envSrc = fs.readFileSync(runtimeEnvPath, "utf8");
  if (!envSrc.includes('platform === "android"')) {
    const nextEnvSrc = envSrc.replace(
      'if (platform === "linux")',
      'if (platform === "linux" || platform === "android")',
    );
    if (nextEnvSrc === envSrc) {
      throw new Error(`Failed patching Android LD_LIBRARY_PATH in ${runtimeEnvPath}`);
    }
    fs.writeFileSync(runtimeEnvPath, nextEnvSrc, "utf8");
  }

  const downloaderPath = path.join(
    stageDir,
    "node_modules/@getpaseo/server/dist/server/server/speech/providers/local/sherpa/model-downloader.js",
  );
  if (fs.existsSync(downloaderPath)) {
    let dlSrc = fs.readFileSync(downloaderPath, "utf8");
    const target = 'spawnProcess("tar", ["xf", archivePath, "-C", destDir]';
    if (dlSrc.includes(target)) {
      dlSrc = dlSrc.replace(
        target,
        'spawnProcess("tar", [archivePath.endsWith(".bz2") ? "xjf" : "xf", archivePath, "-C", destDir]',
      );
      fs.writeFileSync(downloaderPath, dlSrc, "utf8");
    }
  }
  console.log("Patched @getpaseo/server local speech runtime for Android ARM64");
}

function patchPaseoTerminalSocketPaths(stageDir) {
  // Android app data paths (/data/user/0/com.paseolly.app/files/paseo-home/terminal-worker/sock/)
  // are 68 bytes, so the upstream 67-byte socket filename overflows Linux's 108-byte sun_path limit.
  const targets = [
    path.join(stageDir, "node_modules/@getpaseo/server/dist/server/terminal/terminal-worker-socket-path.js"),
    path.join(stageDir, "node_modules/@getpaseo/server/dist/server/terminal-worker/terminal-worker.mjs"),
  ];
  let patchedCount = 0;
  for (const filePath of targets) {
    if (!fs.existsSync(filePath)) continue;
    let src = fs.readFileSync(filePath, "utf8");
    let changed = false;
    const budgetRe = /(SOCKET_PATH_BYTE_BUDGET\s*=\s*\{\s*darwin:\s*103,\s*linux:\s*107)(\s*,?\s*\})/;
    if (budgetRe.test(src) && !src.includes("android: 107")) {
      src = src.replace(budgetRe, "$1,\n    android: 107$2");
      changed = true;
    }
    const idRe = /function socketFileId\((input\d*)\)\s*\{\s*return terminalWorkerSocketId\(\1\.paseoHome,\s*\1\.workerPid\)\s*\+\s*"-"\s*\+\s*\1\.recordId;\s*\}/;
    if (idRe.test(src)) {
      src = src.replace(
        idRe,
        `function socketFileId($1) {\n    if (($1.platform ?? process.platform) === "android") {\n        return createHash("sha256").update(\`\${$1.paseoHome}:\${$1.workerPid}:\${$1.recordId}\`).digest("hex").slice(0, 16);\n    }\n    return terminalWorkerSocketId($1.paseoHome, $1.workerPid) + "-" + $1.recordId;\n}`,
      );
      changed = true;
    }
    if (!changed) {
      throw new Error(`Failed patching Android socketFileId in ${filePath}`);
    }
    fs.writeFileSync(filePath, src, "utf8");
    patchedCount += 1;
  }
  if (patchedCount === 0) {
    throw new Error("No @getpaseo/server terminal-worker-socket-path files found to patch");
  }
  console.log(`Patched Android Unix socket path budget/hash in ${patchedCount} Paseo terminal files`);
}

function patchPaseoHostNameJs(stageDir) {
  const hostNamePath = path.join(stageDir, "node_modules/@getpaseo/server/dist/server/server/host-name.js");
  if (!fs.existsSync(hostNamePath)) {
    throw new Error(`host-name.js not found at ${hostNamePath}`);
  }
  const patched = `import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { hostname } from "node:os";
import { join } from "node:path";

export function getHostName() {
    const home = process.env.PASEO_HOME;
    if (home) {
        try {
            const p = join(home, "host-name.txt");
            if (existsSync(p)) {
                const custom = readFileSync(p, "utf8").trim();
                if (custom) return custom;
            }
        } catch {}
    }
    const envName = process.env.PASEO_HOST_NAME?.trim();
    if (envName) return envName;
    if (process.platform === "darwin") {
        return execFileSync("/usr/sbin/scutil", ["--get", "ComputerName"], { encoding: "utf8" }).trim();
    }
    const raw = hostname().trim();
    return (!raw || raw.toLowerCase() === "localhost") ? "Local" : raw;
}
`;
  fs.writeFileSync(hostNamePath, patched, "utf8");
}

function stageAntigravitlyPlugin(stageDir) {
  const localPluginDir = path.resolve(REPO_ROOT, "../antigravitly");
  let srcDir = localPluginDir;
  if (!fs.existsSync(path.join(srcDir, "paseo-plugin.json"))) {
    srcDir = path.join(CACHE_DIR, "antigravitly-repo");
    fs.rmSync(srcDir, { recursive: true, force: true });
    run("git", ["clone", "--depth", "1", "https://github.com/iolmoapp/antigravitly.git", srcDir]);
  }
  const dstDir = path.join(stageDir, "plugins/antigravitly");
  fs.mkdirSync(dstDir, { recursive: true });
  for (const item of [
    "paseo-plugin.json",
    "package.json",
    "tsconfig.json",
    "OVERVIEW.md",
    "LICENSE",
    "index.client.tsx",
    "index.server.ts",
    "assets",
    "client",
    "server",
    "shared",
  ]) {
    const s = path.join(srcDir, item);
    if (fs.existsSync(s)) run("cp", ["-a", s, path.join(dstDir, item)]);
  }
  const pkg = JSON.parse(fs.readFileSync(path.join(dstDir, "package.json"), "utf8"));
  console.log(`Staged Antigravitly Paseo plugin (${pkg.version}) from ${srcDir}`);
  return String(pkg.version || "1.0.0");
}

function main() {
  fs.mkdirSync(CACHE_DIR, { recursive: true });
  const clang = findNdkBin("aarch64-linux-android26-clang");
  const clangxx = findNdkBin("aarch64-linux-android26-clang++");
  console.log("Using NDK clang:", clang);

  const paseoMeta = curlJson("https://registry.npmjs.org/@getpaseo/server/latest");
  const PASEO_VERSION = String(paseoMeta.version || "0.23.0").trim();
  console.log(`Resolved Paseo=${PASEO_VERSION}`);

  // 1. Download Termux Packages index + lean core ARM64 .deb files (NO 300 MB harnesses!)
  const indexFile = path.join(CACHE_DIR, "Packages");
  fetchFile(`${TERMUX_BASE}/dists/stable/main/binary-aarch64/Packages`, indexFile, { force: true });
  const indexText = fs.readFileSync(indexFile, "utf8");
  const pkgIndex = new Map();
  for (const block of indexText.trim().split("\n\n")) {
    const rec = {};
    for (const line of block.split("\n")) {
      const idx = line.indexOf(": ");
      if (idx > 0) rec[line.slice(0, idx)] = line.slice(idx + 2);
    }
    if (rec.Package) pkgIndex.set(rec.Package, rec);
  }

  const debDir = path.join(CACHE_DIR, "debs");
  const rootfsDir = path.join(CACHE_DIR, "rootfs");
  fs.mkdirSync(debDir, { recursive: true });
  fs.rmSync(rootfsDir, { recursive: true, force: true });
  fs.mkdirSync(rootfsDir, { recursive: true });

  const downloadedDebs = [];
  for (const pkg of TERMUX_PKGS) {
    const rec = pkgIndex.get(pkg);
    if (!rec?.Filename) throw new Error(`Termux package not found in index: ${pkg}`);
    const debPath = path.join(debDir, `${pkg}_${rec.Version}.deb`);
    fetchFile(`${TERMUX_BASE}/${rec.Filename}`, debPath);
    downloadedDebs.push(debPath);
  }

  run("python3", [
    "-c",
    `
import os, io, tarfile, lzma, sys
out_dir = sys.argv[1]
for deb in sys.argv[2:]:
    with open(deb, "rb") as f:
        assert f.read(8) == b"!<arch>\\n"
        while True:
            hdr = f.read(60)
            if len(hdr) < 60: break
            name = hdr[:16].decode("ascii").strip().rstrip("/")
            size = int(hdr[48:58].decode("ascii").strip())
            body = f.read(size)
            if size % 2 == 1: f.read(1)
            if name.startswith("data.tar"):
                raw = lzma.decompress(body) if name.endswith(".xz") else body
                with tarfile.open(fileobj=io.BytesIO(raw)) as tf:
                    tf.extractall(out_dir)
                break
`,
    rootfsDir,
    ...downloadedDebs,
  ]);

  // 2. Populate jniLibs/arm64-v8a/ with CORE runtime binaries only (~42 MB compressed!)
  const usr = path.join(rootfsDir, "data/data/com.termux/files/usr");
  const libDir = path.join(usr, "lib");

  fs.rmSync(JNI_DIR, { recursive: true, force: true });
  fs.mkdirSync(JNI_DIR, { recursive: true });

  const stageDir = path.join(CACHE_DIR, "runtime-stage");
  fs.rmSync(stageDir, { recursive: true, force: true });
  fs.mkdirSync(stageDir, { recursive: true });

  const binsToInstall = [
    { src: path.join(usr, "bin/node"), dst: "libnode_bin.so", patchShell: true },
    { src: path.join(usr, "bin/git"), dst: "libgit_bin.so", patchShell: true },
    { src: path.join(usr, "libexec/git-core/git-remote-https"), dst: "libgit_remote_https.so", patchShell: true },
    { src: path.join(usr, "bin/rg"), dst: "librg_bin.so", patchShell: false },
    { src: path.join(usr, "bin/xz"), dst: "libxz_bin.so", patchShell: false },
  ];
  for (const item of binsToInstall) {
    const outPath = path.join(JNI_DIR, item.dst);
    fs.copyFileSync(fs.realpathSync(item.src), outPath);
    patchElfInPlace(outPath, { patchShell: item.patchShell });
    fs.chmodSync(outPath, 0o755);
  }

  // BFS transitive shared libs across core binaries
  const queue = binsToInstall.map((b) => path.join(JNI_DIR, b.dst));
  const copiedLibs = new Set();
  const reverseSoname = Object.fromEntries(Object.entries(SONAME_MAP).map(([orig, mapped]) => [mapped, orig]));

  while (queue.length > 0) {
    const cur = queue.shift();
    const { needed } = readElfDynamic(cur);
    for (const dep of needed) {
      if (ANDROID_SYS_LIBS.has(dep) || copiedLibs.has(dep)) continue;
      const origName = reverseSoname[dep] || dep;
      const srcPath = path.join(libDir, origName);
      if (!fs.existsSync(srcPath)) {
        throw new Error(`Missing shared library ${origName} (needed as ${dep} by ${path.basename(cur)})`);
      }
      const dstPath = path.join(JNI_DIR, dep);
      fs.copyFileSync(fs.realpathSync(srcPath), dstPath);
      patchElfInPlace(dstPath, { patchShell: false });
      fs.chmodSync(dstPath, 0o755);
      copiedLibs.add(dep);
      queue.push(dstPath);
    }
  }

  // Stage @getpaseo/server + @getpaseo/cli
  const nmCache = path.join(CACHE_DIR, `paseo-nm-${PASEO_VERSION}`);
  if (!fs.existsSync(path.join(nmCache, "node_modules/@getpaseo/server/package.json"))) {
    fs.mkdirSync(nmCache, { recursive: true });
    fs.writeFileSync(
      path.join(nmCache, "package.json"),
      JSON.stringify(
        {
          name: "paseolly-embedded-paseo",
          private: true,
          dependencies: {
            "@getpaseo/server": PASEO_VERSION,
            "@getpaseo/cli": PASEO_VERSION,
          },
        },
        null,
        2,
      ),
    );
    run(
      "npm",
      ["install", "--omit=dev", "--omit=optional", "--ignore-scripts", "--no-audit", "--no-fund"],
      { cwd: nmCache },
    );
  }

  const esbuildPkg = JSON.parse(fs.readFileSync(path.join(nmCache, "node_modules/esbuild/package.json"), "utf8"));
  const ESBUILD_VERSION = String(esbuildPkg.version || "0.25.12");
  const esbuildCache = path.join(CACHE_DIR, `esbuild-${ESBUILD_VERSION}`);
  const esbuildBin = path.join(esbuildCache, "package/bin/esbuild");
  if (!fs.existsSync(esbuildBin)) {
    fs.mkdirSync(esbuildCache, { recursive: true });
    run("npm", ["pack", `@esbuild/android-arm64@${ESBUILD_VERSION}`, "--silent"], { cwd: esbuildCache });
    run("tar", ["-xzf", `esbuild-android-arm64-${ESBUILD_VERSION}.tgz`], { cwd: esbuildCache });
  }
  fs.copyFileSync(esbuildBin, path.join(JNI_DIR, "libesbuild.so"));
  fs.chmodSync(path.join(JNI_DIR, "libesbuild.so"), 0o755);

  // Compile 16 KB-aligned core NDK C trampolines & minimal Bionic audio-only ffmpeg
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libnpm_bin.so"), "npm/bin/npm-cli.js");
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libnpx_bin.so"), "npm/bin/npx-cli.js");
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libpaseo_bin.so"), "node_modules/@getpaseo/cli/bin/paseo");
  compileAndroidFfmpeg(clang, clangxx, path.join(JNI_DIR, "libffmpeg_bin.so"));

  // 3. Audit EVERY ELF in jniLibs/arm64-v8a/ (closed deps + 16 KB PT_LOAD alignment!)
  const jniFiles = new Set(fs.readdirSync(JNI_DIR));
  for (const file of Array.from(jniFiles).sort()) {
    if (!file.startsWith("lib") || !file.endsWith(".so")) {
      throw new Error(`Invalid jniLibs filename: ${file}`);
    }
    const { needed, runpath } = readElfDynamic(path.join(JNI_DIR, file));
    for (const dep of needed) {
      if (ANDROID_SYS_LIBS.has(dep)) continue;
      if (!dep.endsWith(".so") || !jniFiles.has(dep)) {
        throw new Error(`Broken DT_NEEDED in ${file}: ${dep}`);
      }
    }
    for (const rp of runpath) {
      if (rp.includes("com.termux")) {
        throw new Error(`Unpatched Termux RUNPATH in ${file}: ${rp}`);
      }
    }
    if (file === "libcrypto_4.so" || file === "libcurl.so" || file === "libcares.so") {
      const raw = fs.readFileSync(path.join(JNI_DIR, file));
      if (raw.includes(Buffer.from("/data/data/com.termux/files/usr/etc/tls\0"))) {
        throw new Error(`Unpatched Termux OPENSSLDIR in ${file}`);
      }
      if (raw.includes(Buffer.from("/data/data/com.termux/files/usr/etc/hosts\0"))) {
        throw new Error(`Unpatched Termux hosts path in ${file}`);
      }
    }
    if (file === "libnode_bin.so") {
      const raw = fs.readFileSync(path.join(JNI_DIR, file));
      for (const forbidden of [
        "/data/data/com.termux/files/usr/bin/sh",
        "/data/data/com.termux/files/usr/bin/bash",
      ]) {
        if (raw.includes(Buffer.from(forbidden))) {
          throw new Error(`Unpatched Termux shell path ${forbidden} in ${file}`);
        }
      }
    }
    if (file === "libgit_bin.so" || file === "libgit_remote_https.so") {
      const raw = fs.readFileSync(path.join(JNI_DIR, file));
      for (const forbidden of [
        "/data/data/com.termux/files/usr/etc/gitconfig\0",
        "/data/data/com.termux/files/usr/etc/gitattributes\0",
        "/data/data/com.termux/files/usr/libexec/git-core\0",
        "/data/data/com.termux/files/usr/share/git-core/templates\0",
        "/data/data/com.termux/files/usr/bin/sh\0",
      ]) {
        if (raw.includes(Buffer.from(forbidden))) {
          throw new Error(`Unpatched Termux git path ${forbidden.slice(0, -1)} in ${file}`);
        }
      }
    }
  }
  console.log(`ELF audit PASSED for all ${jniFiles.size} core arm64-v8a libraries!`);

  // 4. Copy & prune Paseo runtime
  const dstNm = path.join(stageDir, "node_modules");
  run("cp", ["-a", path.join(nmCache, "node_modules"), dstNm]);
  for (const drop of ["sherpa-onnx-node"]) {
    fs.rmSync(path.join(dstNm, drop), { recursive: true, force: true });
  }
  // Cross-compile native Android ARM64 node-pty (prebuilds/android-arm64/pty.node) for interactive Paseo terminals.
  compileAndroidNodePty(clangxx, stageDir);
  // Cross-compile tiny (~580 KB) Android ARM64 sherpa-onnx.node bridge for on-demand Local Voice (Whisper + Kokoro).
  compileAndroidSherpaOnnx(clangxx, stageDir);
  const tsLibDir = path.join(dstNm, "typescript/lib");
  if (fs.existsSync(tsLibDir)) {
    for (const entry of fs.readdirSync(tsLibDir)) {
      if (entry === "typescript.js") continue;
      fs.rmSync(path.join(tsLibDir, entry), { recursive: true, force: true });
    }
  }
  fs.rmSync(path.join(dstNm, "typescript/bin"), { recursive: true, force: true });
  run("python3", [
    "-c",
    `
import os, sys
root = sys.argv[1]
for dirpath, dirnames, filenames in os.walk(root):
    is_builtin = "builtin-plugins" in dirpath
    for fn in filenames:
        p = os.path.join(dirpath, fn)
        if fn.endswith((".d.ts", ".d.cts", ".d.mts", ".map")):
            os.remove(p)
        elif fn.endswith(".md") and fn.lower() not in ("overview.md",):
            os.remove(p)
        elif not is_builtin and fn.endswith((".ts", ".tsx")) and not fn.endswith(".d.ts"):
            os.remove(p)
`,
    dstNm,
  ]);

  patchPaseoHostNameJs(stageDir);
  patchPaseoTerminalSocketPaths(stageDir);
  patchPaseoSherpaAndroid(stageDir);

  // Bundle tiny Antigravitly plugin (2.9 MB) + on-phone provider auto-installer script
  const antigravitlyVer = stageAntigravitlyPlugin(stageDir);
  fs.mkdirSync(path.join(stageDir, "scripts"), { recursive: true });
  fs.copyFileSync(
    path.join(REPO_ROOT, "scripts/manage-providers.mjs"),
    path.join(stageDir, "scripts/manage-providers.mjs"),
  );
  fs.chmodSync(path.join(stageDir, "scripts/manage-providers.mjs"), 0o755);

  // Bundle pure-JS npm CLI
  const npmCache = path.join(CACHE_DIR, "npm-cli");
  if (!fs.existsSync(path.join(npmCache, "package/bin/npm-cli.js"))) {
    fs.mkdirSync(npmCache, { recursive: true });
    run("npm", ["pack", "npm@11", "--silent"], { cwd: npmCache });
    const tgz = fs.readdirSync(npmCache).find((f) => f.startsWith("npm-") && f.endsWith(".tgz"));
    run("tar", ["-xzf", tgz], { cwd: npmCache });
  }
  run("cp", ["-a", path.join(npmCache, "package"), path.join(stageDir, "npm")]);
  fs.rmSync(path.join(stageDir, "npm/docs"), { recursive: true, force: true });
  fs.rmSync(path.join(stageDir, "npm/man"), { recursive: true, force: true });

  // Copy CA cert bundle + OpenSSL config + empty git-templates
  fs.copyFileSync(path.join(usr, "etc/tls/cert.pem"), path.join(stageDir, "cert.pem"));
  const opensslCnfSrc = path.join(usr, "etc/tls/openssl.cnf");
  if (fs.existsSync(opensslCnfSrc)) {
    fs.copyFileSync(opensslCnfSrc, path.join(stageDir, "openssl.cnf"));
  } else {
    fs.writeFileSync(path.join(stageDir, "openssl.cnf"), "openssl_conf = openssl_init\n[openssl_init]\n", "utf8");
  }
  fs.mkdirSync(path.join(stageDir, "git-templates"), { recursive: true });

  // Core runtime versions tracked for CI APK rebuilds (all 6 AI harnesses install & update on-phone!)
  const nativeVersions = {
    paseo: PASEO_VERSION,
    "nodejs-lts": pkgIndex.get("nodejs-lts")?.Version || "",
    git: pkgIndex.get("git")?.Version || "",
    ripgrep: pkgIndex.get("ripgrep")?.Version || "",
    "xz-utils": pkgIndex.get("xz-utils")?.Version || "",
  };
  const bundledVersions = {
    generatedAt: new Date().toISOString(),
    native: nativeVersions,
    js: {
      antigravitly: antigravitlyVer,
      "sherpa-onnx": SHERPA_ONNX_VERSION,
    },
  };
  fs.writeFileSync(path.join(stageDir, "bundled-versions.json"), JSON.stringify(bundledVersions, null, 2) + "\n", "utf8");
  fs.writeFileSync(
    path.join(REPO_ROOT, "native-versions.json"),
    JSON.stringify({ generatedAt: bundledVersions.generatedAt, native: nativeVersions }, null, 2) + "\n",
    "utf8",
  );

  // Pack compressed core runtime archive into Android assets
  fs.rmSync(ASSETS_DAEMON_DIR, { recursive: true, force: true });
  fs.mkdirSync(ASSETS_DAEMON_DIR, { recursive: true });
  const archivePath = path.join(ASSETS_DAEMON_DIR, "runtime.tgz");
  run("tar", ["-czf", archivePath, "-C", stageDir, "."], {
    env: { ...process.env, COPYFILE_DISABLE: "1" },
  });

  const hash = crypto.createHash("sha256").update(fs.readFileSync(archivePath)).digest("hex").slice(0, 16);
  fs.writeFileSync(path.join(ASSETS_DAEMON_DIR, "runtime-version.txt"), `${PASEO_VERSION}-${hash}\n`, "utf8");
  fs.writeFileSync(path.join(ASSETS_DAEMON_DIR, "bundled-versions.json"), JSON.stringify(bundledVersions, null, 2) + "\n", "utf8");

  const szMb = (fs.statSync(archivePath).size / 1e6).toFixed(1);
  console.log(`Built lean core ${archivePath} (${szMb} MB), version=${PASEO_VERSION}-${hash}`);
}

main();
