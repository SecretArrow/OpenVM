#!/usr/bin/env node
/**
 * OpenVM repository QA checks (run in CI from the repo root, but paths resolve
 * from this script's location, so any cwd works).
 *
 *   node .github/scripts/qa-check.mjs
 *
 * Node >= 24, zero dependencies (node:fs / node:path / node:url only).
 * Prints one result line per check, lists violations as `file:line: detail`,
 * and ends with `QA: PASS` or `QA: FAIL (n)`. Exits 1 on any violation.
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT_PATH = fileURLToPath(import.meta.url);
const SCRIPT_DIR = path.dirname(SCRIPT_PATH);
const ROOT = path.resolve(SCRIPT_DIR, '..', '..');
const SELF_PATH = path.resolve(SCRIPT_PATH);

// Build/VCS/generated trees that are never "tracked text files".
const SKIP_DIRS = new Set([
  '.git', '.gradle', '.idea', '.kotlin', 'node_modules', 'bin', 'build', 'dist', 'out',
  '.cache', // downloaded third-party assets (vendored sources carry TODO markers)
]);

const REL = (file) => path.relative(ROOT, file).split(path.sep).join('/');

function escapeRe(value) {
  return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** Recursively list files below `dir`, skipping build/VCS directories. */
function walk(dir) {
  const files = [];
  let entries;
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return files;
  }
  for (const entry of entries) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (!SKIP_DIRS.has(entry.name)) files.push(...walk(full));
    } else if (entry.isFile()) {
      files.push(full);
    }
  }
  return files;
}

/**
 * Read a file as text; null when missing, unreadable or binary (a NUL byte in
 * the first 8 KiB marks a binary file).
 */
function readText(file) {
  let fd;
  try {
    fd = fs.openSync(file, 'r');
  } catch {
    return null;
  }
  try {
    const probe = Buffer.alloc(8192);
    const bytes = fs.readSync(fd, probe, 0, probe.length, 0);
    if (probe.subarray(0, bytes).includes(0)) return null;
    return fs.readFileSync(file, 'utf8');
  } catch {
    return null;
  } finally {
    fs.closeSync(fd);
  }
}

/**
 * Match `regex` line by line and return 1-based line numbers, skipping lines
 * that are pure comments in Kotlin-ish sources (leading //, *, or comment-open).
 */
function scanCodeLines(text, regex) {
  const hits = [];
  text.split('\n').forEach((line, index) => {
    const trimmed = line.trimStart();
    if (trimmed.startsWith('//') || trimmed.startsWith('*') || trimmed.startsWith('/*')) return;
    if (regex.test(line)) hits.push(index + 1);
  });
  return hits;
}

const checks = [];
const check = (name, fn) => checks.push([name, fn]);

