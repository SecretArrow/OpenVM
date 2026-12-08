/* OpenVM desktop — unit tests for the pure bridge protocol helpers.
 * Pure node:test; no Electron import anywhere under test. */
import test from 'node:test';
import assert from 'node:assert/strict';

import {
  CONFIG_LIMITS,
  DEFAULT_CONFIG,
  encodeUiMessage,
  isValidConfig,
  parseEngineMessage
} from '../../bridge-protocol.mjs';

/* ---------------- encodeUiMessage: valid ---------------- */

test('encodeUiMessage: input round-trips exactly', () => {
  const s = encodeUiMessage({ t: 'input', data: 'ls -la\r' });
  assert.equal(s, '{"t":"input","data":"ls -la\\r"}');
  assert.deepEqual(JSON.parse(s), { t: 'input', data: 'ls -la\r' });
});

test('encodeUiMessage: input accepts empty data', () => {
  assert.equal(encodeUiMessage({ t: 'input', data: '' }), '{"t":"input","data":""}');
});

test('encodeUiMessage: resize keeps integer cols/rows', () => {
  const s = encodeUiMessage({ t: 'resize', cols: 80, rows: 24 });
  assert.deepEqual(JSON.parse(s), { t: 'resize', cols: 80, rows: 24 });
});

test('encodeUiMessage: exec keeps file and args', () => {
  const s = encodeUiMessage({ t: 'exec', file: 'uname', args: ['-a'] });
  assert.deepEqual(JSON.parse(s), { t: 'exec', file: 'uname', args: ['-a'] });
});

test('encodeUiMessage: exec defaults missing args to empty array', () => {
  const s = encodeUiMessage({ t: 'exec', file: 'top' });
  assert.deepEqual(JSON.parse(s), { t: 'exec', file: 'top', args: [] });
});

test('encodeUiMessage: config passes a valid config through', () => {
  const s = encodeUiMessage({ t: 'config', config: DEFAULT_CONFIG });
  assert.deepEqual(JSON.parse(s), { t: 'config', config: DEFAULT_CONFIG });
});

test('encodeUiMessage: stop and ping are exact', () => {
  assert.equal(encodeUiMessage({ t: 'stop' }), '{"t":"stop"}');
  assert.equal(encodeUiMessage({ t: 'ping' }), '{"t":"ping"}');
});

/* ---------------- encodeUiMessage: invalid ---------------- */

test('encodeUiMessage: rejects non-objects and unknown types', () => {
  assert.throws(() => encodeUiMessage(null), TypeError);
  assert.throws(() => encodeUiMessage('input'), TypeError);
  assert.throws(() => encodeUiMessage(['input']), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'nope' }), TypeError);
  assert.throws(() => encodeUiMessage({}), TypeError);
  /* engine→UI types are not valid in the UI→encoder direction */
  assert.throws(() => encodeUiMessage({ t: 'out', data: 'aGk=' }), TypeError);
});

test('encodeUiMessage: input requires string data', () => {
  assert.throws(() => encodeUiMessage({ t: 'input' }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'input', data: 42 }), TypeError);
});

test('encodeUiMessage: resize requires integer cols/rows in range', () => {
  assert.throws(() => encodeUiMessage({ t: 'resize', cols: 80.5, rows: 24 }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'resize', cols: 80, rows: 0 }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'resize', cols: 1001, rows: 24 }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'resize', cols: '80', rows: 24 }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'resize' }), TypeError);
});

test('encodeUiMessage: exec validates file and args', () => {
  assert.throws(() => encodeUiMessage({ t: 'exec' }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'exec', file: '' }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'exec', file: 'ls', args: 'ls' }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'exec', file: 'ls', args: [1] }), TypeError);
  assert.throws(
    () => encodeUiMessage({ t: 'exec', file: 'ls', args: new Array(CONFIG_LIMITS.maxExecArgs + 1).fill('x') }),
    TypeError
  );
});

test('encodeUiMessage: config requires a valid config object', () => {
  assert.throws(() => encodeUiMessage({ t: 'config' }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'config', config: { vm: { cpus: 9 } } }), TypeError);
  assert.throws(() => encodeUiMessage({ t: 'config', config: 'x' }), TypeError);
});

