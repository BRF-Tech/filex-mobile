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
const { isLocalAddress, isLoopback, isPlainHttp, normalizeServerUrl, serverCandidates, serverLabel } = urls;
const { reachServer } = load('server-version', { './server-url': urls });

test('local addresses: this device, the private ranges and .local names, nothing public', () => {
  for (const host of ['localhost', 'LOCALHOST', '127.0.0.1', '127.8.9.10', '[::1]', '10.0.0.5', '172.16.0.1',
    '172.31.255.254', '192.168.1.10', 'nas.local', 'NAS.LOCAL', 'nas.local.']) {
    assert.ok(isLocalAddress(host), host);
  }
  for (const host of ['files.example.org', '172.15.0.1', '172.32.0.1', '192.169.1.1', '11.0.0.1', '8.8.8.8',
    'local', 'example.local.org', 'localhost.example.org', '100.96.0.1']) {
    assert.ok(!isLocalAddress(host), host);
  }
  assert.ok(isLoopback('127.0.0.1') && isLoopback('localhost') && isLoopback('[::1]'));
  assert.ok(!isLoopback('192.168.1.10') && !isLoopback('nas.local'));
});

test('a bare local address is tried over https, then http; a public one only over https', () => {
  assert.deepEqual(serverCandidates('localhost:5212'), ['https://localhost:5212', 'http://localhost:5212']);
  assert.deepEqual(serverCandidates(' 192.168.1.10:8080/filex/drive/ '),
    ['https://192.168.1.10:8080/filex', 'http://192.168.1.10:8080/filex']);
  assert.deepEqual(serverCandidates('nas.local'), ['https://nas.local', 'http://nas.local']);
  assert.deepEqual(serverCandidates('files.example.org'), ['https://files.example.org']);
  assert.deepEqual(serverCandidates('8.8.8.8:5212'), ['https://8.8.8.8:5212']);
  // A typed scheme is the person's choice and is kept as it is.
  assert.deepEqual(serverCandidates('https://localhost:5212'), ['https://localhost:5212']);
  assert.deepEqual(serverCandidates('HTTP://localhost:5212/admin/login'), ['http://localhost:5212']);
});

