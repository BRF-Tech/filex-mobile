import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createServer } from 'vite';

// Kept folders: the page's half (src/offline.ts, src/main.ts) and its bridge
// to android/…/sync (FilexNativePlugin.java).
const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const vite = await createServer({ configFile: false, optimizeDeps: { noDiscovery: true }, server: { middlewareMode: true, hmr: false }, appType: 'custom' });
after(() => vite.close());
const offline = await vite.ssrLoadModule('/src/offline.ts');
const { s } = await vite.ssrLoadModule('/src/strings.ts');

const folder = (over = {}) => ({
  pinId: 3, path: 'Files://Team/Reports', name: 'Reports', status: 'idle', bytes: 0,
  heldUploads: 0, heldDeletes: 0, hasKey: true, ...over,
});

test('only a single folder in the Vue selection can be kept', () => {
  const dir = { type: 'dir', path: 'Files://Team/Reports', basename: 'Reports' };
  assert.deepEqual(offline.singleFolder([[dir]]), dir);
  assert.equal(offline.singleFile([[dir]]), null);
  for (const invalid of [null, [], [[]], [dir], [[dir, dir]], [[{ ...dir, type: 'file' }]], [[{ ...dir, path: '' }]]]) {
    assert.equal(offline.singleFolder(invalid), null);
  }
});

test('a kept folder says what it waits for before how it went', () => {
  const now = Date.UTC(2026, 11, 17, 12, 0);
  assert.equal(offline.folderLine(folder({ lastSync: undefined }), now), s.folderNever);
  assert.equal(offline.folderLine(folder({ status: 'queued' }), now), s.folderNever);
  assert.equal(offline.folderLine(folder({ status: 'queued', lastSync: now }), now), s.folderQueued);
  assert.equal(offline.folderLine(folder({ status: 'syncing' }), now), s.folderSyncing);
  assert.equal(offline.folderLine(folder({ status: 'error', lastSync: now }), now), s.folderError);
  assert.equal(offline.folderLine(folder({ status: 'remote_missing' }), now), s.folderGone);
  assert.equal(offline.folderLine(folder({ status: 'local_missing' }), now), s.folderLocalGone);
  assert.equal(offline.folderLine(folder({ status: 'auth_required' }), now), s.folderKeyGone);
  assert.equal(offline.folderLine(folder({ hasKey: false }), now), s.folderKeyGone);
  assert.equal(offline.folderLine(folder({ status: 'holding', heldUploads: 120 }), now), s.folderHeldUploads(120));
  // Deletions waiting come first, whatever the last pass did.
  assert.equal(offline.folderLine(folder({ status: 'error', heldDeletes: 30, hasKey: false }), now), s.folderHeldDeletes(30));
  assert.equal(offline.folderLine(folder({ lastSync: now - 60000 }), now, 'en-GB'), s.folderSynced(offline.syncedWhen(now - 60000, now, 'en-GB')));
  assert.match(offline.syncedWhen(now - 60000, now, 'en-GB'), /^\d\d:\d\d$/);
  assert.equal(offline.syncedWhen(now - 3 * 86400000, now, 'en-GB'), '14 Dec');
});

test('the choices a held or stopped folder offers', () => {
  assert.deepEqual(offline.folderChoices(folder()), []);
  assert.deepEqual(offline.folderChoices(folder({ heldDeletes: 9 })), ['delete', 'restore']);
  assert.deepEqual(offline.folderChoices(folder({ status: 'auth_required' })), ['resume']);
  assert.deepEqual(offline.folderChoices(folder({ hasKey: false })), ['resume']);
  assert.deepEqual(offline.folderChoices(folder({ status: 'holding', heldUploads: 101 })), ['upload']);
});

test('a refused folder key is told in the app’s words', () => {
  assert.equal(offline.folderError({ code: 'forbidden' }), s.folderForbidden);
  assert.equal(offline.folderError({ code: 'unreachable' }), s.folderUnreachable);
  assert.equal(offline.folderError({ code: 'refused' }), s.signedOut);
  assert.equal(offline.folderError(new Error('x')), s.folderFailed);
});