/* ---------------- parseEngineMessage: valid ---------------- */

test('parseEngineMessage: out with base64 data', () => {
  const msg = parseEngineMessage('{"t":"out","data":"aGVsbG8="}');
  assert.deepEqual(msg, { t: 'out', data: 'aGVsbG8=' });
});

test('parseEngineMessage: strips unknown extra fields from out', () => {
  const msg = parseEngineMessage('{"t":"out","data":"aGk=","evil":"<script>"}');
  assert.deepEqual(msg, { t: 'out', data: 'aGk=' });
});

test('parseEngineMessage: exit with integer code', () => {
  assert.deepEqual(parseEngineMessage('{"t":"exit","code":0}'), { t: 'exit', code: 0 });
  assert.deepEqual(parseEngineMessage('{"t":"exit","code":-1}'), { t: 'exit', code: -1 });
});

test('parseEngineMessage: status with progress and message', () => {
  const msg = parseEngineMessage(
    '{"t":"status","state":"booting","progress":42,"message":"menyiapkan rootfs"}'
  );
  assert.deepEqual(msg, { t: 'status', state: 'booting', progress: 42, message: 'menyiapkan rootfs' });
});

test('parseEngineMessage: status tolerates missing progress/message', () => {
  assert.deepEqual(parseEngineMessage('{"t":"status","state":"running"}'), { t: 'status', state: 'running' });
});

test('parseEngineMessage: log, pong, ready', () => {
  assert.deepEqual(parseEngineMessage('{"t":"log","line":"boot selesai"}'), { t: 'log', line: 'boot selesai' });
  assert.deepEqual(parseEngineMessage('{"t":"pong"}'), { t: 'pong' });
  assert.deepEqual(parseEngineMessage('{"t":"ready"}'), { t: 'ready' });
});

test('parseEngineMessage: config echo passes a plain object through', () => {
  const msg = parseEngineMessage('{"t":"config","config":{"vm":{"ramMiB":256}}}');
  assert.deepEqual(msg, { t: 'config', config: { vm: { ramMiB: 256 } } });
});

/* ---------------- parseEngineMessage: invalid ---------------- */

test('parseEngineMessage: returns null for malformed input', () => {
  assert.equal(parseEngineMessage('not json'), null);
  assert.equal(parseEngineMessage('{"t":"out","data":'), null);
  assert.equal(parseEngineMessage('42'), null);
  assert.equal(parseEngineMessage('"str"'), null);
  assert.equal(parseEngineMessage('[]'), null);
  assert.equal(parseEngineMessage('{"t":"nope"}'), null);
  assert.equal(parseEngineMessage('{}'), null);
  assert.equal(parseEngineMessage(null), null);
  assert.equal(parseEngineMessage(undefined), null);
  assert.equal(parseEngineMessage(123), null);
  assert.equal(parseEngineMessage({ t: 'ready' }), null);
});

test('parseEngineMessage: out rejects non-base64 data', () => {
  assert.equal(parseEngineMessage('{"t":"out","data":"!!!"}'), null);
  assert.equal(parseEngineMessage('{"t":"out"}'), null);
  assert.equal(parseEngineMessage('{"t":"out","data":42}'), null);
});

test('parseEngineMessage: exit rejects non-integer code', () => {
  assert.equal(parseEngineMessage('{"t":"exit","code":0.5}'), null);
  assert.equal(parseEngineMessage('{"t":"exit","code":"0"}'), null);
  assert.equal(parseEngineMessage('{"t":"exit"}'), null);
});

test('parseEngineMessage: status rejects bad state/progress', () => {
  assert.equal(parseEngineMessage('{"t":"status","state":"paused"}'), null);
  assert.equal(parseEngineMessage('{"t":"status"}'), null);
  assert.equal(parseEngineMessage('{"t":"status","state":"booting","progress":101}'), null);
  assert.equal(parseEngineMessage('{"t":"status","state":"booting","progress":-1}'), null);
  assert.equal(parseEngineMessage('{"t":"status","state":"booting","progress":"42"}'), null);
  assert.equal(parseEngineMessage('{"t":"status","state":"booting","message":42}'), null);
});

