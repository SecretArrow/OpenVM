#!/usr/bin/env node
/**
 * collect-release-assets.mjs — gathers release artifacts from downloaded CI artifact
 * dirs, verifies the EXACT expected set, flattens everything into RELEASE_OUT/ and
 * writes SHA256SUMS.txt (GNU sha256sum format: "<hash>  <filename>").
 *
 * Expected set (SPEC §2/§3 release contract — fails loudly on any deviation):
 *   - 4 ABI split APKs: app-arm64-v8a-release.apk, app-armeabi-v7a-release.apk,
 *     app-x86_64-release.apk, app-x86-release.apk
 *   - 1 universal APK: app-universal-release.apk
 *   - exactly 1 linux AppImage (*.AppImage), 1 linux deb (*.deb), 1 win portable exe (*.exe)
 *
 * Inputs (env, optionally overridden by argv[2] JSON: '{"apks":"…","desktop":"…","out":"…"}'):
 *   RELEASE_APKS_DIR    — downloaded openvm-apks-release artifact dir (searched recursively)
 *   RELEASE_DESKTOP_DIR — downloaded openvm-desktop artifact dir (searched recursively)
 *   RELEASE_OUT         — flat output dir (default: release-out)
 *
 * Prints a JSON manifest to stdout (all progress logs go to stderr).
 * Requires Node >= 24, zero npm dependencies.
 */
import { copyFile, mkdir, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { createHash } from 'node:crypto';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(SCRIPT_DIR, '..', '..');

const APK_NAMES = [
  'app-arm64-v8a-release.apk',
  'app-armeabi-v7a-release.apk',
  'app-x86_64-release.apk',
  'app-x86-release.apk',
  'app-universal-release.apk',
];
const DESKTOP_MATCHERS = [
  { label: 'linux AppImage', ext: '.AppImage' },
  { label: 'linux deb package', ext: '.deb' },
  { label: 'win portable exe', ext: '.exe' },
];

function cfg() {
  const base = {
    apks: process.env.RELEASE_APKS_DIR || path.join(ROOT, 'release-in', 'apks'),
    desktop: process.env.RELEASE_DESKTOP_DIR || path.join(ROOT, 'release-in', 'desktop'),
    out: process.env.RELEASE_OUT || path.join(ROOT, 'release-out'),
  };
  if (process.argv[2]) {
    const overrides = JSON.parse(process.argv[2]);
    if (overrides.apks) base.apks = overrides.apks;
    if (overrides.desktop) base.desktop = overrides.desktop;
    if (overrides.out) base.out = overrides.out;
  }
  for (const [k, v] of Object.entries(base)) {
    if (!path.isAbsolute(v)) base[k] = path.resolve(ROOT, v);
  }
  return base;
}

function fail(msg) {
  console.error(`ERROR: ${msg}`);
  process.exit(1);
}

function fmtSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
}

async function walk(dir, out) {
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) await walk(full, out);
    else if (entry.isFile()) out.push(full);
  }
}

const { apks: apksDir, desktop: desktopDir, out: outDir } = cfg();

for (const [label, dir] of [['RELEASE_APKS_DIR', apksDir], ['RELEASE_DESKTOP_DIR', desktopDir]]) {
  if (!existsSync(dir)) fail(`${label} does not exist: ${dir}`);
}

const apkFiles = [];
await walk(apksDir, apkFiles);
const desktopFiles = [];
await walk(desktopDir, desktopFiles);

// --- APKs: exact 5-file contract -------------------------------------------
const selected = [];
const missing = [];
for (const name of APK_NAMES) {
  const matches = apkFiles.filter((f) => path.basename(f) === name);
  if (matches.length === 0) missing.push(name);
  else if (matches.length > 1) fail(`ambiguous APK: ${name} found ${matches.length} times:\n  ${matches.join('\n  ')}`);
  else selected.push(matches[0]);
}
if (missing.length > 0) {
  fail(`missing expected APK splits: ${missing.join(', ')}\n  searched in: ${apksDir}\n  found: ${apkFiles.map((f) => path.basename(f)).join(', ') || '(nothing)'}`);
}
const unexpectedApks = apkFiles.filter(
  (f) => f.endsWith('.apk') && !APK_NAMES.includes(path.basename(f)),
);
if (unexpectedApks.length > 0) {
  fail(`unexpected .apk files in ${apksDir}:\n  ${unexpectedApks.join('\n  ')}`);
}

// --- Desktop: exactly one AppImage, one deb, one win portable exe ------------
for (const matcher of DESKTOP_MATCHERS) {
  const matches = desktopFiles.filter((f) => f.endsWith(matcher.ext));
  if (matches.length === 0) {
    fail(`no ${matcher.label} (*${matcher.ext}) found in ${desktopDir}\n  found: ${desktopFiles.map((f) => path.basename(f)).join(', ') || '(nothing)'}`);
  }
  if (matches.length > 1) {
    fail(`ambiguous ${matcher.label}: found ${matches.length} *${matcher.ext} files:\n  ${matches.join('\n  ')}`);
  }
  selected.push(matches[0]);
}

// --- Flatten into RELEASE_OUT/ ----------------------------------------------
await rm(outDir, { recursive: true, force: true });
await mkdir(outDir, { recursive: true });
const entries = [];
for (const src of selected) {
  const name = path.basename(src);
  const dest = path.join(outDir, name);
  if (existsSync(dest)) fail(`name collision while flattening: ${name}`);
  await copyFile(src, dest);
  const s = await stat(dest);
  const sha256 = createHash('sha256').update(await readFile(dest)).digest('hex');
  entries.push({ name, bytes: s.size, sha256 });
  console.error(`collected ${name} (${fmtSize(s.size)}) sha256=${sha256}`);
}
entries.sort((a, b) => a.name.localeCompare(b.name));

// --- SHA256SUMS.txt ----------------------------------------------------------
const sumsFile = path.join(outDir, 'SHA256SUMS.txt');
const sums = entries.map((e) => `${e.sha256}  ${e.name}`).join('\n') + '\n';
await writeFile(sumsFile, sums);
console.error(`wrote ${path.basename(sumsFile)} (${entries.length} entries)`);

// --- Manifest to stdout -------------------------------------------------------
const manifest = {
  files: entries.map(({ name, bytes, sha256 }) => ({ name, bytes, sha256 })),
  sha256sums: 'SHA256SUMS.txt',
  counts: { apk: APK_NAMES.length, desktop: DESKTOP_MATCHERS.length, total: entries.length },
};
console.log(JSON.stringify(manifest, null, 2));
