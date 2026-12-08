#!/usr/bin/env node
/**
 * prepare-android-assets.mjs — populates android/app/src/main/assets/webapp/ for the
 * OpenVM Android app (CI contract, SPEC §2 "Android assets dir").
 *
 * Output layout:
 *   webapp/index.html, terminal.js, status.js, settings.js, host.js, styles.css
 *       (+ any other files committed under webui/, copied verbatim)
 *   webapp/vendor/xterm.js, xterm.css, addon-fit.js
 *       — extracted from the @xterm/xterm 5.5.0 and @xterm/addon-fit 0.10.0 npm tarballs
 *         WITHOUT npm install (registry tarball download + `tar -xzf`)
 *   webapp/engine/openvm-engine.web.mjs
 *       — esbuild web bundle from engine/; built here when missing
 *         (`npm ci --prefix engine && npm run build --prefix engine`)
 *   webapp/unkernel/unkernel.wasm
 *       — kernel WASM from engine/node_modules/unkernel/dist/unkernel.wasm
 *   webapp/distro/openvm-distro.erofs
 *       — copied from --with-distro <file>, else downloaded as alpine.erofs fallback
 *         from the unkernel GitHub release (https://github.com/pithings/unkernel)
 *   webapp/engine-config.json
 *       — boot contract consumed by the Android WebView bootstrap before starting the VM
 *
 * engine-config.json contract (READ BY THE ANDROID BRIDGE/BOOTSTRAP CODE):
 *   kernelUrl     — unkernel kernel WASM; the web engine bundle requires an explicit
 *                   config.kernelUrl because esbuild inlines unkernel JS (the package's
 *                   default same-dir resolution no longer applies inside the bundle)
 *   distroUrl     — guest rootfs image (config.distro)
 *   unkernelVersion / distroSource / versions — provenance metadata
 *   defaultConfig — engine config defaults mirrored from SPEC §2 config keys
 *                   (engine/src/core.mjs is authoritative at runtime; Android DataStore
 *                   and this file only seed initial values)
 *
 * The engine bundle (esbuild --bundle) inlines ALL unkernel JS, including
 * unkernel/web.mjs and dist/_chunks/*; only the kernel WASM stays external and is
 * resolved via kernelUrl. That is why webapp/unkernel/ contains only unkernel.wasm.
 *
 * Env: UNKERNEL_VERSION, OPENCODE_VERSION, AGENT_BROWSER_VERSION (pinned defaults below).
 * Usage: node .github/scripts/prepare-android-assets.mjs [--with-distro <path-to-.erofs>]
 * Requires Node >= 24, zero npm dependencies.
 */
