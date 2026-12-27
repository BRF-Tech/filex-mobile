import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
function load(name, imports = {}) {
  const { outputText } = ts.transpileModule(read(`src/${name}.ts`), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const exports = {};
  new Function('exports', 'require', 'fetch', outputText)(exports, id => imports[id], () => assert.fail('Unexpected fetch'));
  return exports;
}
const urls = load('server-url');
const versions = load('server-version', { './server-url': urls });
const { keyEnded, oneAtATime, REST_MS, watchRefusals } = load('key-check', { './server-url': urls, './server-version': versions });

const FILEX = [200, { release: '0.75.0' }];
const LOGIN = '<!doctype html><title>Sign in</title>';
/** What keyEnded says when /api/auth/me and the public capabilities answer so. */
async function asked(me, capabilities = FILEX) {
  const calls = [];
  const request = async (url, init) => {
    calls.push([new URL(url).pathname, init.headers.Authorization, init.redirect]);
    const answer = url.endsWith('/api/auth/me') ? me : capabilities;
    if (answer instanceof Error) throw answer;
    const [status, body] = answer;
    return new Response(typeof body === 'string' ? body : JSON.stringify(body), { status });
  };
  return { ended: await keyEnded('https://files.example.org/team', 'k-1', request), calls };
}

test('only the filex server\'s own 401 says that the key ended', async () => {
  const { ended, calls } = await asked([401, { error: 'unauthorized' }]);
  assert.equal(ended, true);
  assert.deepEqual(calls, [
    ['/team/api/auth/me', 'Bearer k-1', 'manual'],
    ['/team/api/files/capabilities', undefined, undefined],
  ], 'the public question carries no key');
});

test('nothing else says so', async () => {
  const cases = {
    'a good key': [[200, { user: {} }]],
    'no network': [new TypeError('Failed to fetch')],
    'too slow': [new DOMException('timed out', 'TimeoutError')],
    'not allowed': [[403, { error: 'forbidden' }]],
    'too many requests': [[429, { error: 'slow down' }]],
    'in trouble': [[500, { error: 'internal' }]],
    'a proxy without its server': [[502, '<h1>Bad gateway</h1>']],
    'restarting': [[503, { error: 'the account could not be checked; try again' }]],
    'a proxy\'s sign-in page': [[401, LOGIN]],
    'the same with 200': [[200, LOGIN]],
    'a 401 without a word': [[401, '']],
    'a 401 in another form': [[401, { message: 'Unauthorized' }]],
    'a 401 that is only a string': [[401, '"error"']],
    'a proxy that refuses everything alike': [[401, { error: 'unauthorized' }], [401, { error: 'unauthorized' }]],
    'a proxy in front of an unknown page': [[401, { error: 'unauthorized' }], [200, LOGIN]],
    'gone before the second answer': [[401, { error: 'unauthorized' }], new TypeError('Failed to fetch')],
    'in trouble at the second answer': [[401, { error: 'unauthorized' }], [503, '']],
  };
  for (const [what, answers] of Object.entries(cases)) assert.equal((await asked(...answers)).ended, false, what);
});

test('a burst of failures asks once, and not again right after the answer', async () => {
  let time = 0, count = 0, answer;
  const ask = oneAtATime(() => { count++; return new Promise((resolve) => { answer = resolve; }); }, () => time);
  const burst = Promise.all(Array.from({ length: 20 }, () => ask()));
  assert.equal(count, 1);
  void ask(true);
  assert.equal(count, 1, 'nor does coming back to the app, while a question is out');
  answer();
  await burst;
  time = REST_MS - 1;
  await ask();
  assert.equal(count, 1);
  const back = ask(true);
  assert.equal(count, 2, 'back in front: at once');
  answer();
  await back;
  time += REST_MS;
  const later = ask();
  assert.equal(count, 3);
  answer();
  await later;
});

test('a question that broke does not stop the next', async () => {
  let count = 0, time = 0;
  const ask = oneAtATime(async () => { count++; throw new Error('broke'); }, () => time += REST_MS);
  await ask();
  await ask();
  assert.equal(count, 2);
});

test('a 401 from the account\'s server is told of, and every answer reaches who asked', async () => {
  let server = 'https://files.example.org/team', told = 0;
  const page = { fetch: async (url, init) => {
    if (init?.broken) throw new TypeError('Failed to fetch');
    const res = new Response('body', { status: init.status });
    Object.defineProperty(res, 'url', { value: url });
    return res;
  } };
  watchRefusals(page, () => server, () => { told++; });
  const ask = async (url, status) => {
    const res = await page.fetch(url, { status });
    assert.deepEqual([res.status, await res.text()], [status, 'body']);
    return told;
  };
  assert.equal(await ask(`${server}/api/files/save-text`, 401), 1);
  for (const status of [200, 403, 404, 500, 502]) assert.equal(await ask(`${server}/api/files/manager`, status), 1);
  assert.equal(await ask('https://elsewhere.example.org/x', 401), 1);
  await assert.rejects(page.fetch(server, { broken: true }), /Failed to fetch/);
  server = null;
  assert.equal(await ask('https://files.example.org/team/api/auth/me', 401), 1, 'no file view is open');
});

test('the page asks after a failed request and on return, and gives nothing up', () => {
  const main = read('src/main.ts');
  assert.match(main, /el\.addEventListener\('error', \(\) => \{\s*if \(current\?\.key === key\) void askAboutKey\(\);/);
  assert.match(main, /else void askAboutKey\(true\);/);
  const body = main.match(/\nfunction signedOut\([\s\S]*?\n\}\n/)[0];
  assert.doesNotMatch(body, /FilexNative|forgetAccount|revokeToken/);
});
