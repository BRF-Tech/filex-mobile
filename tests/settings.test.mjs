import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createServer } from 'vite';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const vite = await createServer({ configFile: false, optimizeDeps: { noDiscovery: true }, server: { middlewareMode: true, hmr: false }, appType: 'custom' });
after(() => vite.close());
const { backupWords, pushWords, refusalWords, withHeard } = await vite.ssrLoadModule('/src/settings.ts');
const { s } = await vite.ssrLoadModule('/src/strings.ts');

const backup = (over = {}) => ({
  supported: true, enabled: true, folder: 'Files://Camera/Pixel', wifiOnly: true, chargingOnly: false, includeVideos: false,
  lastRun: 5, pending: 0, uploaded: 3, failed: 0, access: 'all', state: 'idle', ...over,
});

test('the backup says what it is at', () => {
  const words = over => backupWords(backup(over), ms => `t${ms}`);
  assert.equal(words({ enabled: false }), '');
  assert.equal(words({ enabled: false, keyLeft: true }), s.backupKeyLeft, 'off, and its key is still valid on the server');
  assert.equal(words({ keyLeft: true }), `${s.backupDone('t5')} ${s.backupKeyLeft}`);
  assert.equal(words({}), s.backupDone('t5'));
  assert.equal(words({ lastRun: null }), s.backupNever);
  assert.equal(words({ state: 'running', pending: 2 }), s.backupRunning(2));
  assert.equal(words({ state: 'waiting', pending: 2 }), s.backupWaiting(2));
  assert.equal(words({ state: 'error', pending: 2 }), s.backupError);
  assert.equal(words({ access: 'none', state: 'waiting' }), s.backupNoAccess);
  assert.equal(words({ access: 'some', failed: 1 }), `${s.backupDone('t5')} ${s.backupFailed(1)} ${s.backupSome}`);
});

test('a key that ended before the settings were on the screen is not said to be left', () => {
  const asked = backup({ keyLeft: true, pending: 2 });
  assert.deepEqual(withHeard(asked, backup({ keyLeft: false, pending: 9 })), { ...asked, keyLeft: false });
  assert.deepEqual(withHeard(asked, backup({ keyLeft: true })), asked);
  assert.equal(withHeard(asked, null), asked, 'nothing was heard');
  assert.equal(withHeard(null, asked), null, 'a build without the backup');
});

test('notifications that cannot come say why', () => {
  const words = over => pushWords({ supported: true, enabled: false, reason: null, distributor: null, ...over });
  assert.equal(words({}), '');
  assert.equal(words({ enabled: true, distributor: 'ntfy' }), s.pushThrough('ntfy'));
  assert.equal(words({ reason: 'server' }), s.pushServer);
  assert.equal(words({ reason: 'no-distributor' }), s.pushNoDistributor);
  assert.equal(words({ reason: 'permission' }), s.pushPermission);
  assert.equal(words({ enabled: true, distributor: 'ntfy', reason: 'failed' }), s.pushFailed);
  assert.equal(words({ reason: 'left' }), s.pushLeft);
  assert.match(s.pushNoDistributor, /UnifiedPush/);
  assert.equal(refusalWords('encrypted'), s.backupEncrypted);
  assert.equal(refusalWords(undefined), s.setFailed);
});

test('the settings are a sheet of the shell: Back and Escape close it, every switch has its words', () => {
  const html = read('index.html');
  const main = read('src/main.ts');
  assert.match(main, /function closeShellLayer[\s\S]*?#settings-sheet'\)\.hidden\) \{\s*settings\.close\(\)/);
  assert.match(main, /\['settings-sheet', settings\.close\]/);
  const sheet = html.slice(html.indexOf('id="settings-sheet"'), html.indexOf('id="transfer"'));
  const switches = [...sheet.matchAll(/<input id="([\w-]+)" type="checkbox" role="switch"/g)].map(([, id]) => id);
  assert.equal(switches.length, 7);
  for (const id of switches) assert.ok(read('src/settings.ts').includes(`'${id}'`), id);
  assert.doesNotMatch(sheet, /<select/);
  for (const [, key] of sheet.matchAll(/data-s="(\w+)"/g)) assert.equal(typeof s[key], 'string', key);
});
