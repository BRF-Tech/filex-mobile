import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');

// The module under test, compiled in memory with its imports supplied (as tests/qa/beta.test.mjs does).
function load(name, imports = {}, globals = {}) {
  const { outputText } = ts.transpileModule(read(`src/${name}.ts`), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const require = id => {
    assert.ok(Object.hasOwn(imports, id), `Unexpected import: ${id}`);
    return imports[id];
  };
  const exports = {};
  const deps = { require, fetch: () => assert.fail('Unexpected fetch'), ...globals };
  new Function('exports', ...Object.keys(deps), outputText)(exports, ...Object.values(deps));
  return exports;
}

const urls = load('server-url');
const base = 'https://files.example.org/team';

/** A server that answers capabilities and the revoke call as told, and records what it was asked. */
function server({ capabilities, revoke }) {
  const calls = [];
  const request = async (url, init = {}) => {
    calls.push({ url, method: init.method ?? 'GET', auth: init.headers?.Authorization });
    const answer = url.endsWith('/api/files/capabilities') ? capabilities : revoke;
    if (answer instanceof Error) throw answer;
    const [status, body] = answer;
    return new Response(body === undefined ? null : JSON.stringify(body), { status });
  };
  return { calls, request };
}

test('sign-out revokes the key where the server says it can, and only there', async () => {
  const { revokeToken } = load('revoke', { './server-url': urls });
  const cases = [
    [{ capabilities: [200, { token_self_revoke: true }], revoke: [200, { ok: true, id: 7 }] }, 'revoked', 2],
    [{ capabilities: [200, { token_self_revoke: true }], revoke: [401, { error: 'unauthorized' }] }, 'revoked', 2],
    [{ capabilities: [200, { token_self_revoke: true }], revoke: [405] }, 'unsupported', 2],
    [{ capabilities: [200, { token_self_revoke: true }], revoke: [403, { reason: 'app_token' }] }, 'unsupported', 2],
    [{ capabilities: [200, { token_self_revoke: true }], revoke: [400, { reason: 'token_required' }] }, 'unsupported', 2],
    [{ capabilities: [200, { token_self_revoke: true }], revoke: [500] }, 'failed', 2],
    [{ capabilities: [200, { token_self_revoke: true }], revoke: new TypeError('Failed to fetch') }, 'failed', 2],
    [{ capabilities: [200, { release: '0.69.1' }] }, 'unsupported', 1],
    [{ capabilities: [200, { token_self_revoke: 'yes' }] }, 'unsupported', 1],
    [{ capabilities: [503] }, 'failed', 1],
    [{ capabilities: new TypeError('Failed to fetch') }, 'failed', 1],
  ];
  for (const [answers, outcome, requests] of cases) {
    const { calls, request } = server(answers);
    assert.equal(await revokeToken(base, 'k-1', request), outcome, JSON.stringify(answers));
    assert.equal(calls.length, requests);
    assert.equal(calls[0].url, `${base}/api/files/capabilities`);
    assert.equal(calls[0].auth, undefined, 'capabilities are public: no key');
    if (requests === 2) {
      assert.deepEqual(calls[1], { url: `${base}/api/auth/token`, method: 'DELETE', auth: 'Bearer k-1' });
    }
  }
});

test('the server is told which phone a key is for, cleaned, or nothing', async () => {
  const opened = [];
  const data = new Map();
  const localStorage = { getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v), removeItem: k => data.delete(k) };
  const signin = load('signin', {
    './server-url': urls, '@capacitor/browser': { Browser: { open: async () => undefined } },
  }, { localStorage });
  const launch = async url => { opened.push(new URL(url)); };
  await signin.beginSignIn(base, false, launch, 'filex Android - Google Pixel 8');
  await signin.beginSignIn(base, false, launch, '  filex\u0000 Android\n-  X  ');
  await signin.beginSignIn(base, false, launch, '   ');
  await signin.beginSignIn(base, false, launch);
  await signin.beginSignIn(base, false, launch, 'x'.repeat(500));
  assert.equal(opened[0].searchParams.get('client'), 'filex Android - Google Pixel 8');
  assert.equal(opened[1].searchParams.get('client'), 'filex Android - X');
  assert.equal(opened[2].searchParams.has('client'), false);
  assert.equal(opened[3].searchParams.has('client'), false);
  assert.equal(opened[4].searchParams.get('client').length, 200);
  for (const url of opened) assert.ok(url.searchParams.get('desktop_state') && url.searchParams.get('desktop_challenge'));
});

