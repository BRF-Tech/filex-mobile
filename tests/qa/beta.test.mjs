import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createHash } from 'node:crypto';
import { setImmediate as tick } from 'node:timers/promises';
import ts from 'typescript';

const read = path => readFileSync(new URL(`../../${path}`, import.meta.url), 'utf8');

// Compile only the module under test in memory. Supply browser globals and
// bridge imports per case; no dev server, native SDK or real network.
function load(name, imports = {}, globals = {}) {
  const { outputText } = ts.transpileModule(read(`src/${name}.ts`), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const deps = {
    require(id) {
      assert.ok(Object.hasOwn(imports, id), `Unexpected import: ${id}`);
      return imports[id];
    },
    fetch: () => assert.fail('Unexpected fetch'), ...globals,
  };
  const exports = {};
  new Function('exports', ...Object.keys(deps), outputText)(exports, ...Object.values(deps));
  return exports;
}

const urls = load('server-url');
const base = 'https://qa.example.org:8443/team/cloud';

test('pasted links preserve the deployment prefix through listing and login', () => {
  for (const suffix of ['/admin/login?x=1', '/drive/#recent', '/embed/filex.js', '/s/demo', '/']) {
    const normalized = urls.normalizeServerUrl(`  QA.example.org:8443/team/cloud${suffix} `);
    assert.equal(normalized, base);
    assert.equal(urls.serverUrl(normalized, '/api/files/manager?action=index').href,
      `${base}/api/files/manager?action=index`);
  }
  assert.equal(urls.normalizeServerUrl('http://qa.example.org'), 'http://qa.example.org');
  assert.throws(() => urls.normalizeServerUrl('ftp://qa.example.org'));
  assert.equal(urls.normalizeServerUrl('http://localhost:5212/'), 'http://localhost:5212');
});

function pairing() {
  const data = new Map();
  const opened = [];
  const localStorage = {
    getItem: k => data.get(k) ?? null, setItem: (k, v) => data.set(k, v), removeItem: k => data.delete(k),
  };
  const reload = () => load('signin', {
    './server-url': urls, '@capacitor/browser': { Browser: { open: async ({ url }) => opened.push(url) } },
  }, { localStorage });
  return { opened, reload };
}

test('browser retry replaces the pending request and uses a fresh challenge', async () => {
  const { opened, reload } = pairing();
  const client = reload();
  const first = await client.beginSignIn(base);
  const next = await client.beginSignIn(base);
  assert.notEqual(first.state, next.state);
  assert.notEqual(first.verifier, next.verifier);
  assert.equal(opened.length, 2);
  const url = new URL(opened[1]);
  assert.equal(url.origin + url.pathname, `${base}/admin/login`);
  assert.equal(url.searchParams.get('desktop_state'), next.state);
  assert.equal(url.searchParams.get('desktop_challenge'), createHash('sha256').update(next.verifier).digest('base64url'));
  assert.ok(!url.href.includes(next.verifier));
  assert.deepEqual(reload().loadPending(), next);
  client.savePending(null);
  assert.equal(reload().loadPending(), null);
});

test('cold start resumes at nine minutes but not after ten', async () => {
  const { reload } = pairing();
  const client = reload();
  const attempt = await client.beginSignIn(base);
  for (const minutes of [9, 11]) {
    client.savePending({ ...attempt, startedAt: Date.now() - minutes * 60000 });
    assert.equal(reload().loadPending()?.state ?? null, minutes === 9 ? attempt.state : null);
  }
});

test('both platforms: only a complete browser handoff is actionable', () => {
  const { parseAuthLink } = pairing().reload();
  assert.deepEqual(parseAuthLink('filex://auth?code=1%2B2&state=abc'), { code: '1+2', state: 'abc' });
  for (const link of ['filex://auth?state=a', 'filex://auth?code=b&state=', 'https://auth?state=a&code=b', 'filex://files?state=a&code=b']) {
    assert.equal(parseAuthLink(link), null, link);
  }
});

async function share(locale, first, readGate, takes = true, background = undefined) {
  const controls = {};
  const bar = { hidden: true, querySelector: key => controls[key] ??= {} };
  const released = [], uploads = [], reads = [];
  let batch = first, notify;
  const bridge = {
    async takeShared() { return batch; },
    async releaseShared({ paths }) { released.push(paths); },
    async addListener(event, fn) { assert.equal(event, 'shared'); notify = fn; },
  };
  const client = load('share', {
    './strings': load('strings', { './own-texts': load('own-texts') }, { navigator: { language: locale } }),
    './native': { FilexNative: bridge, hasNative: () => true },
    '@capacitor/core': { Capacitor: { convertFileSrc: path => `cache:${path}` } },
  }, {
    document: { getElementById: id => id === 'share-bar' ? bar : null },
    fetch: async uri => {
      const index = reads.push(uri);
      if (readGate) await readGate;
      return new Response(Uint8Array.of(0, 255, index));
    },
  });
  const explorer = { uploadFiles: async files => { uploads.push(files); return takes; } };
  await client.initShare(() => explorer, undefined, background);
  return {
    bar, uploads, reads, released,
    control: key => controls[`[data-share-${key}]`],
    async receive(next) { batch = next; notify(); await tick(); },
  };
}
const photo = { name: 'İzmir.jpg', mime: 'image/jpeg', path: '/one', size: 3 };
const binary = { name: 'item.bin', mime: '', path: '/two', size: 3 };

test('cold + warm share: explicit upload, original bytes, order, MIME and cache cleanup', async () => {
  const ui = await share('en-US', { files: [photo], skipped: 1 });
  await ui.receive({ files: [binary], skipped: 1 });
  assert.equal(ui.control('title').textContent, '2 files to upload');
  assert.match(ui.control('body').textContent, /2 items/);
  assert.deepEqual(ui.reads, []);
  assert.deepEqual(ui.released, []);
  ui.control('upload').onclick();
  await tick();
  assert.deepEqual(ui.reads, ['cache:/one', 'cache:/two']);
  assert.equal(ui.uploads.length, 1);
  const files = ui.uploads[0];
  assert.deepEqual(files.map(f => [f.name, f.type]), [['İzmir.jpg', 'image/jpeg'], ['item.bin', 'application/octet-stream']]);
  assert.deepEqual(await Promise.all(files.map(async f => [...new Uint8Array(await f.arrayBuffer())])), [[0,255,1], [0,255,2]]);
  assert.deepEqual(ui.released, [['/one', '/two']]);
  assert.equal(ui.bar.hidden, true);
});

test('Turkish: unreadable share disables upload, dismiss resets counts without uploading', async () => {
  const ui = await share('tr-TR', { files: [], skipped: 2 });
  assert.equal(ui.control('upload').disabled, true);
  assert.match(ui.control('body').textContent, /2 öğe okunamadı/);
  ui.control('dismiss').onclick();
  await ui.receive({ files: [photo], skipped: 0 });
  assert.equal(ui.control('upload').disabled, false);
  assert.doesNotMatch(ui.control('body').textContent, /okunamadı/);
  ui.control('dismiss').onclick();
  assert.deepEqual(ui.released, [['/one']]);
  assert.deepEqual(ui.reads, []);
  assert.deepEqual(ui.uploads, []);
});

test('a second share arriving during a cache read stays available for confirmation', async () => {
  const { promise, resolve } = Promise.withResolvers();
  const ui = await share('en', { files: [photo], skipped: 0 }, promise);
  ui.control('upload').onclick();
  await tick();
  await ui.receive({ files: [binary], skipped: 0 });
  resolve();
  await tick();
  assert.deepEqual(ui.released, [['/one']]);
  assert.equal(ui.bar.hidden, false);
  assert.equal(ui.control('title').textContent, '1 file to upload');
});

test('files the explorer did not take stay, for another folder', async () => {
  const ui = await share('en', { files: [photo], skipped: 0 }, undefined, false);
  ui.control('upload').onclick();
  await tick();
  assert.equal(ui.uploads.length, 1);
  assert.deepEqual(ui.released, []);
  assert.equal(ui.bar.hidden, false);
  assert.equal(ui.control('upload').disabled, false);
});

test('files the phone uploads itself are not read into the page, and what it refuses the explorer gets', async () => {
  const handed = [];
  let ui = await share('en', { files: [photo, binary], skipped: 0 }, undefined, true, async (paths) => { handed.push(paths); return true; });
  ui.control('upload').onclick();
  await tick();
  assert.deepEqual(handed, [['/one', '/two']]);
  assert.deepEqual(ui.reads, []);
  assert.deepEqual(ui.uploads, []);
  // The copies are the phone's now.
  assert.deepEqual(ui.released, []);
  assert.equal(ui.bar.hidden, true);
  ui = await share('en', { files: [photo], skipped: 0 }, undefined, true, async () => false);
  ui.control('upload').onclick();
  await tick();
  assert.equal(ui.uploads.length, 1);
  assert.deepEqual(ui.released, [['/one']]);
});

test('second tap during slow cache read must not upload twice', async () => {
  const { promise, resolve } = Promise.withResolvers();
  const ui = await share('en', { files: [photo], skipped: 0 }, promise);
  const button = ui.control('upload');
  button.onclick();
  await tick();
  if (!button.disabled && !ui.bar.hidden) button.onclick();
  resolve();
  await tick();
  assert.equal(ui.uploads.length, 1);
});

test('Android source contract: package, callback and both share actions', () => {
  assert.match(read('android/app/build.gradle'), /applicationId\s+['"]sh\.brf\.filex['"]/);
  const xml = read('android/app/src/main/AndroidManifest.xml').replace(/<!--[\s\S]*?-->/g, '');
  const filters = xml.match(/<intent-filter\b[\s\S]*?<\/intent-filter>/g);
  for (const action of ['SEND', 'SEND_MULTIPLE']) {
    assert.ok(filters.some(f => f.includes(`"android.intent.action.${action}"`) && f.includes('android:mimeType="*/*"')), action);
  }
  assert.ok(filters.some(f => ['android.intent.action.VIEW', 'android.intent.category.BROWSABLE', 'android:scheme="filex"', 'android:host="auth"'].every(s => f.includes(s))));
});

test('iOS source contract: bundle id, callback scheme and SwiftUI forwarding', () => {
  assert.match(read('ios/App/App.xcodeproj/project.pbxproj'), /PRODUCT_BUNDLE_IDENTIFIER = sh\.brf\.filex;/);
  assert.match(read('ios/App/App/Info.plist'), /<key>CFBundleURLSchemes<\/key>\s*<array>\s*<string>filex<\/string>/);
  assert.match(read('ios/App/App/App.swift'), /SceneDelegateProxy\.shared\.handle\(openURL:/);
});

const shell = '<script type="module" crossorigin src="/team/cloud/admin/assets/main.123.js"></script><div id="app"></div>';
function liveProbe(fetch) {
  return load('live', { './server-url': urls }, { fetch }).openLive;
}

test('live first: probe a fresh server shell, pass only its clean drive address, wait for dismissal', async () => {
  const calls = [];
  const open = liveProbe(async (url, options) => {
    assert.equal(url.href, `${base}/drive/`);
    assert.equal(options.cache, 'no-store');
    assert.equal(options.credentials, 'omit');
    assert.equal(options.referrerPolicy, 'no-referrer');
    assert.equal(options.redirect, 'error');
    assert.equal(options.headers, undefined);
    return new Response(shell, { headers: { 'Content-Type': 'text/html; charset=utf-8' } });
  });
  let dismiss;
  const closing = new Promise(resolve => { dismiss = resolve; });
  const result = open(`${base}/admin/login?state=discard#old`, options => {
    calls.push(options);
    return closing;
  });
  await tick();
  assert.deepEqual(calls, [{ serverUrl: `${base}/drive/` }]);
  assert.equal(await Promise.race([result, Promise.resolve('still open')]), 'still open');
  dismiss({ shown: true, stopped: false });
  assert.equal(await result, 'shown');
});

test('live: incompatible or unavailable surfaces never get app credentials', async () => {
  for (const [body, status, type] of [[shell, 404, 'text/html'], [shell, 200, 'text/plain'],
    ['<html>reverse proxy</html>', 200, 'text/html'], [shell + 'x'.repeat(524288), 200, 'text/html']]) {
    const open = liveProbe(async () => new Response(body, { status, headers: { 'content-type': type } }));
    assert.equal(await open(base, assert.fail), 'unavailable');
  }
  // The app's own origin is never probed; nor is anything but http and https.
  const never = () => { throw new Error('probed'); };
  assert.equal(await liveProbe(never)('https://localhost', assert.fail), 'unavailable');
  await assert.rejects(liveProbe(never)('ftp://qa.example.org', assert.fail));
  // A typed http:// address is probed over http, wherever it is.
  for (const address of ['http://192.168.1.10:5212', 'http://qa.local', 'http://qa.example.org']) {
    const probed = [];
    const open = liveProbe(async url => { probed.push(url.href); return new Response(shell, { headers: { 'content-type': 'text/html' } }); });
    assert.equal(await open(address, async () => ({ shown: true })), 'shown', address);
    assert.deepEqual(probed, [`${address}/drive/`], address);
  }
  const open = liveProbe(async () => new Response(shell, { headers: { 'content-type': 'text/html' } }));
  assert.equal(await open(base, async () => ({ shown: false })), 'unavailable');
});

test('live: a bare address on this device opens over http when https does not answer', async () => {
  const probed = [];
  const open = liveProbe(async url => {
    probed.push(url.href);
    if (url.protocol === 'https:') throw new TypeError('Failed to fetch');
    return new Response(shell, { headers: { 'content-type': 'text/html' } });
  });
  const shown = [];
  const launch = async options => { shown.push(options); return { shown: true }; };
  assert.equal(await open('127.0.0.1:5212', launch), 'shown');
  assert.deepEqual(probed, ['https://127.0.0.1:5212/drive/', 'http://127.0.0.1:5212/drive/']);
  // https://localhost is the app's own origin: never a server, so localhost goes straight to http.
  probed.length = 0;
  assert.equal(await open('localhost:5212', launch), 'shown');
  assert.deepEqual(probed, ['http://localhost:5212/drive/']);
  assert.deepEqual(shown, [{ serverUrl: 'http://127.0.0.1:5212/drive/' }, { serverUrl: 'http://localhost:5212/drive/' }]);
});

test('live: a renderer that stopped sends the person to the backup, whether or not the site had shown', async () => {
  const open = liveProbe(async () => new Response(shell, { headers: { 'content-type': 'text/html' } }));
  assert.equal(await open(base, async () => ({ shown: false, stopped: true })), 'stopped');
  assert.equal(await open(base, async () => ({ shown: true, stopped: true })), 'stopped');
});

test('Android: the live site and the bridge both survive a lost renderer', () => {
  const site = read('android/app/src/main/java/sh/brf/filex/LiveSite.java');
  const plugin = read('android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java');
  assert.match(site, /public boolean onRenderProcessGone\([^)]*\) \{\s*site\.renderGone\(\);\s*return true;/);
  assert.match(plugin, /addWebViewListener\(new RendererWatch\(this::rendererGone\)\)/);
  assert.match(plugin, /public boolean onRenderProcessGone\([^)]*\) \{\s*recover\.run\(\);\s*return true;/);
});

test('native site views have separate stores without shell injections or message handlers', () => {
  const android = read('android/app/src/main/java/sh/brf/filex/LiveSite.java');
  const ios = read('ios/App/App/FilexNativePlugin.swift').split('private final class LiveSite:')[1];
  assert.match(android, /WebViewCompat.setProfile/);
  assert.match(android, /WebViewFeature.MULTI_PROFILE/);
  assert.match(ios, /websiteDataStore = .nonPersistent\(\)/);
  for (const site of [ios, android]) {
    assert.doesNotMatch(site, /addJavascriptInterface|addWebMessageListener|evaluateJavaScript|evaluateJavascript|userContentController|Authorization|Bearer|loadToken/);
  }
  assert.match(read('src/native.ts'), /openExplorer\(options: \{ serverUrl: string \}\)/);
});