// ---------------------------------------------------------------------------
// 1. Forbidden UI APIs: no transient popups anywhere in the Android app.
// ---------------------------------------------------------------------------
const FORBIDDEN_UI = /\b(?:Snackbar|Toast|AlertDialog|Dialog\(|showDialog|SnackbarHost)/;

check('forbidden-ui (no Snackbar / Toast / dialog APIs in android/**/*.kt)', () => {
  const violations = [];
  for (const file of walk(path.join(ROOT, 'android')).filter((f) => f.endsWith('.kt'))) {
    const text = readText(file);
    if (!text) continue;
    for (const lineNo of scanCodeLines(text, FORBIDDEN_UI)) {
      violations.push(`${REL(file)}:${lineNo}: forbidden UI API reference (inline feedback only per SPEC §2)`);
    }
  }
  return violations;
});

// ---------------------------------------------------------------------------
// 2. Required files (pinned repository layout).
// ---------------------------------------------------------------------------
const REQUIRED_FILES = [
  'SPEC.md',
  'README.md',
  'engine/src/core.mjs',
  'engine/src/node.mjs',
  'engine/src/web.mjs',
  'engine/package.json',
  'android/settings.gradle.kts',
  'android/app/build.gradle.kts',
  'android/app/src/main/AndroidManifest.xml',
  'android/app/src/main/java/dev/openvm/app/MainActivity.kt',
  'android/app/src/main/java/dev/openvm/app/service/VmForegroundService.kt',
  'android/app/src/main/java/dev/openvm/app/notify/Notifications.kt',
  'android/app/src/main/java/dev/openvm/app/engine/EngineController.kt',
  'android/app/src/main/java/dev/openvm/app/wisp/WispServer.kt',
  'android/app/src/main/java/dev/openvm/app/settings/SettingsScreen.kt',
  'desktop/main.mjs',
  'desktop/package.json',
  'webui/index.html',
  'webui/terminal.js',
  'distro/build-rootfs.sh',
  '.github/workflows/ci.yml',
  '.github/workflows/release.yml',
  'docs/ARCHITECTURE.md',
  'THIRD-PARTY.md',
];

check('required-files (pinned repository layout)', () => {
  const violations = [];
  for (const rel of REQUIRED_FILES) {
    const full = path.join(ROOT, rel);
    if (!fs.existsSync(full)) {
      violations.push(`${rel}: missing required file`);
    } else if (!fs.statSync(full).isFile()) {
      violations.push(`${rel}: required path is not a file`);
    }
  }
  return violations;
});

// ---------------------------------------------------------------------------
// 3. No placeholder markers anywhere in tracked text files.
// ---------------------------------------------------------------------------
const PLACEHOLDER = /\bTODO\b|\bXXX\b|【|】|\bFILLME\b/;

check('no-placeholders (TODO / XXX / fullwidth brackets / FILLME)', () => {
  const violations = [];
  for (const file of walk(ROOT)) {
    // This script embeds the very regexes it enforces, so skip itself.
    if (path.resolve(file) === SELF_PATH) continue;
    const text = readText(file);
    if (!text) continue; // missing, unreadable or binary
    for (const lineNo of scanCodeLines(text, PLACEHOLDER)) {
      violations.push(`${REL(file)}:${lineNo}: placeholder marker found`);
    }
  }
  return violations;
});

// ---------------------------------------------------------------------------
// 4. Gradle pins: SDK levels, plugin versions, ABI splits.
// ---------------------------------------------------------------------------
check('gradle-pins (minSdk/compileSdk, AGP + Kotlin versions, ABI splits)', () => {
  const violations = [];
  const appGradlePath = path.join(ROOT, 'android/app/build.gradle.kts');
  const appGradle = readText(appGradlePath);
  if (!appGradle) {
    return ['android/app/build.gradle.kts: missing or unreadable (cannot verify pins)'];
  }

  const sdkPins = [
    ['minSdk = 26', /minSdk\s*(?:=\s*26\b|\(\s*26\s*\)|\s+26\b)/],
    ['compileSdk = 35', /compileSdk\s*(?:=\s*35\b|\(\s*35\s*\)|\s+35\b)/],
  ];
  for (const [label, regex] of sdkPins) {
    if (!regex.test(appGradle)) {
      violations.push(`android/app/build.gradle.kts: missing pin ${label}`);
    }
  }

  // Plugin versions may live in the app build file, the root build file,
  // settings.gradle.kts (pluginManagement) or the version catalog — a pin in
  // any single one of them counts, so this never fails on a correct repo.
  const gradleTexts = [
    ['android/app/build.gradle.kts', appGradle],
    ['android/build.gradle.kts', readText(path.join(ROOT, 'android/build.gradle.kts'))],
    ['android/settings.gradle.kts', readText(path.join(ROOT, 'android/settings.gradle.kts'))],
    ['android/gradle/libs.versions.toml', readText(path.join(ROOT, 'android/gradle/libs.versions.toml'))],
  ].filter(([, text]) => Boolean(text));

  const pluginPins = [
    ['org.jetbrains.kotlin.android', '2.0.21'],
    ['com.android.application', '8.7.3'],
  ];
  for (const [pluginId, version] of pluginPins) {
    const pinnedInBuildFile = gradleTexts.some(
      ([name, text]) =>
        name.endsWith('.kts') &&
        text.includes(pluginId) &&
        new RegExp(`["']${escapeRe(version)}["']`).test(text),
    );
    const pinnedInCatalog = gradleTexts.some(
      ([name, text]) =>
        name.endsWith('.toml') &&
        new RegExp(`^\\s*\\w+\\s*=\\s*["']${escapeRe(version)}["']`, 'm').test(text),
    );
    if (!pinnedInBuildFile && !pinnedInCatalog) {
      violations.push(`android gradle files: plugin ${pluginId} version ${version} not pinned anywhere`);
    }
  }

  for (const abi of ['arm64-v8a', 'armeabi-v7a', 'x86_64', 'x86']) {
    const pattern = abi === 'x86' ? /["']x86["']/ : new RegExp(`["']${escapeRe(abi)}["']`);
    if (!pattern.test(appGradle)) {
      violations.push(`android/app/build.gradle.kts: ABI split '${abi}' not listed`);
    }
  }
  if (!/(?:is)?universalApk\s*=\s*true|(?:is)?universalApk\s+true/i.test(appGradle)) {
    violations.push('android/app/build.gradle.kts: universalApk = true missing (splits)');
  }
  return violations;
});

// ---------------------------------------------------------------------------
// 5. Bridge consistency: the shared t-keys must appear in both trees.
// ---------------------------------------------------------------------------
const BRIDGE_KEYS = [
  'input', 'resize', 'exec', 'stop', 'ping',
  'out', 'exit', 'status', 'log', 'pong', 'ready', 'config',
];

check('bridge-consistency (t-keys referenced by webui/*.js and engine/src/core.mjs)', () => {
  const violations = [];
  const core = readText(path.join(ROOT, 'engine/src/core.mjs'));
  if (!core) {
    violations.push('engine/src/core.mjs: missing or unreadable (bridge check aborted)');
  } else {
    for (const key of BRIDGE_KEYS) {
      if (!new RegExp(`['"]${key}['"]`).test(core)) {
        violations.push(`engine/src/core.mjs: bridge t-key "${key}" not referenced`);
      }
    }
  }
  const webuiText = walk(path.join(ROOT, 'webui'))
    .filter((f) => f.endsWith('.js'))
    .map((f) => readText(f))
    .filter(Boolean)
    .join('\n');
  if (!webuiText) {
    violations.push('webui/*.js: no readable JavaScript files found');
  } else {
    for (const key of BRIDGE_KEYS) {
      if (!new RegExp(`['"]${key}['"]`).test(webuiText)) {
        violations.push(`webui/*.js: bridge t-key "${key}" not referenced in any webui JavaScript file`);
      }
    }
  }
  return violations;
});

// ---------------------------------------------------------------------------
// 6. Workflows: CI node version, release signing secret handling.
// ---------------------------------------------------------------------------
check('workflows (ci.yml node 24, release.yml KEYSTORE_BASE64)', () => {
  const violations = [];
  const ci = readText(path.join(ROOT, '.github/workflows/ci.yml'));
  if (!ci) {
    violations.push('.github/workflows/ci.yml: missing or unreadable');
  } else if (!/node-version:\s*['"]?24['"]?/.test(ci)) {
    violations.push(".github/workflows/ci.yml: 'node-version: 24' not found");
  }
  const release = readText(path.join(ROOT, '.github/workflows/release.yml'));
  if (!release) {
    violations.push('.github/workflows/release.yml: missing or unreadable');
  } else if (!release.includes('KEYSTORE_BASE64')) {
    violations.push('.github/workflows/release.yml: KEYSTORE_BASE64 secret handling not found');
  }
  return violations;
});

// ---------------------------------------------------------------------------
// Runner.
// ---------------------------------------------------------------------------
let total = 0;
for (const [name, fn] of checks) {
  let violations;
  try {
    violations = fn();
  } catch (error) {
    violations = [`check crashed: ${error instanceof Error ? error.message : String(error)}`];
  }
  if (violations.length === 0) {
    console.log(`OK   ${name}`);
  } else {
    console.log(`FAIL ${name}`);
    for (const violation of violations) console.log(`     ${violation}`);
  }
  total += violations.length;
}
console.log('');
console.log(total === 0 ? 'QA: PASS' : `QA: FAIL (${total})`);
if (total !== 0) process.exitCode = 1;