function bridge({ cancel = false } = {}) {
  const log = [];
  const files = new Map();
  return {
    log,
    files,
    async pickSaveTarget({ name }) {
      log.push(['pick', name]);
      if (cancel) return {};
      files.set('t1', []);
      return { targetId: 't1' };
    },
    async targetWrite({ targetId, data }) {
      const bytes = Buffer.from(data, 'base64');
      log.push(['write', bytes.length]);
      files.get(targetId).push(bytes);
    },
    async targetClose({ targetId }) { log.push(['close', targetId]); },
    async targetAbort({ targetId }) { log.push(['abort', targetId]); files.delete(targetId); },
  };
}

const save = load('save', {
  '@capacitor/core': { Capacitor: { getPlatform: () => 'android' } },
  './native': { FilexNative: {}, hasNative: () => true },
}, { DOMException, btoa, TextEncoder, Blob });

test('the explorer’s save dialog writes the bytes it is given, in bridge-sized pieces', async () => {
  const native = bridge();
  const handle = await save.savePicker(native)({ suggestedName: 'report.pdf' });
  assert.equal(handle.name, 'report.pdf');
  const out = await handle.createWritable();
  const big = new Uint8Array(save.PIECE * 2 + 5).map((_, i) => i % 251);
  await out.write(big);
  await out.write(new Blob([new Uint8Array([1, 2, 3])]));
  await out.write({ type: 'write', data: new Uint8Array([4]).buffer });
  await out.write(new DataView(new Uint8Array([9, 8, 7]).buffer, 1, 2));
  await out.close();
  await out.close();
  const written = Buffer.concat(native.files.get('t1'));
  assert.deepEqual(written, Buffer.concat([Buffer.from(big), Buffer.from([1, 2, 3, 4, 8, 7])]));
  assert.deepEqual(native.log.filter(([op]) => op === 'write').map(([, n]) => n), [save.PIECE, save.PIECE, 5, 3, 1, 2]);
  assert.deepEqual(native.log.filter(([op]) => op === 'close'), [['close', 't1']]);
  await assert.rejects(out.write(new Uint8Array([1])), { name: 'InvalidStateError' });
});

test('a cancelled dialog is an AbortError; a stopped save is removed once', async () => {
  await assert.rejects(save.savePicker(bridge({ cancel: true }))({ suggestedName: 'a.txt' }), { name: 'AbortError' });
  const native = bridge();
  const handle = await save.savePicker(native)({ suggestedName: 'a.txt' });
  const out = await handle.createWritable();
  await out.write('half');
  await out.abort(new Error('network'));
  await handle.remove();
  assert.deepEqual(native.log.filter(([op]) => op === 'abort'), [['abort', 't1']]);
  assert.equal(native.files.has('t1'), false);
  await assert.rejects(out.write('more'), { name: 'InvalidStateError' });
  await assert.rejects(out.write({ type: 'seek', position: 0 }), { name: 'InvalidStateError' });
});

test('only this server’s download link becomes a save; every other window opens', () => {
  const server = 'https://files.example.org/team';
  const link = path => `${server}/api/files/manager?q=download&action=download&path=${encodeURIComponent(path)}`;
  assert.equal(save.downloadPathOf(link('Files://Docs/a & b.pdf'), server), 'Files://Docs/a & b.pdf');
  assert.equal(save.downloadPathOf(new URL(link('Files://x')), `${server}/`), 'Files://x');
  for (const [url, base] of [
    [link('Files://x'), 'https://other.example.org/team'],
    [link('Files://x').replace('/team/', '/other/'), server],
    [`${server}/api/files/manager?action=preview&path=Files%3A%2F%2Fx`, server],
    [`${server}/api/files/manager?action=download`, server],
    [`${server}/api/files/managerx?action=download&path=x`, server],
    [link('Files://x'), null],
    ['not a url', server],
    [undefined, server],
  ]) assert.equal(save.downloadPathOf(url, base), null, String(url));
  assert.equal(save.baseName('Files://Docs/a & b.pdf'), 'a & b.pdf');
  assert.equal(save.baseName('Files://top.txt'), 'top.txt');
  assert.equal(save.baseName('Files://'), 'download');

  const opened = [], saved = [];
  const window = { open: (...args) => { opened.push(args); return 'win'; } };
  const intercepting = load('save', {
    '@capacitor/core': { Capacitor: { getPlatform: () => 'android' } },
    './native': { FilexNative: {}, hasNative: () => true },
  }, { window });
  intercepting.interceptDownloads(() => server, path => saved.push(path));
  assert.equal(window.open(link('Files://Docs/r.pdf'), '_blank'), null);
  assert.equal(window.open('https://example.org/help', '_blank', 'noopener'), 'win');
  assert.deepEqual(saved, ['Files://Docs/r.pdf']);
  assert.deepEqual(opened, [['https://example.org/help', '_blank', 'noopener']]);
});

