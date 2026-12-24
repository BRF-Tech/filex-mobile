import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash, webcrypto } from 'node:crypto';
import { readFileSync } from 'node:fs';
import jsQRModule from 'jsqr';
import qrcode from 'qrcode-generator';
import ts from 'typescript';

const jsQR = jsQRModule.default ?? jsQRModule;

/** A module of src, compiled in memory with its imports supplied. */
function load(name, imports = {}, globals = {}) {
  const { outputText } = ts.transpileModule(readFileSync(new URL(`../src/${name}.ts`, import.meta.url), 'utf8'), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const exports = {};
  const deps = { require: (id) => imports[id] ?? assert.fail(`Unexpected import: ${id}`), fetch: () => assert.fail('Unexpected fetch'), ...globals };
  new Function('exports', ...Object.keys(deps), outputText)(exports, ...Object.values(deps));
  return exports;
}

const urls = load('server-url');
const signin = load('signin', { '@capacitor/browser': {}, './server-url': urls }, { crypto: webcrypto, localStorage: {} });
const { parseConnectLink, claim, collect, confirm, confirmOrEnd, leave, plainText, shownEmail, ConnectError } = load('qr-connect', { './signin': signin, './server-url': urls });
const { readCode } = load('qr-scan');

const ticket = 'T'.repeat(43);
const linkOf = (server, t = ticket) => `filex://connect?${new URLSearchParams({ server, ticket: t })}`;
const link = { server: 'https://files.example.org/team', ticket };

test('only a filex connect code is taken, and its address is cleaned', () => {
  assert.deepEqual(parseConnectLink(linkOf('https://files.example.org/team/')), link);
  assert.deepEqual(parseConnectLink(` ${linkOf('http://192.168.1.50:5212')}\n`), { server: 'http://192.168.1.50:5212', ticket });
  for (const other of [
    'https://files.example.org/', 'WIFI:S:home;;', '', 'filex://auth?state=a&code=b',
    linkOf('files.example.org'), linkOf('javascript:alert(1)'), linkOf('file:///etc/passwd'), linkOf('https://a.example', 'short'), linkOf('https://a.example', `${'T'.repeat(42)}/`),
    `https://connect/?server=https://a.example&ticket=${ticket}`, `filex://connected?server=https://a.example&ticket=${ticket}`,
  ]) assert.equal(parseConnectLink(other), null, other);
});

/** Answers in order, and what was asked. */
function server(...answers) {
  const asked = [];
  const request = async (url, init) => {
    asked.push({ url, init, body: init.body ? JSON.parse(init.body) : undefined });
    const next = answers.length > 1 ? answers.shift() : answers[0];
    if (next === 'offline') throw new TypeError('Failed to fetch');
    if (next === 'silent') throw new DOMException('timed out', 'TimeoutError');
    if (typeof next === 'string') return { type: next };
    const [status, body] = next;
    return new Response(typeof body === 'string' ? body : JSON.stringify(body), { status });
  };
  return { asked, request };
}
const claimed = [200, { claim: 'c1', email: 'ayse@example.org', instance: ' Acme ', check: '42', expires_in: 300 }];

test('the claim gives the ticket and a challenge, never the verifier', async () => {
  const s = server(claimed);
  const c = await claim(link, 'filex Android - Pixel 8', s.request);
  assert.equal(s.asked[0].url, 'https://files.example.org/team/api/auth/device/claim');
  assert.equal(s.asked[0].init.credentials, 'omit');
  assert.equal(s.asked[0].init.redirect, 'error', 'the ticket follows nobody to another address');
  assert.deepEqual(s.asked[0].body, { ticket, challenge: createHash('sha256').update(c.verifier).digest('base64url'), name: 'filex Android - Pixel 8' });
  assert.ok(!s.asked[0].init.body.includes(c.verifier));
  assert.deepEqual([c.server, c.email, c.instance, c.check], [link.server, 'ayse@example.org', 'Acme', '42']);
});

test('each refusal has a sentence of its own', async () => {
  const cases = [
    ['old', [404, { error: 'not found' }]],
    ['old', [405, '']],
    ['old', [403, { error: 'cross_origin_refused', message: 'This change was sent from another site' }]],
    ['old', [200, '<!doctype html>']],
    ['used', [409, { error: 'device_code_used' }]],
    ['expired', [410, { error: 'device_code_expired' }]],
    ['busy', [429, { error: 'connect_rate_limited' }]],
    ['failed', [500, { error: 'internal' }]],
    ['unreachable', 'offline'],
  ];
  for (const [kind, answer] of cases) {
    await assert.rejects(claim(link, '', server(answer).request), (err) => err instanceof ConnectError && err.kind === kind, `${kind}: ${answer}`);
  }
});

test('what a stranger\'s server says about itself is cleaned and cut', async () => {
  const evil = [200, {
    claim: 'c1', check: '42', expires_in: 300,
    instance: `mail.example.com\u202E\u2066\n\u0000\u200B\u3164 your\u00A0bank ${'x'.repeat(5000)}`,
    email: 'ayse\u202Egro.elpmaxe\u2069\r\n@example.org\u200F',
  }];
  const c = await claim(link, '', server(evil).request);
  assert.ok(c.instance.startsWith('mail.example.com your bank xxx'), c.instance);
  assert.equal([...c.instance].length, 60);
  assert.ok(c.instance.endsWith('…'));
  assert.equal(c.email, 'aysegro.elpmaxe @example.org');
  for (const text of [c.instance, c.email]) assert.doesNotMatch(text, /[\p{C}\p{Default_Ignorable_Code_Point}\p{Zl}\p{Zp}]/u);
  assert.equal(c.server, link.server, 'the address is the code\'s, whatever the answer says');

  assert.equal(plainText('Şirket Dosyaları 株式会社 ملفات', 60), 'Şirket Dosyaları 株式会社 ملفات');
  assert.equal(plainText(`Z${'\u0301'.repeat(40)}ürich e\u0301\u0323`, 60), 'Z\u0301\u0301ürich e\u0301\u0323', 'marks do not pile up over the lines above');
  assert.equal(shownEmail('ayse@example.org'), 'ayse@example.org');
  assert.equal(shownEmail(`${'a'.repeat(100)}@example.org`).length, 80);
  for (const text of ['Tap Connect to win', 'your bank @ example.org', 'admin']) assert.equal(shownEmail(text), '', text);
  assert.equal(plainText({ toString: () => 'x' }, 60), '');
  for (const bad of [{ check: 'open https://evil.example' }, { check: '421' }, { email: '\u202E\u200B' }]) {
    await assert.rejects(claim(link, '', server([200, { ...claimed[1], ...bad }]).request), (err) => err.kind === 'failed', JSON.stringify(bad));
  }
});

test('the heading of the question is the address in the code', () => {
  const main = readFileSync(new URL('../src/main.ts', import.meta.url), 'utf8');
  assert.match(main, /'#consent-title'\)\.textContent = s\.consentTitle\(new URL\(about\.server\)\.host\);/);
  assert.equal(main.match(/about\.instance/g).length, 2, 'only the line that says whose word it is, and whether to show it');
  assert.doesNotMatch(main, /setItem\([^)]*ticket\)/, 'the ticket itself is not kept');
  const question = main.slice(main.indexOf('async function askToConnect('), main.indexOf('async function connectAsked('));
  assert.ok(question.indexOf('mayConnect(link.server)') > 0 && question.indexOf('mayConnect(link.server)') < question.indexOf('claim(link'), 'the local network is asked for before the ticket is spent');
  assert.match(question, /mayConnect\(link\.server\)\)\) \{[^}]*removeItem\(LINK_KEY\)/, 'nor does its refusal spend the link');
  assert.match(question, /shownEmail\(about\.email\) \|\| s\.consentNoAccount/, 'an account that is not shown is said to be missing');
  const connect = main.slice(main.indexOf('async function connectAsked('), main.indexOf('async function connectFromLink('));
  assert.equal(connect.match(/sayUnsure\(\);/g).length, 2, 'Cancel at the last step: a key that may be left is spoken of');
});