import { cp, mkdir, readdir, rm, stat, writeFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(SCRIPT_DIR, '..', '..');

// Pinned versions (SPEC §0/§2). CI passes these as global workflow env; scripts read env.
const UNKERNEL_VERSION = process.env.UNKERNEL_VERSION || '0.3.0-261207-8a09fc1';
const OPENCODE_VERSION = process.env.OPENCODE_VERSION || '2.4.6';
const AGENT_BROWSER_VERSION = process.env.AGENT_BROWSER_VERSION || '0.45.0';

const XTERM_VERSION = '5.5.0';
const ADDON_FIT_VERSION = '0.10.0';
const NPM_REGISTRY = 'https://registry.npmjs.org';
const UNKERNEL_RELEASE_BASE = `https://github.com/pithings/unkernel/releases/download/v${UNKERNEL_VERSION}`;

const ENGINE_DIR = path.join(ROOT, 'engine');
const ENGINE_BUNDLE = path.join(ENGINE_DIR, 'dist', 'openvm-engine.web.mjs');
const UNKERNEL_WASM_SRC = path.join(ENGINE_DIR, 'node_modules', 'unkernel', 'dist', 'unkernel.wasm');
const WEBUI_DIR = path.join(ROOT, 'webui');
const WEBAPP = path.join(ROOT, 'android', 'app', 'src', 'main', 'assets', 'webapp');
const CACHE_DIR = path.join(ROOT, '.cache', 'android-assets');

// webui/ files required by the webapp (extras are copied too).
const REQUIRED_WEBUI_FILES = ['index.html', 'terminal.js', 'status.js', 'settings.js', 'host.js', 'styles.css'];

function fail(msg) {
  console.error(`ERROR: ${msg}`);
  process.exit(1);
}

function step(msg) {
  console.log(`\n==> ${msg}`);
}

function fmtSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MiB`;
}

function runNpm(cwd, args) {
  const res = spawnSync('npm', args, { cwd, stdio: 'inherit' });
  if (res.error) fail(`failed to spawn npm ${args.join(' ')}: ${res.error.message}`);
  if (res.status !== 0) fail(`npm ${args.join(' ')} failed in ${cwd} (exit ${res.status})`);
}

async function download(url, dest) {
  const res = await fetch(url, { redirect: 'follow' });
  if (!res.ok) fail(`download failed (HTTP ${res.status}): ${url}`);
  const buf = Buffer.from(await res.arrayBuffer());
  await mkdir(path.dirname(dest), { recursive: true });
  await writeFile(dest, buf);
  console.log(`downloaded ${url} -> ${path.relative(ROOT, dest)} (${fmtSize(buf.length)})`);
}

// ---------------------------------------------------------------------------
// Argument parsing: --with-distro <path> | --with-distro=<path>
// ---------------------------------------------------------------------------
let withDistro = null;
const argv = process.argv.slice(2);
for (let i = 0; i < argv.length; i++) {
  const a = argv[i];
  if (a === '--with-distro') {
    withDistro = argv[++i];
    if (!withDistro) fail('--with-distro requires a path argument');
  } else if (a.startsWith('--with-distro=')) {
    withDistro = a.slice('--with-distro='.length);
  } else {
    fail(`unknown argument: ${a}`);
  }
}

// ---------------------------------------------------------------------------
// 1. Engine artifacts (bundle + kernel wasm). Built on demand: esbuild is a
//    devDependency of engine/, so npm ci inside engine/ provides it.
// ---------------------------------------------------------------------------
step('Ensure engine bundle + unkernel kernel WASM');
const needDeps = !existsSync(UNKERNEL_WASM_SRC);
const needBundle = !existsSync(ENGINE_BUNDLE);
if (needDeps) runNpm(ENGINE_DIR, ['ci']);
if (needBundle) runNpm(ENGINE_DIR, ['run', 'build']);
if (!existsSync(UNKERNEL_WASM_SRC)) {
  fail('engine/node_modules/unkernel/dist/unkernel.wasm not found after npm ci — check the unkernel dependency pin in engine/package.json');
}
if (!existsSync(ENGINE_BUNDLE)) {
  fail('engine/dist/openvm-engine.web.mjs missing after build — the engine build must emit the esbuild web bundle (CI contract)');
}

// ---------------------------------------------------------------------------
// 2. Fresh webapp/ dir (fully CI-generated; the repo never commits these files).
// ---------------------------------------------------------------------------
step('Reset webapp output dir');
await rm(WEBAPP, { recursive: true, force: true });
await mkdir(WEBAPP, { recursive: true });

// ---------------------------------------------------------------------------
// 3. webui/ -> webapp/
// ---------------------------------------------------------------------------
step('Copy shared webui files');
if (!existsSync(WEBUI_DIR)) fail('webui/ directory not found — shared web UI must exist');
const missingWebui = REQUIRED_WEBUI_FILES.filter((f) => !existsSync(path.join(WEBUI_DIR, f)));
if (missingWebui.length > 0) {
  fail(`webui/ is missing required files: ${missingWebui.join(', ')}`);
}
await cp(WEBUI_DIR, WEBAPP, {
  recursive: true,
  filter: (src) => {
    const base = path.basename(src);
    return base !== 'node_modules' && !base.startsWith('.');
  },
});
console.log(`copied webui/ -> ${path.relative(ROOT, WEBAPP)}/`);

// ---------------------------------------------------------------------------
// 4. vendor/: xterm 5.5.0 + addon-fit 0.10.0 extracted from npm tarballs.
// ---------------------------------------------------------------------------
step('Extract xterm vendor files from npm tarballs');
const vendorDir = path.join(WEBAPP, 'vendor');
await mkdir(vendorDir, { recursive: true });
const vendorSpecs = [
  {
    pkg: '@xterm/xterm',
    version: XTERM_VERSION,
    files: [
      ['package/lib/xterm.js', 'xterm.js'],
      ['package/css/xterm.css', 'xterm.css'],
    ],
  },
  {
    pkg: '@xterm/addon-fit',
    version: ADDON_FIT_VERSION,
    files: [['package/lib/addon-fit.js', 'addon-fit.js']],
  },
];
for (const spec of vendorSpecs) {
  const tarballName = `${spec.pkg.split('/')[1]}-${spec.version}.tgz`;
  const url = `${NPM_REGISTRY}/${spec.pkg}/-/${tarballName}`;
  const tgz = path.join(CACHE_DIR, tarballName);
  if (!existsSync(tgz)) {
    await download(url, tgz);
  } else {
    console.log(`using cached tarball ${path.relative(ROOT, tgz)}`);
  }
  const extractDir = path.join(CACHE_DIR, 'extract', `${spec.pkg.split('/')[1]}-${spec.version}`);
  await rm(extractDir, { recursive: true, force: true });
  await mkdir(extractDir, { recursive: true });
  const tar = spawnSync('tar', ['-xzf', tgz, '-C', extractDir], { stdio: 'inherit' });
  if (tar.error) fail(`failed to spawn tar: ${tar.error.message}`);
  if (tar.status !== 0) fail(`tar -xzf failed for ${url} (exit ${tar.status})`);
  for (const [src, dest] of spec.files) {
    const from = path.join(extractDir, src);
    if (!existsSync(from)) fail(`${spec.pkg}@${spec.version} tarball does not contain ${src}`);
    await cp(from, path.join(vendorDir, dest));
    // Mirror into the repo webui/vendor/ so the DESKTOP app packages a working
    // terminal too (desktop-release runs this script before electron-builder;
    // webui/vendor/ is gitignored — CI-generated like webapp/).
    await cp(from, path.join(WEBUI_DIR, 'vendor', dest));
    console.log(`vendor/${dest} <- ${spec.pkg}@${spec.version}:${src}`);
  }
}

// ---------------------------------------------------------------------------
// 5. Engine bundle + unkernel kernel WASM into webapp/.
// ---------------------------------------------------------------------------
step('Install engine bundle + kernel WASM');
const engineDestDir = path.join(WEBAPP, 'engine');
await mkdir(engineDestDir, { recursive: true });
await cp(ENGINE_BUNDLE, path.join(engineDestDir, 'openvm-engine.web.mjs'));
console.log(`engine/openvm-engine.web.mjs <- ${path.relative(ROOT, ENGINE_BUNDLE)}`);

const unkernelDestDir = path.join(WEBAPP, 'unkernel');
await mkdir(unkernelDestDir, { recursive: true });
await cp(UNKERNEL_WASM_SRC, path.join(unkernelDestDir, 'unkernel.wasm'));
console.log(`unkernel/unkernel.wasm <- ${path.relative(ROOT, UNKERNEL_WASM_SRC)}`);

// ---------------------------------------------------------------------------
// 6. Distro image: --with-distro (real openvm-distro.erofs) or alpine fallback.
// ---------------------------------------------------------------------------
step('Install distro image');
let distroSource;
const distroDest = path.join(WEBAPP, 'distro', 'openvm-distro.erofs');
if (withDistro) {
  const src = path.resolve(withDistro);
  if (!existsSync(src)) fail(`--with-distro file not found: ${src}`);
  await cp(src, distroDest);
  distroSource = 'openvm-distro.erofs (CI-provided)';
  console.log(`distro/openvm-distro.erofs <- ${src}`);
} else {
  await download(`${UNKERNEL_RELEASE_BASE}/alpine.erofs`, distroDest);
  distroSource = `alpine.erofs fallback (unkernel v${UNKERNEL_VERSION} release)`;
  console.log('distro/openvm-distro.erofs <- alpine.erofs fallback (no --with-distro given)');
}

// ---------------------------------------------------------------------------
// 7. engine-config.json — boot contract for the Android WebView bootstrap.
// ---------------------------------------------------------------------------
step('Write engine-config.json');
const engineConfig = {
  kernelUrl: './unkernel/unkernel.wasm',
  distroUrl: './distro/openvm-distro.erofs',
  unkernelVersion: UNKERNEL_VERSION,
  distroSource,
  versions: {
    opencode: OPENCODE_VERSION,
    agentBrowser: AGENT_BROWSER_VERSION,
  },
  defaultConfig: {
    'vm.ramMiB': 512,
    'vm.cpus': 1,
    'agentbrowser.endpoint': 'http://127.0.0.1:9223',
    'ui.fontSize': 14,
    'behavior.autoStartOnBoot': false,
    'behavior.keepScreenOn': false,
  },
};
const engineConfigPath = path.join(WEBAPP, 'engine-config.json');
await writeFile(engineConfigPath, `${JSON.stringify(engineConfig, null, 2)}\n`);
console.log(`engine-config.json written (${distroSource})`);

// ---------------------------------------------------------------------------
// 8. Summary.
// ---------------------------------------------------------------------------
step('webapp contents');
async function walk(dir, out) {
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) await walk(full, out);
    else out.push(full);
  }
}
const files = [];
await walk(WEBAPP, files);
files.sort();
let total = 0;
for (const f of files) {
  const s = await stat(f);
  total += s.size;
  console.log(`  ${path.relative(WEBAPP, f)} (${fmtSize(s.size)})`);
}
console.log(`\nwebapp total: ${files.length} files, ${fmtSize(total)}`);