test('the suggested name is a file name and nothing more', () => {
  assert.equal(save.suggestedName('Q4 report.pdf'), 'Q4 report.pdf');
  assert.equal(save.suggestedName('../../etc/passwd'), 'passwd');
  assert.equal(save.suggestedName('a\\b\\c.txt'), 'c.txt');
  assert.equal(save.suggestedName('bad\nname\u0007.txt'), 'badname.txt');
  for (const name of [undefined, '', '..', '.', '/', 42]) assert.equal(save.suggestedName(name), 'download');
});

test('every sentence exists in both languages and Turkish keeps its letters', () => {
  const en = load('strings', {}, { navigator: { language: 'en-GB' } }).s;
  const tr = load('strings', {}, { navigator: { language: 'tr-TR' } }).s;
  assert.deepEqual(Object.keys(tr).sort(), Object.keys(en).sort());
  for (const [key, value] of Object.entries(tr)) {
    if (typeof value !== 'string') continue;
    assert.ok(value.trim(), key);
    assert.doesNotMatch(value, /\b(Cikis|cikis|Giris|giris|sifre|Sifre|anahtari|kilidi ac|yukle)\b/, `${key}: ASCII Turkish`);
  }
  assert.match(tr.revokeUnsupported, /API anahtarları/);
  assert.match(tr.biometricChanged, /parmak izi/);
  assert.equal(tr.signOut, 'Çıkış yap');
  assert.equal(tr.unlock, 'Kilidi aç');
});

test('the shell wires every new control it names', () => {
  const html = read('index.html');
  const main = read('src/main.ts');
  for (const id of ['locked', 'unlock', 'locked-other', 'workspace-signout', 'connect-note', 'signedout-reason']) {
    assert.match(html, new RegExp(`id="${id}"`), id);
    assert.match(main, new RegExp(`#${id}`), id);
  }
  for (const event of ['backButton', 'appStateChange', 'appUrlOpen']) assert.match(main, new RegExp(`'${event}'`));
});

test('the file view speaks the account language, else the phone language', async () => {
  const { accountLocaleOf, explorerLocale, readAccountLocale } = load('locale', { './server-url': urls });
  assert.equal(accountLocaleOf({ user: { locale: ' de ' } }), 'de');
  assert.equal(accountLocaleOf({ user: { locale: null } }), '');
  assert.equal(accountLocaleOf(null), '');
  assert.equal(explorerLocale('de', 'tr-TR'), 'de');
  assert.equal(explorerLocale('', 'tr-TR'), 'tr');
  assert.equal(explorerLocale('', 'en-GB'), 'en');
  assert.equal(explorerLocale('', ''), 'en');

  const asked = [];
  const answer = (status, body) => async (url, init) => {
    asked.push({ url, auth: init.headers.Authorization });
    return new Response(JSON.stringify(body), { status });
  };
  assert.equal(await readAccountLocale(base, 'k1', answer(200, { user: { locale: 'tr' } })), 'tr');
  assert.deepEqual(asked[0], { url: `${base}/api/auth/me`, auth: 'Bearer k1' });
  assert.equal(await readAccountLocale(base, 'k1', answer(401, {})), '');
  assert.equal(await readAccountLocale(base, 'k1', async () => { throw new TypeError('offline'); }), '');
});