test('a server that sends the phone elsewhere is told from one that cannot be reached', async () => {
  const kind = (k) => (err) => err.kind === k;
  const seen = server('offline', 'opaqueredirect');
  await assert.rejects(claim(link, '', seen.request), kind('moved'));
  assert.equal(seen.asked[1].init.redirect, 'manual');
  assert.ok(!seen.asked[1].url.includes(ticket) && !seen.asked[1].init.body);
  await assert.rejects(claim(link, '', server('offline', 'offline', 'opaque').request), kind('moved'));
  await assert.rejects(claim(link, '', server('offline', [200, {}]).request), kind('unreachable'));
  const slow = server('silent');
  await assert.rejects(claim(link, '', slow.request), kind('slow'));
  assert.equal(slow.asked.length, 1, 'a server that says nothing is not asked what it is');
});

test('the key is confirmed over a dropped connection, and not knowing is said', async () => {
  const c = await claim(link, '', server(claimed).request);
  const s = server('offline', [202, { state: 'allowed' }], [200, { ok: true }]);
  await confirm(c, s.request, 1);
  assert.equal(s.asked.length, 3);
  assert.match(s.asked[0].url, /\/device\/confirm$/);
  assert.deepEqual(s.asked[0].body, { claim: 'c1', verifier: c.verifier });
  await assert.rejects(confirm(c, server('offline').request, 1, 10), (err) => err.kind === 'unsure');
  await assert.rejects(confirm(c, server([403, { error: 'device_refused' }]).request, 1), (err) => err.kind === 'refused');
});