test('a typed http:// is kept for any server; a bare public name never becomes http', () => {
  for (const input of ['http://files.example.org', 'http://8.8.8.8:5212', 'http://172.32.0.1', 'http://10.0.2.2:5212/']) {
    assert.deepEqual(serverCandidates(input), [normalizeServerUrl(input)], input);
    assert.match(normalizeServerUrl(input), /^http:\/\//, input);
  }
  assert.equal(normalizeServerUrl('http://10.1.2.3:5212/drive/'), 'http://10.1.2.3:5212');
  for (const input of ['files.example.org', 'files.example.org:8443/filex']) {
    assert.ok(serverCandidates(input).every(url => url.startsWith('https://')), input);
  }
  for (const input of ['ftp://files.example.org', 'file:///etc', 'javascript://x']) {
    assert.throws(() => normalizeServerUrl(input), /http or https/, input);
  }
});

test('an http account is marked not encrypted wherever its address is shown', () => {
  assert.deepEqual(serverLabel('https://files.example.org/'), { text: 'files.example.org', insecure: false });
  assert.deepEqual(serverLabel('http://10.0.2.2:5212'), { text: 'http://10.0.2.2:5212', insecure: true });
  assert.ok(isPlainHttp(' HTTP://nas.local') && !isPlainHttp('https://nas.local') && !isPlainHttp('nas.local'));
  // Wired into every account line and under the address field, in both languages.
  const main = read('src/main.ts');
  for (const where of [/function setAppBar[\s\S]*?label\.insecure\) line\.append\(insecureMark\(\)/,
    /lines\.append\(email, server\);\s*if \(label\.insecure\) lines\.append\(insecureMark\(\)\)/,
    /function accountLine[\s\S]*?label\.insecure \? \[' ', insecureMark\(\)\]/,
    /function lock\([\s\S]*?accountLine\(account\)/, /function signedOut\([\s\S]*?accountLine\(account\)/,
    /\$\('#insecure-note'\)\.hidden = !isPlainHttp\(/, /\$\('#server'\)\.addEventListener\('input', addressChanged\)/, /function addressChanged[\s\S]*?updateInsecureNote\(\)/]) {
    assert.match(main, where);
  }
  assert.match(read('index.html'), /<p class="notice warn" id="insecure-note" role="status" hidden data-icon="warning"><span data-s="insecureNote">/);
  const strings = read('src/strings.ts');
  assert.match(strings, /insecure: 'Connection not encrypted'/);
  assert.match(strings, /insecure: 'Bağlantı şifresiz'/);
  assert.equal((strings.match(/insecureNote: '/g) ?? []).length, 2);
});

test('Android lets the chosen http server through: cleartext and the shell\'s mixed content', () => {
  assert.match(read('android/app/src/main/res/xml/network_security_config.xml'), /<base-config cleartextTrafficPermitted="true">/);
  assert.match(read('capacitor.config.ts'), /android: \{[\s\S]*?allowMixedContent: true/);
  // The shell itself stays on https://localhost.
  assert.doesNotMatch(read('capacitor.config.ts'), /androidScheme/);
});

function answering(reachable) {
  const asked = [];
  const request = async url => {
    asked.push(url);
    if (!reachable.some(base => url.startsWith(base))) throw new TypeError('Failed to fetch');
    return new Response(JSON.stringify({ release: '0.69.0' }), { headers: { 'content-type': 'application/json' } });
  };
  return { asked, request };
}

test('sign-in goes to the first address that answers', async () => {
  const plain = answering(['http://localhost:5212/']);
  assert.deepEqual(await reachServer('localhost:5212', plain.request),
    { server: 'http://localhost:5212', check: { kind: 'ok', release: '0.69.0' } });
  assert.deepEqual(plain.asked, ['https://localhost:5212/api/files/capabilities', 'http://localhost:5212/api/files/capabilities']);

  const secure = answering(['https://localhost:5212/']);
  assert.equal((await reachServer('localhost:5212', secure.request)).server, 'https://localhost:5212');
  assert.equal(secure.asked.length, 1, 'https answered: http is never tried');

  const none = answering([]);
  assert.deepEqual(await reachServer('files.example.org', none.request),
    { server: 'https://files.example.org', check: { kind: 'unreachable' } });
  assert.deepEqual(none.asked, ['https://files.example.org/api/files/capabilities'], 'a public name never falls back');
});

test('both error texts point to http:// for a server without a certificate', () => {
  const strings = read('src/strings.ts');
  for (const key of ['unavailable', 'serverUnreachable']) {
    const lines = strings.split('\n').filter(line => line.trimStart().startsWith(`${key}:`));
    assert.equal(lines.length, 2, key);
    for (const line of lines) assert.match(line, /http:\/\//, line);
  }
});

test('the shell styles its own surfaces, never the explorer it hosts', () => {
  // The explorer renders into #fx in the same document; a bare element rule
  // reaches its buttons and checkboxes too (a 20 px box grew to 44 px).
  const css = read('src/style.css').replace(/\/\*[\s\S]*?\*\//g, '');
  const selectors = [...css.matchAll(/([^{}]+)\{/g)].flatMap(m => m[1].split(',').map(s => s.trim()));
  for (const selector of selectors) {
    if (selector.startsWith('@')) continue;
    assert.doesNotMatch(selector, /^(?:button|input|label|select|textarea|h[1-6]|a|p|ul|ol|li|svg|img)\b/, selector);
  }
  const html = read('index.html');
  for (const id of ['unlock', 'signin-again']) assert.match(html, new RegExp(`id="${id}" class="primary"`));
  for (const id of ['locked-other', 'signout']) assert.match(html, new RegExp(`id="${id}" class="secondary"`));
});
