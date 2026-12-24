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
const versions = load('server-version', { './server-url': urls });
const { parseRelease, compareReleases, checkServer, MINIMUM_SERVER } = versions;
const cmp = (a, b) => compareReleases(parseRelease(a), parseRelease(b));

test('releases parse as the server prints them, nothing else does', () => {
  assert.deepEqual(parseRelease('0.66.0'), { core: [0, 66, 0], pre: [] });
  assert.deepEqual(parseRelease(' v0.68.2 '), { core: [0, 68, 2], pre: [] });
  assert.deepEqual(parseRelease('0.67.0-rc.1'), { core: [0, 67, 0], pre: ['rc', '1'] });
  assert.deepEqual(parseRelease('1.0.0+abc123'), { core: [1, 0, 0], pre: [] });
  for (const bad of ['', '0.66', '0.66.0.1', '01.2.3', 'v', 'latest', '0.66.0-', '0.66.0 (abc1234)']) {
    assert.equal(parseRelease(bad), null, bad);
  }
});

test('comparison is numeric and follows SemVer pre-release precedence', () => {
  assert.ok(cmp('0.66.0', '0.9.12') > 0, 'minor is a number, not text');
  assert.ok(cmp('1.0.0', '0.66.0') > 0);
  assert.ok(cmp('0.66.1', '0.66.0') > 0);
  assert.equal(cmp('v0.66.0', '0.66.0+build'), 0);
  assert.ok(cmp('0.66.0-rc.1', '0.66.0') < 0, 'a pre-release comes before its release');
  assert.ok(cmp('0.66.0-rc.2', '0.66.0-rc.1') > 0);
  assert.ok(cmp('0.66.0-rc.10', '0.66.0-rc.2') > 0, 'numeric identifiers compare as numbers');
  assert.ok(cmp('0.66.0-alpha', '0.66.0-beta') < 0);
  assert.ok(cmp('0.66.0-1', '0.66.0-alpha') < 0, 'numeric identifiers sort before text');
  assert.ok(cmp('0.66.0-alpha', '0.66.0-alpha.1') < 0, 'fewer identifiers sort first');
  assert.ok(cmp('0.65.9', '0.66.0-alpha') < 0);
});

test('the floor sits inside filex\'s compatibility window and never below the first release that says its version', () => {
  const floor = parseRelease(MINIMUM_SERVER);
  assert.ok(floor);
  // 0.54.0 is the first filex with `release` in its capabilities; an older one cannot be identified.
  assert.ok(compareReleases(floor, parseRelease('0.54.0')) >= 0);
  // The window is at least 6 minors wide (backend/internal/compat/windows.json in filex).
  const explorer = parseRelease(JSON.parse(read('package.json')).dependencies['@brftech/filex']);
  assert.ok(explorer, 'the explorer is pinned to an exact version');
  assert.equal(explorer.core[0], floor.core[0]);
  assert.ok(explorer.core[1] - floor.core[1] >= 6, `floor ${MINIMUM_SERVER} is less than 6 minors behind the explorer`);
});

function server(answer) {
  const calls = [];
  const request = async (url, options) => {
    calls.push({ url, options });
    if (answer instanceof Error) throw answer;
    return answer();
  };
  return { calls, request };
}
const json = (body, status = 200) => () => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const base = 'https://qa.example.org:8443/team/cloud';

test('a server at or above the floor passes; the request carries no credentials', async () => {
  for (const release of ['0.66.0', 'v0.68.2', MINIMUM_SERVER, '1.0.0-beta.1']) {
    const { calls, request } = server(json({ release, version: `${release} (abc1234)` }));
    assert.deepEqual(await checkServer(base, request), { kind: 'ok', release });
    assert.equal(calls[0].url, `${base}/api/files/capabilities`);
    assert.equal(calls[0].options.credentials, 'omit');
    assert.equal(calls[0].options.headers.Authorization, undefined);
  }
});

test('a server below the floor is refused with its own release named', async () => {
  for (const release of ['0.53.9', '0.9.0', '0.54.0-rc.1']) {
    assert.deepEqual(await checkServer(base, server(json({ release })).request), { kind: 'old', release });
  }
});

test('a server from source (no release number) is not refused', async () => {
  assert.deepEqual(await checkServer(base, server(json({ release: '0.1.0-dev' })).request), { kind: 'ok', release: '0.1.0-dev' });
});

test('no release, no capabilities or no answer: told apart, never taken for a pass', async () => {
  const cases = [
    [json({ version: '0.40.0' }), 'unknown'],
    [json({ release: 'latest' }), 'unknown'],
    [json({ release: 66 }), 'unknown'],
    [json({ error: 'not found' }, 404), 'unknown'],
    [() => new Response('<html>proxy</html>', { headers: { 'content-type': 'text/html' } }), 'unknown'],
    [new TypeError('Failed to fetch'), 'unreachable'],
  ];
  for (const [answer, kind] of cases) {
    assert.deepEqual(await checkServer(base, server(answer).request), { kind });
  }
});

test('both languages say which filex the server runs and which the app needs', () => {
  const en = load('strings', { './own-texts': load('own-texts') }, { navigator: { language: 'en-GB' } }).s;
  const tr = load('strings', { './own-texts': load('own-texts') }, { navigator: { language: 'tr-TR' } }).s;
  assert.equal(en.serverTooOld('0.53.0', '0.54.0'),
    'This server runs filex 0.53.0. The app needs filex 0.54.0 or later: ask the server administrator to update it.');
  assert.equal(tr.serverTooOld('0.53.0', '0.54.0'),
    'Bu sunucuda filex 0.53.0 çalışıyor. Uygulama en az filex 0.54.0 istiyor: sunucu yöneticisinden güncellemesini iste.');
  for (const s of [en, tr]) {
    assert.match(s.serverUnknown('0.54.0'), /0\.54\.0/);
    assert.ok(s.serverUnreachable && s.liveStopped);
  }
  assert.match(tr.serverUnknown('0.54.0'), /sürümünden eski/);
  assert.match(tr.liveStopped, /beklenmedik biçimde durdu/);
});