test('every native call the page makes exists on Android', () => {
  const java = read('android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java');
  const methods = new Set([...java.matchAll(/@PluginMethod\s+public (?:synchronized )?void (\w+)\(PluginCall/g)].map(m => m[1]));
  const used = new Set();
  for (const file of ['main.ts', 'offline.ts', 'account.ts', 'save.ts', 'share.ts', 'live.ts', 'settings.ts']) {
    for (const m of read(`src/${file}`).matchAll(/FilexNative\.(\w+)\(/g)) used.add(m[1]);
  }
  // Listeners are Capacitor's own.
  for (const other of ['addListener', 'removeAllListeners']) used.delete(other);
  for (const name of ['openAuth', 'closeAuth', 'keepFolder', 'folderPins', 'releaseFolder', 'forgetFolders', 'leftBehind', 'lockAccount', 'notificationPermission', 'setBackup', 'setPush', 'setSyncOptions', 'waitingSaves', 'unsentChanges', 'retrySaves', 'exportSave', 'dropSave']) {
    assert.ok(used.has(name), `the page calls ${name}`);
  }
  for (const name of used) assert.ok(methods.has(name), `FilexNativePlugin.java has @PluginMethod ${name}`);
});

test('sign-out lets the folder keys go before the account key, and the lock hides the folders', () => {
  const main = read('src/main.ts');
  const signOut = main.slice(main.indexOf('async function signOut('), main.indexOf('async function unlockToken('));
  // What only this phone has stays, is named on the Connect screen, and goes only when the person says so there.
  assert.match(signOut, /forgetFolders\(\{ account: keyOf\(account\), token: token \?\? undefined, keep \}\)/);
  const first = signOut.slice(0, signOut.indexOf('FilexNative.'));
  assert.match(first, /let keep = true;\s*const waits = await waitingWords\(keyOf\(account\)\);\s*if \(waits\) \{\s*show\(back\);\s*const said = await askOr\(waits, s\.signOut, s\.leftDelete\);\s*if \(!said\) return;\s*keep = said !== 'other';/);
  assert.match(signOut, /keep \}\)\.catch\(\(\) => null\)/);
  assert.match(signOut, /unsure = keep \? s\.filesLeftUnknown : s\.filesNotDeleted;/, 'a delete that did not happen is said as such');
  assert.match(signOut, /folders \? '' : unsure/, 'a phone that does not answer is told, not taken for empty');
  const left = main.slice(main.indexOf('async function renderLeft('), main.indexOf('async function renderLeft(') + 1600);
  assert.match(left, /leftBehind\(listAccounts\(\)\.map\(keyOf\)\)/);
  assert.match(left, /if \(!\(await ask\(s\.leftDeleteConfirm\(email\), s\.saveDrop, 'danger'\)\)\) return;[\s\S]*forgetFolders\(\{ account \}\)/);
  assert.equal(main.match(/forgetFolders\(/g).length, 2, 'no other call deletes them');
  assert.ok(signOut.indexOf('forgetFolders') > 0 && signOut.indexOf('forgetFolders') < signOut.indexOf('revokeToken('));
  const lock = main.slice(main.indexOf('function lock(account: Account)'), main.indexOf('async function unlock()'));
  assert.match(lock, /FilexNative\.lockAccount\(/);
  // The native relock waits as long as the page's.
  assert.match(main, /RELOCK_AFTER_MS = 5 \* 60 \* 1000/);
  assert.match(read('android/app/src/main/java/sh/brf/filex/sync/LockState.kt'), /RELOCK_AFTER_MS = 5L \* 60L \* 1000L/);
});

test('a save that waits says what for', async () => {
  const save = (over = {}) => ({ id: 'a', name: 'a.txt', path: 'Files://a.txt', unfinished: false, refused: false, made: 0, ...over });
  assert.equal(offline.saveLine(save()), s.saveWaiting);
  assert.equal(offline.saveLine(save({ unfinished: true })), s.saveUnfinished);
  assert.equal(offline.saveLine(save({ unfinished: true, refused: true })), s.saveRefused);
  assert.match(s.filesLeft(1), /^1 file is /);
  assert.match(s.filesLeft(3), /^3 files are /);
  assert.deepEqual(await offline.waitingSaves('x'), [], 'none outside the Android app');
  assert.deepEqual(await offline.leftBehind(['x']), []);
  assert.equal(await offline.waitingWords('x'), null);
  assert.equal(offline.shortEmail('someone@example.org'), 's…@example.org');
  assert.equal(offline.shortEmail('someone'), 's…');
  assert.equal(offline.leftWords(0, false), null);
  assert.equal(offline.leftWords(2, true), s.filesLeft(2));
  assert.equal(offline.leftWords(0, true), s.filesLeftUnknown);
});

test('files whose key the server ended are said to be here still, not to have failed or gone up', () => {
  const state = (over) => ({ active: false, done: 0, total: 3, failed: 0, ...over });
  assert.equal(offline.uploadWords(state({ done: 3 }), 0), s.uploaded(3));
  assert.equal(offline.uploadWords(state({ done: 1, refused: 2 }), 0), s.uploadsWaitForKey(2));
  assert.equal(offline.uploadWords(state({ refused: 1 }), 2), `${s.uploadsWaitForKey(1)} ${s.uploadsFailed(2)}`);
  // An app part from before says nothing of it.
  assert.equal(offline.uploadWords(state({ done: 1, failed: 2 }), 2), s.uploadsFailed(2));
});

test('changes that may be only on this phone are asked about, also when the phone cannot say', () => {
  assert.equal(offline.pendingWords({ uploads: 2, deletes: 1 }), s.folderPending(3));
  assert.equal(offline.pendingWords({ uploads: 0, unknown: true }), s.folderPendingUnknown);
  assert.equal(offline.pendingWords({ uploads: 1, unknown: true }), s.folderPending(1));
  assert.match(s.folderPendingUnknown, /could not tell.*is lost/);
  const settings = read('src/settings.ts');
  const off = settings.slice(settings.indexOf("on('set-files-on'"), settings.indexOf("on('set-wifi'"));
  assert.ok(off.indexOf('host.ask(pendingWords(now)') > 0 && off.indexOf('host.ask(pendingWords(now)') < off.indexOf('discard: true'));
});

test('the Files app provider is bound only by the system, and no foreground service is declared', () => {
  const manifest = read('android/app/src/main/AndroidManifest.xml');
  const provider = manifest.slice(manifest.indexOf('.sync.FolderDocumentsProvider'), manifest.indexOf('</provider>', manifest.indexOf('.sync.FolderDocumentsProvider')));
  assert.match(provider, /android:permission="android.permission.MANAGE_DOCUMENTS"/);
  assert.match(provider, /android.content.action.DOCUMENTS_PROVIDER/);
  assert.match(manifest, /POST_NOTIFICATIONS/);
  assert.match(manifest, /FOREGROUND_SERVICE" tools:node="remove"/);
  assert.doesNotMatch(manifest, /FOREGROUND_SERVICE_DATA_SYNC|foregroundServiceType/);
});
