#!/usr/bin/env node
/**
 * Syncs embedded Computerly MCP runtime (`assets/computerly/computerly.tgz`) and
 * `AccessibilityEngine.java` from a local Computerly checkout into Paseolly.
 */
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const paseollyRoot = path.resolve(__dirname, "..");
const computerlyRoot = path.resolve(
	process.argv[2] || process.env.COMPUTERLY_SOURCE_DIR || path.join(paseollyRoot, "..", "..", "computerly"),
);

const engineSrc = path.join(
	computerlyRoot,
	"native",
	"android",
	"core",
	"src",
	"dev",
	"iolmoapp",
	"computerly",
	"bridge",
	"AccessibilityEngine.java",
);
const engineDest = path.join(
	paseollyRoot,
	"android",
	"app",
	"src",
	"main",
	"java",
	"com",
	"paseolly",
	"app",
	"accessibility",
	"AccessibilityEngine.java",
);
const assetDir = path.join(paseollyRoot, "android", "app", "src", "main", "assets", "computerly");
const tgzDest = path.join(assetDir, "computerly.tgz");
const versionDest = path.join(assetDir, "version.txt");

if (!fs.existsSync(engineSrc)) {
	console.error(`Computerly source not found at ${computerlyRoot}`);
	process.exit(1);
}

fs.mkdirSync(path.dirname(engineDest), { recursive: true });
fs.mkdirSync(assetDir, { recursive: true });

const engineCode = fs
	.readFileSync(engineSrc, "utf8")
	.replace(/^package dev\.iolmoapp\.computerly\.bridge;/m, "package com.paseolly.app.accessibility;");
fs.writeFileSync(engineDest, engineCode, "utf8");

execFileSync(
	"tar",
	["-czf", tgzDest, "bin", "src", "scripts/register-mcp.mjs", "package.json", "README.md"],
	{ cwd: computerlyRoot, stdio: "inherit" },
);

const sha = createHash("sha256").update(fs.readFileSync(tgzDest)).digest("hex");
fs.writeFileSync(versionDest, `${sha}\n`, "utf8");

console.log(`Synced Computerly into Paseolly:`);
console.log(`  Engine: ${engineDest}`);
console.log(`  Bundle: ${tgzDest} (${fs.statSync(tgzDest).size} bytes, sha256=${sha.slice(0, 12)})`);
