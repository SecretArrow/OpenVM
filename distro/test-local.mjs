#!/usr/bin/env node
// OpenVM distro — local proof harness (run manually, NEVER in CI).
//
// Boots the built image through the pinned unkernel SDK and asserts the
// SPEC's distro-e2e contract plus the image-format requirements from
// distro/README.md. This proves the KWDISTRO header / kwroot label /
// marker-file work BEFORE CI.
//
// Usage:
//   node distro/test-local.mjs
// Env:
//   OPENVM_DISTRO_PATH   image to boot  (default distro/out/openvm-distro.erofs)
//   UNKERNEL_PATH        unkernel entry (default the pinned local copy)
//   OPENVM_RAM_MIB       guest memory   (default 2048, unkernel's Node default)
//
// Node >= 24 required (unkernel requirement). No npm deps: node builtins only.
import { statSync } from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const UNKERNEL_PATH = process.env.UNKERNEL_PATH
  ?? '/home/z/my-project/scripts/enginetest/node_modules/unkernel/dist/node.mjs';
const IMG = process.env.OPENVM_DISTRO_PATH
  ?? path.join(HERE, 'out', 'openvm-distro.erofs');
const RAM_MIB = Number(process.env.OPENVM_RAM_MIB ?? 2048);
const EXEC_TIMEOUT_MS = Number(process.env.OPENVM_EXEC_TIMEOUT_MS ?? 180000);

let ok = 0, failed = 0;
const check = (name, pass, detail) => {
  if (pass) { ok++; console.log(`[pass] ${name}${detail ? ` -> ${detail}` : ''}`); }
  else { failed++; console.error(`[FAIL] ${name}${detail ? ` -> ${detail}` : ''}`); }
};

if (!statSync(IMG, { throwIfNoEntry: false })) {
  console.error(`image not found: ${IMG}`);
  console.error('build it first: distro/build-docker.sh  (or set OPENVM_DISTRO_PATH)');
  process.exit(1);
}
console.log(`booting ${IMG} (memory ${RAM_MIB} MiB, unkernel from ${UNKERNEL_PATH})`);

const { createKernel, directBackend } = await import(UNKERNEL_PATH);
const vm = await createKernel({ distro: IMG, net: directBackend(), cpus: 1, memoryMiB: RAM_MIB });
console.log('[boot ok]');

const exec = async (file, args) => {
  let timer;
  const timeout = new Promise((_, rej) => {
    timer = setTimeout(() => rej(new Error(`exec ${file} timed out after ${EXEC_TIMEOUT_MS} ms`)), EXEC_TIMEOUT_MS);
  });
  try {
    return await Promise.race([vm.exec(file, args), timeout]);
  } finally { clearTimeout(timer); }
};
const run = async (file, args = []) => {
  try {
    const r = await exec(file, args);
    console.log(`$ ${[file, ...args].join(' ')}  (exit=${r.exitCode})`);
    if (r.stdout?.trim()) console.log(r.stdout.trimEnd());
    if (r.stderr?.trim()) console.log('[stderr] ' + r.stderr.trimEnd());
    return r;
  } catch (e) {
    console.error(`$ ${[file, ...args].join(' ')}  threw: ${e?.message ?? e}`);
    return { stdout: '', stderr: String(e), exitCode: -1 };
  }
};

try {
  let r = await run('uname', ['-a']);
  check('uname says unkernel 7.3.8 aarch64',
    r.exitCode === 0 && /unkernel 7\.3\.8/.test(r.stdout) && /aarch64/.test(r.stdout), r.stdout.trim());

  r = await run('python3', ['--version']);
  check('python3 --version reports Python 3',
    r.exitCode === 0 && /^Python 3\./.test(r.stdout.trim()), r.stdout.trim());

  r = await run('opencode', ['--version']);
  check('opencode --version reports 2.4.6',
    r.exitCode === 0 && /2\.4\.6/.test(r.stdout), r.stdout.trim());

  r = await run('agent-browser', ['--version']);
  check('agent-browser --version exits 0 with output',
    r.exitCode === 0 && r.stdout.trim().length > 0, r.stdout.trim());

  r = await run('cat', ['/usr/lib/kw-distro']);
  check('/usr/lib/kw-distro is "openvm"', r.exitCode === 0 && r.stdout.trim() === 'openvm', r.stdout.trim());

  r = await run('cat', ['/usr/lib/kw-image']);
  check('/usr/lib/kw-image matches openvm-<version>-<hash16>',
    r.exitCode === 0 && /^openvm-\d+\.\d+\.\d+-[0-9a-f]{16}$/.test(r.stdout.trim()), r.stdout.trim());

  r = await run('cat', ['/etc/openvm/openvm-manifest.json']);
  let manifest = null;
  try { manifest = JSON.parse(r.stdout); } catch {}
  check('openvm-manifest.json is valid JSON with pinned components',
    manifest?.name === 'openvm-distro' && manifest?.components?.opencode === '2.4.6'
      && manifest?.components?.agent-browser === '0.45.0'
      && /^3\./.test(manifest?.components?.python3 ?? ''),
    manifest ? `${manifest.name} ${manifest.version}` : 'unparseable');

  r = await run('cat', ['/etc/profile.d/openvm.sh']);
  check('profile.d/openvm.sh exports AGENT_BROWSER_ENDPOINT default',
    r.exitCode === 0 && /AGENT_BROWSER_ENDPOINT.*127\.0\.0\.1:9223/.test(r.stdout));

  r = await run('sh', ['-c', 'mount | grep " erofs " | grep distro']);
  check('distro image is mounted read-only as erofs', r.exitCode === 0, r.stdout.trim());

  r = await run('cat', ['/run/kw-base']);
  check('base initramfs accepted the image (name=openvm fstype=erofs)',
    r.exitCode === 0 && /^name=openvm$/m.test(r.stdout) && /^fstype=erofs$/m.test(r.stdout),
    r.stdout.trim().replace(/\n/g, '; '));
} finally {
  try { await vm.stop?.(); } catch {}
}

console.log(`\n${ok} passed, ${failed} failed`);
process.exit(failed === 0 ? 0 : 1);
