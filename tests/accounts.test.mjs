import { test, after, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'vite';

const vite = await createServer({ configFile: false, optimizeDeps: { noDiscovery: true }, server: { middlewareMode: true, hmr: false }, appType: 'custom' });
after(() => vite.close());
const accounts = await vite.ssrLoadModule('/src/account.ts');
const storage = new Map();
globalThis.localStorage = {
  getItem: key => storage.get(key) ?? null,
  setItem: (key, value) => storage.set(key, value),
  removeItem: key => storage.delete(key),
};
const a = { serverUrl: 'https://files.example.org', email: 'one@example.org' };
const b = { ...a, serverUrl: 'https://files.example.org/other' };
const c = { ...a, email: 'two@example.org' };
beforeEach(() => storage.clear());

test('biometric rejection does not persist the account or fall back to memory', async () => {
  const locked = { ...a, biometric: true };
  await assert.rejects(accounts.saveAccount(locked, 'never-save'));
  assert.equal(accounts.loadAccount(), null);
  assert.equal(await accounts.readToken(locked), null);
});

test('only a single file in the Vue selection can be downloaded', async () => {
  const { singleFile } = await vite.ssrLoadModule('/src/offline.ts');
  const file = { type: 'file', path: 'store://notes.txt', basename: 'notes.txt' };
  assert.deepEqual(singleFile([[file]]), file);
  for (const invalid of [null, [], [[]], [file], [[file, file]], [[{...file, type: 'dir'}]]]) {
    assert.equal(singleFile(invalid), null);
  }
});

test('a cold launch keeps only a live sign-in attempt', async () => {
  const { savePending, loadPending, parseAuthLink } = await vite.ssrLoadModule('/src/signin.ts');
  const attempt = { state: 's', serverUrl: a.serverUrl, verifier: 'v', startedAt: Date.now(), biometric: true };
  savePending(attempt);
  assert.deepEqual(loadPending(), attempt);
  assert.deepEqual(parseAuthLink('filex://auth?state=s&code=c'), { state: 's', code: 'c' });
  savePending({ ...attempt, startedAt: Date.now() - 610000 });
  assert.equal(loadPending(), null);
  assert.equal(storage.size, 0);
});

test('in-memory fallback never crosses account boundaries', async () => {
  await accounts.saveAccount(a, 'A-secret');
  assert.equal(await accounts.readToken(b), null);
  await accounts.saveAccount(b, 'B-secret');
  await accounts.saveAccount(c, 'C-secret');
  assert.equal(await accounts.readToken(a), 'A-secret');
  assert.equal(await accounts.readToken(b), 'B-secret');
  assert.equal(await accounts.readToken(c), 'C-secret');
  assert.doesNotMatch(JSON.stringify([...storage]), /-secret/);
  await accounts.forgetAccount(a);
  await accounts.forgetAccount(b);
  await accounts.forgetAccount(c);
});

test('PoC account survives adding a second server; forget removes just one entry', async () => {
  storage.set('filex.mobile.account', JSON.stringify(a));
  await accounts.saveAccount(b, 'B');
  await accounts.saveAccount(b, 'new-B');
  assert.deepEqual(accounts.listAccounts(), [b, a]);
  assert.equal(await accounts.readToken(b), 'new-B');
  accounts.selectAccount(a);
  assert.deepEqual(accounts.loadAccount(), a);
  await accounts.forgetAccount(b);
  assert.equal(await accounts.readToken(b), null);
  assert.deepEqual(accounts.listAccounts(), [a]);
  assert.throws(() => accounts.selectAccount(b));
  await accounts.forgetAccount(a);
  assert.equal(accounts.loadAccount(), null);
});

test('bad metadata cannot select a different account', () => {
  storage.set('filex.mobile.account', '{');
  storage.set('filex.mobile.accounts', '[null,{},1]');
  assert.equal(accounts.loadAccount(), null);
  assert.deepEqual(accounts.listAccounts(), []);
});