test('parseEngineMessage: log rejects missing/non-string line', () => {
  assert.equal(parseEngineMessage('{"t":"log"}'), null);
  assert.equal(parseEngineMessage('{"t":"log","line":42}'), null);
});

test('parseEngineMessage: config rejects non-object config', () => {
  assert.equal(parseEngineMessage('{"t":"config"}'), null);
  assert.equal(parseEngineMessage('{"t":"config","config":"x"}'), null);
  assert.equal(parseEngineMessage('{"t":"config","config":[1]}'), null);
});

/* ---------------- isValidConfig ---------------- */

test('isValidConfig: default and partial configs are valid', () => {
  assert.equal(isValidConfig(DEFAULT_CONFIG), true);
  assert.equal(isValidConfig({}), true); /* empty merge update */
  assert.equal(isValidConfig({ vm: { ramMiB: 256 } }), true);
  assert.equal(isValidConfig({ ui: { fontSize: 16 }, behavior: { keepScreenOn: true } }), true);
});

test('isValidConfig: rejects structurally wrong values', () => {
  assert.equal(isValidConfig(null), false);
  assert.equal(isValidConfig('config'), false);
  assert.equal(isValidConfig([]), false);
  assert.equal(isValidConfig({ vm: 'x' }), false);
  assert.equal(isValidConfig({ vm: null }), false);
  assert.equal(isValidConfig({ ui: [] }), false);
  assert.equal(isValidConfig({ behavior: { autoStartOnBoot: 'yes' } }), false);
  assert.equal(isValidConfig({ behavior: { keepScreenOn: 1 } }), false);
  assert.equal(isValidConfig({ net: { mode: 3 } }), false);
  assert.equal(isValidConfig({ agentbrowser: { endpoint: 'not a url' } }), false);
  assert.equal(isValidConfig({ agentbrowser: { endpoint: 'ftp://127.0.0.1:9223' } }), false);
  assert.equal(isValidConfig({ agentbrowser: { endpoint: 80 } }), false);
});

test('isValidConfig: enforces pinned numeric ranges', () => {
  assert.equal(isValidConfig({ vm: { cpus: 0 } }), false);
  assert.equal(isValidConfig({ vm: { cpus: 5 } }), false);
  assert.equal(isValidConfig({ vm: { cpus: 2.5 } }), false);
  assert.equal(isValidConfig({ vm: { cpus: 4 } }), true);

  assert.equal(isValidConfig({ vm: { ramMiB: 64 } }), false);
  assert.equal(isValidConfig({ vm: { ramMiB: 9000 } }), false);
  assert.equal(isValidConfig({ vm: { ramMiB: '512' } }), false);
  assert.equal(isValidConfig({ vm: { ramMiB: 512 } }), true);

  assert.equal(isValidConfig({ ui: { fontSize: 11 } }), false);
  assert.equal(isValidConfig({ ui: { fontSize: 21 } }), false);
  assert.equal(isValidConfig({ ui: { fontSize: 20 } }), true);
  assert.equal(isValidConfig({ ui: { fontSize: 12 } }), true);
});

test('isValidConfig: tolerates unknown keys (forward compatible)', () => {
  assert.equal(isValidConfig({ vm: { ramMiB: 512, future: 'x' } }), true);
  assert.equal(isValidConfig({ unknownSection: { a: 1 } }), true);
});

/* ---------------- sanity: limits vs SPEC defaults ---------------- */

test('CONFIG_LIMITS contains the SPEC defaults', () => {
  const { ramMiBMin, ramMiBMax, cpusMin, cpusMax, fontSizeMin, fontSizeMax } = CONFIG_LIMITS;
  assert.ok(DEFAULT_CONFIG.vm.ramMiB >= ramMiBMin && DEFAULT_CONFIG.vm.ramMiB <= ramMiBMax);
  assert.ok(DEFAULT_CONFIG.vm.cpus >= cpusMin && DEFAULT_CONFIG.vm.cpus <= cpusMax);
  assert.ok(DEFAULT_CONFIG.ui.fontSize >= fontSizeMin && DEFAULT_CONFIG.ui.fontSize <= fontSizeMax);
  assert.equal(DEFAULT_CONFIG.agentbrowser.endpoint, 'http://127.0.0.1:9223');
});