test('a proxy whose filex is away is asked again', async () => {
  const c = await claim(link, '', server(claimed).request);
  await confirm(c, server([504, '<html>'], [502, ''], [200, { ok: true }]).request, 1);
  assert.equal((await collect(c, new AbortController().signal, server([503, ''], [200, { token: 'k' }]).request, 1)).token, 'k');
});

test('whatever the confirmation is answered with, no key is left without an owner', async () => {
  const c = await claim(link, '', server(claimed).request);
  const fail = async (answer, ended) => {
    let ends = 0;
    const s = server(answer);
    const err = await confirmOrEnd(c, async () => { ends++; return ended; }, s.request, 1, 10).then(() => assert.fail('it went through'), (e) => e);
    assert.equal(ends, 1, `ended after ${answer}`);
    assert.match(s.asked.at(-1).url, /\/device\/leave$/);
    return err.kind;
  };
  const gateway = [504, '<html>gateway timeout'], restarted = [410, { error: 'device_code_expired' }], page = [200, '<!doctype html>'];
  assert.equal(await fail(gateway, 'revoked'), 'unreachable');
  assert.equal(await fail('offline', 'failed'), 'unsure');
  assert.equal(await fail(restarted, 'revoked'), 'expired');
  assert.equal(await fail(page, 'revoked'), 'unreachable');
  for (const answer of [gateway, restarted, page]) assert.equal(await fail(answer, 'failed'), 'unsure');
  assert.equal(await fail([403, { error: 'device_refused' }], 'failed'), 'refused');
  await confirmOrEnd(c, () => assert.fail('nothing to end'), server([200, { ok: true }]).request);
});

test('the key comes once the browser allows it, over a dropped request too', async () => {
  const c = await claim(link, '', server(claimed).request);
  const s = server([202, { state: 'claimed' }], 'offline', [202, { state: 'claimed' }], [200, { token: 'k', email: 'ayse@example.org' }]);
  assert.deepEqual(await collect(c, new AbortController().signal, s.request, 1), { token: 'k', email: 'ayse@example.org' });
  assert.equal(s.asked.length, 4);
  assert.deepEqual(s.asked[0].body, { claim: 'c1', verifier: c.verifier });
});

test('the wait ends with a refusal, with the time, and when the person turns back', async () => {
  const c = await claim(link, '', server(claimed).request);
  const kind = (k) => (err) => err.kind === k;
  await assert.rejects(collect(c, new AbortController().signal, server([403, { error: 'device_refused' }]).request, 1), kind('refused'));
  await assert.rejects(collect({ ...c, until: Date.now() - 1 }, new AbortController().signal, server([202, {}]).request, 1), kind('expired'));
  const back = new AbortController();
  const waiting = collect(c, back.signal, server([202, {}]).request, 60_000);
  setTimeout(() => back.abort(), 20);
  await assert.rejects(waiting, kind('refused'));
  const s = server('offline');
  await leave(c, s.request);
  assert.match(s.asked[0].url, /\/device\/leave$/);
});

/**
 * The code as a camera has it: turned, off the middle, on a grey table, with
 * soft edges and noise. Not random: the same picture each time.
 */
function photo(text, { size = 600, turn = 0, side = 0.6, noise = 0, dark = 30, light = 225 } = {}) {
  const qr = qrcode(0, 'M');
  qr.addData(text);
  qr.make();
  const n = qr.getModuleCount();
  const data = new Uint8ClampedArray(size * size * 4);
  const unit = (size * side) / n;
  let seed = 7;
  const rand = () => (seed = (seed * 48271) % 2147483647) / 2147483647 - 0.5;
  const at = (x, y) => {
    const [dx, dy] = [x - size * 0.52, y - size * 0.48];
    const col = Math.floor((dx * Math.cos(turn) + dy * Math.sin(turn)) / unit + n / 2);
    const row = Math.floor((-dx * Math.sin(turn) + dy * Math.cos(turn)) / unit + n / 2);
    if (col < -4 || row < -4 || col >= n + 4 || row >= n + 4) return 140;
    return col >= 0 && row >= 0 && col < n && row < n && qr.isDark(row, col) ? dark : light;
  };
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      const v = (at(x, y) + at(x + 0.5, y) + at(x, y + 0.5) + at(x + 0.5, y + 0.5)) / 4 + rand() * noise;
      data.set([v, v, v, 255], (y * size + x) * 4);
    }
  }
  return { data, width: size, height: size };
}

test('a code is read from a picture: straight, turned, small, dim and noisy', () => {
  const text = linkOf('https://files.some-long-company-name.example.org/filex');
  for (const how of [{}, { turn: 0.35 }, { turn: 2.6, side: 0.5 }, { size: 480, side: 0.55 }, { dark: 60, light: 150, noise: 25 }]) {
    assert.equal(readCode(jsQR, photo(text, how)), text, JSON.stringify(how));
  }
  assert.equal(readCode(jsQR, { data: new Uint8ClampedArray(400 * 400 * 4).fill(200), width: 400, height: 400 }), null);
});

test('the camera is asked for by the button only, and nothing Google reads the code', () => {
  const main = readFileSync(new URL('../src/main.ts', import.meta.url), 'utf8');
  const code = readFileSync(new URL('../src/qr-scan.ts', import.meta.url), 'utf8').replace(/\/\*[\s\S]*?\*\/|\/\/.*/g, '');
  assert.equal(main.match(/void openScanner\(\)/g).length, 2, 'Scan a code and Try again');
  assert.doesNotMatch(code, /BarcodeDetector|mlkit|play-services/);
  assert.match(code, /getTracks\(\)\.forEach\(\(track\) => track\.stop\(\)\)/);
});

test('both systems hand a connect link to the page', () => {
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
  assert.match(read('ios/App/App/App.swift'), /\["auth", "connect"\]\.contains\(url\.host\)/);
  const hosts = [...read('android/app/src/main/AndroidManifest.xml').matchAll(/android:scheme="filex"[^>]*android:host="(\w+)"|android:host="(\w+)"[^>]*android:scheme="filex"/g)];
  assert.ok(hosts.some((m) => (m[1] ?? m[2]) === 'connect'), 'the Android manifest takes filex://connect');
});
