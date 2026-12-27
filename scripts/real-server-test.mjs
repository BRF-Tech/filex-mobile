// The app's own built page (vite dist) in Chromium, at the origin the Android
// shell has (https://localhost), against released filex servers and their own
// web page. Only the native bridge is a stand-in: a key store, the launch
// address, and one kept file and one waiting upload that must not be given up.
// What the phone's own code does with files is the device tests' part.
//
//   sh scripts/real-server-test.sh [STEPS]
//
// STEPS is a regular expression over the names below (default: all).
import { spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { createWriteStream, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import { networkInterfaces } from 'node:os';
import { extname, join, normalize } from 'node:path';
import { chromium } from 'playwright';

const OUT = '/out';
const EMAIL = 'admin@example.org';
const PASSWORD = randomBytes(16).toString('hex');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const tls = { key: readFileSync('key.pem'), cert: readFileSync('cert.pem') };
const lan = Object.values(networkInterfaces()).flat().find((a) => a.family === 'IPv4' && !a.internal).address;

let failures = 0;
const wires = [];
const only = process.env.ONLY ? new RegExp(process.env.ONLY) : null;
async function step(name, fn) {
  if (only && !only.test(name)) return;
  const t0 = Date.now();
  try {
    const said = await fn();
    console.log(`${name}=pass SECS=${((Date.now() - t0) / 1000).toFixed(1)}${said ? ` ${said}` : ''}`);
  } catch (err) {
    failures++;
    console.log(`${name}=FAIL SECS=${((Date.now() - t0) / 1000).toFixed(1)} ${String(err?.stack ?? err).split('\n').slice(0, 6).join(' | ').slice(0, 1200)}`);
    for (const w of wires) console.log(`  wire: ${w.slice(-12).join(' || ').slice(0, 1500)}`);
    for (const [i, p] of open.entries()) await p.screenshot({ path: `${OUT}/shots/fail-${name}-${i}.png` }).catch(() => undefined);
  }
  for (const c of contexts.splice(0)) await c.close().catch(() => undefined);
  open.length = 0;
  wires.length = 0;
}
const is = (what, got, want) => { if (JSON.stringify(got) !== JSON.stringify(want)) throw new Error(`${what}: ${JSON.stringify(got)}, not ${JSON.stringify(want)}`); };
const has = (what, got, want) => { if (!String(got).includes(want)) throw new Error(`${what}: ${JSON.stringify(got)} has no ${JSON.stringify(want)}`); };

// --- servers --------------------------------------------------------------
async function filex(name, binary, port, publicURL, listen = '127.0.0.1') {
  const dir = `/tmp/${process.pid}-${name}`;
  mkdirSync(`${dir}/data`, { recursive: true });
  mkdirSync(`${dir}/files/Docs`, { recursive: true });
  writeFileSync(`${dir}/files/readme.txt`, `${name}\n`);
  writeFileSync(`${dir}/files/note.md`, 'as it was\n');
  const log = createWriteStream(`${OUT}/${name}.log`);
  const child = spawn(binary, ['serve'], {
    env: {
      PATH: process.env.PATH, HOME: dir, FILEX_DATA_DIR: `${dir}/data`, FILEX_LISTEN: `${listen}:${port}`, FILEX_PUBLIC_URL: publicURL,
      FILEX_ADMIN_EMAIL: EMAIL, FILEX_ADMIN_PASSWORD: PASSWORD, FILEX_DEFAULT_LOCALE: 'en',
      FILEX_DEFAULT_STORAGE_DRIVER: 'local', FILEX_DEFAULT_STORAGE_PATH: `${dir}/files`, FILEX_DEFAULT_STORAGE_NAME: 'Files', FILEX_DEFAULT_STORAGE_RBAC_ENABLED: 'false',
    },
  });
  child.stdout.pipe(log);
  child.stderr.pipe(log);
  const base = `http://127.0.0.1:${port}`;
  for (let i = 0; i < 120; i++) {
    if ((await fetch(`${base}/healthz`).catch(() => null))?.ok) {
      const cap = await (await fetch(`${base}/api/files/capabilities`)).json();
      console.log(`SERVER ${name} ${publicURL} release=${cap.release}`);
      return { name, base, dir, url: publicURL, child, api: api(base) };
    }
    await sleep(500);
  }
  throw new Error(`${name} did not come up`);
}
function api(base) {
  let cookie = '';
  const call = async (method, path, body, headers = {}) => {
    const form = body instanceof FormData;
    const res = await fetch(base + path, { method, headers: { ...(cookie ? { Cookie: cookie } : {}), ...(body && !form ? { 'Content-Type': 'application/json' } : {}), ...headers }, body: form ? body : body && JSON.stringify(body) });
    const text = await res.text();
    let json = null;
    try { json = JSON.parse(text); } catch { /* a page */ }
    return { status: res.status, text, json, res };
  };
  return {
    call,
    async login() {
      const { status, res } = await call('POST', '/api/auth/login', { email: EMAIL, password: PASSWORD });
      if (status !== 200) throw new Error(`login ${status}`);
      cookie = res.headers.getSetCookie().map((c) => c.split(';')[0]).join('; ');
    },
    me: async (token) => (await fetch(`${base}/api/auth/me`, { headers: { Authorization: `Bearer ${token}` } })).status,
    tokens: async () => { const { status, json } = await call('GET', '/api/tokens'); if (status !== 200) throw new Error(`tokens ${status}`); return Array.isArray(json) ? json : json.tokens ?? json.items ?? json.data ?? []; },
  };
}
/** Set by a step: answers a request in the server's place and returns true. */
let instead = null;
/** What a reverse proxy in front of filex does, and nothing more, unless a step says otherwise. */
function front(port, to, host) {
  const target = new URL(to);
  const headers = (req) => ({ ...req.headers, 'x-forwarded-proto': 'https', 'x-forwarded-host': host, 'x-forwarded-for': req.socket.remoteAddress });
  const server = https.createServer(tls, (req, res) => {
    if (instead?.(req, res)) return;
    const up = http.request({ host: target.hostname, port: target.port, method: req.method, path: req.url, headers: headers(req) }, (from) => { res.writeHead(from.statusCode, from.rawHeaders); from.pipe(res); });
    up.on('error', () => res.destroy());
    req.pipe(up);
  });
  server.on('upgrade', (req, socket, head) => {
    const up = net.connect(target.port, target.hostname, () => {
      up.write(`${req.method} ${req.url} HTTP/1.1\r\n${Object.entries(headers(req)).map(([k, v]) => `${k}: ${v}`).join('\r\n')}\r\n\r\n`);
      up.write(head); socket.pipe(up).pipe(socket);
    });
    up.on('error', () => socket.destroy()); socket.on('error', () => up.destroy());
  });
  return new Promise((r) => server.listen(port, '127.0.0.1', r));
}
/** The app's page, as the shell serves it: https://localhost. */
function shell() {
  const types = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.json': 'application/json', '.wasm': 'application/wasm', '.woff2': 'font/woff2', '.png': 'image/png' };
  return new Promise((r) => https.createServer(tls, (req, res) => {
    const path = normalize(decodeURIComponent(new URL(req.url, 'https://localhost').pathname));
    try {
      const body = readFileSync(join('/app/dist', path === '/' ? 'index.html' : path));
      res.writeHead(200, { 'Content-Type': types[extname(path) || '.html'] ?? 'application/octet-stream' });
      res.end(body);
    } catch { res.writeHead(404); res.end(); }
  }).listen(443, '127.0.0.1', r));
}

// --- the two browsers -----------------------------------------------------
const contexts = [];
const open = [];
const flags = ['--host-resolver-rules=MAP filex.test 127.0.0.1', '--ignore-certificate-errors', '--disable-features=LocalNetworkAccessChecks,BlockInsecurePrivateNetworkRequests'];
const browser = await chromium.launch({ args: flags });
// Android's WebView: allowMixedContent (capacitor.config.ts).
// Only the whole browser takes it, not the headless shell.
const webviewFlags = [...flags, '--allow-running-insecure-content', `--unsafely-treat-insecure-origin-as-secure=${[5302, 5303, 5999].map((n) => `http://${lan}:${n}`).join(',')}`];
const phones = await chromium.launch({ channel: 'chromium', args: webviewFlags });

/** A phone: its page, its key store, what its bridge was asked. */
async function phone({ link = '', languages = ['en-US'], label = 'filex Android - Real Test', on = phones, camera = false } = {}) {
  let holds = false;
  const keys = new Map();
  const asked = [];
  const picks = [];
  const wire = [];
  wires.push(wire);
  const context = await on.newContext({ viewport: { width: 412, height: 860 }, isMobile: true, hasTouch: true, locale: languages[0], ignoreHTTPSErrors: true, permissions: camera ? ['camera'] : [] });
  contexts.push(context);
  const state = { link, languages, label };
  await context.exposeFunction('__native', (plugin, method, options) => {
    asked.push(`${plugin}.${method}`);
    if (method === 'pickUploads') picks.push(options.path);
    const say = {
      'App.getLaunchUrl': () => (state.link ? { url: state.link } : {}), 'App.minimizeApp': () => ({}),
      'FilexNative.phoneLanguages': () => ({ languages: state.languages }), 'FilexNative.deviceLabel': () => ({ label: state.label }),
      'FilexNative.localNetwork': () => ({ allowed: true }), 'FilexNative.takeLiveNotice': () => ({ stopped: false }),
      'FilexNative.takeShared': () => ({ files: [], skipped: 0 }), 'FilexNative.biometricStatus': () => ({ status: 'available' }),
      'FilexNative.setBarStyle': () => ({}), 'FilexNative.setLanguage': () => ({}), 'FilexNative.lockAccount': () => ({}),
      'FilexNative.saveToken': () => { keys.set(options.account, options.token); return {}; },
      'FilexNative.loadToken': () => ({ token: keys.get(options.account) ?? null }),
      'FilexNative.deleteToken': () => { keys.delete(options.account); return {}; },
      'FilexNative.forgetFolders': () => ({ revoked: 0, left: 0 }), 'FilexNative.unsentChanges': () => ({ uploads: 0, deletes: 0, queued: holds ? 1 : 0 }),
      'FilexNative.pickUploads': () => ({ started: 0 }),
      'FilexNative.waitingSaves': () => ({ saves: [] }), 'FilexNative.folderPins': () => ({ folders: [] }), 'FilexNative.listPins': () => ({ files: holds ? [{ fileId: '1', path: 'Files://readme.txt', name: 'readme.txt', size: 10 }] : [] }),
    }[`${plugin}.${method}`];
    return say ? { ok: say() } : { no: `${plugin}.${method}` };
  });
  await context.addInitScript(() => {
    const native = ['openAuth', 'closeAuth', 'localNetwork', 'openAppSettings', 'authenticate', 'openFile', 'openExplorer', 'takeLiveNotice', 'takeShared', 'releaseShared', 'saveToken', 'download', 'listPins', 'removePin', 'loadToken', 'deleteToken', 'biometricStatus', 'setBarStyle', 'deviceLabel', 'shareFile', 'saveFromServer', 'keepFolder', 'folderPins', 'syncFolders', 'releaseFolder', 'resumeFolder', 'settleFolder', 'forgetFolders', 'lockAccount', 'notificationPermission', 'uploadInBackground', 'pickUploads', 'cancelUploads', 'getBackup', 'setBackup', 'backupNow', 'getSyncOptions', 'setSyncOptions', 'getFilesApp', 'setFilesApp', 'unsentChanges', 'waitingSaves', 'retrySaves', 'dropSave', 'exportSave', 'getPush', 'setPush', 'phoneLanguages', 'setLanguage', 'pickSaveTarget', 'targetWrite', 'targetClose', 'targetAbort'];
    const header = (name, methods) => ({ name, methods: [...methods.map((m) => ({ name: m, rtype: 'promise' })), { name: 'addListener' }, { name: 'removeListener' }] });
    const listeners = [];
    window.androidBridge = {};
    window.__fire = (event, data) => listeners.filter((l) => l.event === event).forEach((l) => l.fn(data));
    window.Capacitor = {
      PluginHeaders: [header('FilexNative', native), header('App', ['getLaunchUrl', 'minimizeApp', 'exitApp', 'getInfo', 'getState']), header('Browser', ['open', 'close'])],
      nativePromise: async (plugin, method, options) => {
        const said = await window.__native(plugin, method, options ?? {});
        if (said.no) throw Object.assign(new Error(`not in this test: ${said.no}`), { code: 'UNIMPLEMENTED' });
        return said.ok;
      },
      nativeCallback: (plugin, method, options, fn) => { if (method === 'addListener') listeners.push({ event: options.eventName, fn }); return `cb-${listeners.length}`; },
    };
    try { localStorage.setItem('filex.tourDone', '1'); } catch { /* the tour is offered then */ }
  });
  const page = await context.newPage();
  open.push(page);
  page.on('requestfailed', (r) => { if (!r.url().startsWith('https://localhost')) wire.push(`failed: ${r.method()} ${r.url()} ${r.failure()?.errorText}`); });
  page.on('response', (r) => { const u = new URL(r.url()); if (u.hostname !== 'localhost') wire.push(`${r.request().method()} ${u.pathname} ${r.status()}`); });
  page.on('console', (m) => { if (m.type() === 'error') wire.push(`console: ${m.text().slice(0, 200)}`); });
  await page.goto('https://localhost/');
  return {
    page, keys, asked, picks, wire, state,
    holds: () => { holds = true; },
    view: () => page.evaluate(() => (document.querySelector('#shell').hidden ? 'explorer' : document.querySelector('#shell').dataset.view)),
    async on(view, seconds = 30) {
      for (const t0 = Date.now(); Date.now() - t0 < seconds * 1000; await sleep(100)) if ((await this.view()) === view) return;
      throw new Error(`the phone is on ${await this.view()}, not ${view}; error="${await this.error()}"; wire: ${wire.slice(-8).join(', ')}`);
    },
    error: () => page.locator('#connect [data-error]').textContent(),
    text: (id) => page.locator(id).textContent().then((t) => t.trim()),
    /** The words Connect says, once it says any. */
    async told(seconds = 30) {
      for (const t0 = Date.now(); Date.now() - t0 < seconds * 1000; await sleep(100)) if ((await this.view()) === 'connect' && (await this.error())) return this.error();
      throw new Error(`nothing said; view ${await this.view()}, ask hidden ${await page.locator('#ask').isHidden()}; wire: ${wire.slice(-8).join(', ')}`);
    },
    /** The link from outside is asked about first; then the question about the account. */
    async yesToLink() { await page.locator('#ask-yes').click(); },
    async files(name) {
      await this.on('explorer', 60);
      await page.locator('filex-explorer').getByText('readme.txt').first().waitFor({ timeout: 30000 });
      return name;
    },
    shot: (n) => page.screenshot({ path: `${OUT}/shots/${n}.png` }),
  };
}

/** The person's browser, signed in, at Settings -> Devices. */
async function desk(server, who = { email: EMAIL, password: PASSWORD }) {
  const context = await browser.newContext({ baseURL: server.url, viewport: { width: 1280, height: 860 }, locale: 'en-US', ignoreHTTPSErrors: true });
  contexts.push(context);
  await context.addInitScript(() => { localStorage.setItem('filex.installPrompt.dismissed', '1'); localStorage.setItem('filex.tourDone', '1'); });
  const page = await context.newPage();
  open.push(page);
  const signed = await page.request.post('/api/auth/login', { data: { email: who.email, password: who.password } });
  if (!signed.ok()) throw new Error(`login ${signed.status()}`);
  const devices = async () => {
    await page.goto('/drive/?settings=1');
    await page.getByTestId('user-settings-tab-devices').click();
    await page.getByTestId('devices-panel').waitFor();
  };
  await devices();
  return {
    page, context, devices,
    /** Settings -> Security, as a person changes it; `out` is the box about the phones. */
    async changePassword(next, out) {
      await page.goto('/drive/?settings=1');
      await page.getByTestId('user-settings-tab-security').click();
      const form = page.getByTestId('user-settings-security').locator('form').first();
      const box = page.getByTestId('user-settings-signout-devices');
      is('the box is ticked from the start', await box.isChecked(), true);
      await box.setChecked(out);
      await form.locator('input[autocomplete="current-password"]').fill(who.password);
      for (const n of [0, 1]) await form.locator('input[autocomplete="new-password"]').nth(n).fill(next);
      const answer = page.waitForResponse((r) => r.url().includes('/api/auth/password'));
      await form.locator('button[type="submit"]').click();
      const res = await answer;
      is('the change', [res.status(), res.request().postDataJSON().sign_out_devices], [200, out]);
      who.password = next;
      return res.json();
    },
    async code(first = true) {
      const answer = page.waitForResponse((r) => r.url().includes('/api/auth/device/start'));
      await page.getByTestId(first ? 'devices-connect' : 'devices-again').click();
      const { link } = await (await answer).json();
      await page.getByTestId('devices-qr').locator('svg').waitFor();
      return link;
    },
    numbers: async () => {
      const all = page.getByTestId('devices-choices').getByRole('button');
      await all.nth(2).waitFor();
      return (await all.allTextContents()).map((n) => n.trim());
    },
    pick: (n) => page.getByTestId(`devices-choice-${n}`).click(),
    row: (name) => page.getByTestId('devices-panel').getByRole('row').filter({ hasText: name }),
    async disconnect(name) {
      const row = this.row(name);
      for (const verb of [/^(Disconnect|Bağlantıyı kes)$/, /\?/]) {
        await row.getByRole('button', { name: /^(Actions|Aksiyon)/i }).click();
        const menu = page.locator('.fe-ctx, .fe-sheet').last();
        await menu.getByRole('menuitem', { name: verb }).click();
        await menu.waitFor({ state: 'hidden' });
      }
      await row.waitFor({ state: 'detached' });
    },
    shot: (n) => page.screenshot({ path: `${OUT}/shots/${n}.png` }),
  };
}
const numberOf = async (p) => {
  await p.page.waitForFunction(() => /^\d{2}$/.test(document.querySelector('#consent-check').textContent.trim()));
  return p.text('#consent-check');
};
/** From the link to the number: what the app says on the way is held to the server's. */
async function askedOf(p, server, email = EMAIL) {
  await p.yesToLink();
  await p.on('consent');
  has('the question', await p.text('#consent-title'), new URL(server.url).host);
  is('the account', await p.text('#consent-email'), email);
  is('the number before the yes', await p.text('#consent-check'), '');
  await p.page.locator('#consent-yes').click();
  return numberOf(p);
}
const connected = async (server, name, languages, before, who) => {
  const d = await desk(server, who);
  await before?.();
  const p = await phone({ link: await d.code(), label: name, languages });
  const n = await askedOf(p, server, who?.email);
  await d.numbers();
  await d.pick(n);
  await p.files();
  return { d, p, token: [...p.keys.values()][0] };
};

// --------------------------------------------------------------------------
await shell();
const A = await filex('new-https', '/new/filex', 5301, 'https://filex.test:8443');
await front(8443, A.base, 'filex.test:8443');
const wants = (name) => !only || only.test(name);
const B = wants('PLAIN_HTTP') && await filex('new-http', '/new/filex', 5302, `http://${lan}:5302`, '0.0.0.0');
const OLD = wants('OLD_SERVER') && await filex('old', '/old/filex', 5303, `http://${lan}:5303`, '0.0.0.0');
const servers = [A, B, OLD].filter(Boolean);
for (const s of servers) await s.api.login();

await step('RIGHT_NUMBER_BY_CAMERA', async () => {
  const d = await desk(A);
  await d.code();
  await d.shot('desk-code');
  // The code as the browser draws it, in front of the phone's camera.
  const qr = await d.page.getByTestId('devices-qr').screenshot();
  const board = await d.context.newPage();
  await board.setViewportSize({ width: 1280, height: 720 });
  await board.setContent(`<body style="margin:0;background:#999;display:grid;place-items:center;height:100vh"><img style="height:520px" src="data:image/png;base64,${qr.toString('base64')}">`);
  const frame = await board.screenshot({ type: 'jpeg', quality: 90 });
  await board.close();
  writeFileSync('/tmp/camera.mjpeg', Buffer.concat([frame, frame, frame]));
  const withCamera = await chromium.launch({ args: [...webviewFlags, '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream', '--use-file-for-fake-video-capture=/tmp/camera.mjpeg'] });
  try {
    const p = await phone({ on: withCamera, camera: true, label: 'filex Android - Camera' });
    await p.on('connect');
    await p.page.locator('#scan-open').click();
    await p.on('consent', 40);
    has('the question', await p.text('#consent-title'), 'filex.test:8443');
    is('the account', await p.text('#consent-email'), EMAIL);
    is('http warning hidden', await p.page.locator('#consent-insecure').isHidden(), true);
    is('the number before the yes', await p.text('#consent-check'), '');
    await p.shot('phone-question');
    has('the browser names the phone', await d.page.getByTestId('devices-asks').textContent(), 'filex Android - Camera');
    await p.page.locator('#consent-yes').click();
    const n = await numberOf(p);
    await p.shot('phone-number');
    const three = await d.numbers();
    is('three numbers', new Set(three).size, 3);
    if (!three.includes(n)) throw new Error(`the phone's ${n} is not among ${three}`);
    await d.shot('desk-asks');
    is('keys before the pick', p.keys.size, 0);
    await d.pick(n);
    await p.files();
    await p.shot('phone-files');
    await d.row('filex Android - Camera').waitFor();
    has('ended', await d.page.getByTestId('devices-ended').textContent(), 'filex Android - Camera');
    await d.shot('desk-connected');
    const token = [...p.keys.values()][0];
    is('the key', await A.api.me(token), 200);
    // The app started again: the kept key opens the files.
    await p.page.reload();
    await p.files();
    await d.disconnect('filex Android - Camera');
    await d.shot('desk-disconnected');
    is('the key after Disconnect', await A.api.me(token), 401);
    await p.page.reload();
    await p.on('signedout');
    await p.shot('phone-signed-out');
    return `wire=${[...new Set(p.wire.filter((w) => w.includes('/device/')))].join(', ')}`;
  } finally { await withCamera.close(); }
});

await step('WRONG_NUMBER', async () => {
  const before = (await A.api.tokens()).length;
  const d = await desk(A);
  const p = await phone({ link: await d.code(), label: 'filex Android - Wrong' });
  const n = await askedOf(p, A);
  await d.pick((await d.numbers()).find((one) => one !== n));
  await d.page.getByTestId('devices-wrong').waitFor();
  has('told', await p.told(), 'The browser did not let this phone in');
  await p.shot('phone-refused');
  is('kept keys', p.keys.size, 0);
  is('keys on the server', (await A.api.tokens()).length, before);
  is('listed', await d.row('filex Android - Wrong').count(), 0);
  // The same code again says it was used.
  const again = await phone({ link: p.state.link });
  await again.yesToLink();
  has('told', await again.told(), 'already used by a phone');
});

await step('EXPIRED', async () => {
  const d = await desk(A);
  const made = await d.page.evaluate(async () => (await fetch('/api/auth/device/start', { method: 'POST' })).json());
  is('life', made.expires_in, 120);
  await sleep(122000);
  const p = await phone({ link: made.link });
  await p.yesToLink();
  has('told', await p.told(), 'no longer valid');
  has('wire', p.wire.join(), 'POST /api/auth/device/claim 410');
  await p.shot('phone-expired');
});

await step('CANCEL_IN_BROWSER', async () => {
  const d = await desk(A);
  const p = await phone({ link: await d.code(), label: 'filex Android - Cancelled' });
  await askedOf(p, A);
  await d.numbers();
  await d.page.getByTestId('devices-cancel').click();
  has('told', await p.told(), 'The browser did not let this phone in');
  is('kept keys', p.keys.size, 0);
});

await step('CANCEL_ON_PHONE', async () => {
  for (const when of ['question', 'wait']) {
    const d = await desk(A);
    const p = await phone({ link: await d.code(), label: `filex Android - No ${when}` });
    if (when === 'wait') await askedOf(p, A);
    else { await p.yesToLink(); await p.on('consent'); }
    await d.numbers();
    await p.page.locator('#consent-no').click();
    await p.on('connect');
    await d.page.getByTestId('devices-choices').waitFor({ state: 'detached', timeout: 15000 });
    await d.shot(`desk-phone-said-no-${when}`);
    is(`the browser's state (${when})`, await d.page.getByTestId('devices-pairing').getAttribute('data-state'), 'refused');
    is('kept keys', p.keys.size, 0);
    is('listed', await d.row('filex Android - No').count(), 0);
  }
});

await step('BROWSER_SIGNED_OUT_MEANWHILE', async () => {
  const d = await desk(A);
  const p = await phone({ link: await d.code() });
  await askedOf(p, A);
  await d.numbers();
  is('sign-out', (await d.page.evaluate(async () => (await fetch('/api/auth/logout', { method: 'POST' })).status)) < 300, true);
  has('told', await p.told(), 'that browser was signed out');
  is('kept keys', p.keys.size, 0);
});

await step('PLAIN_HTTP', async () => {
  const d = await desk(B);
  const p = await phone({ link: await d.code(), label: 'filex Android - Plain' });
  await p.page.locator('#ask-yes').waitFor();
  has('the outside link', await p.text('#ask-text'), `http://${lan}:5302`);
  await p.yesToLink();
  await p.on('consent');
  is('http warning shown', await p.page.locator('#consent-insecure').isVisible(), true);
  is('the address', await p.text('#consent-server'), `http://${lan}:5302`);
  await p.shot('phone-http-question');
  await p.page.locator('#consent-yes').click();
  const n = await numberOf(p);
  await d.numbers();
  await d.pick(n);
  await p.files();
  is('marked in the bar', await p.page.locator('#appbar-server .insecure').count(), 1);
  await p.shot('phone-http-files');
  await d.row('filex Android - Plain').waitFor();
  // Signing out on the phone ends the key on the server.
  const token = [...p.keys.values()][0];
  is('the key', await B.api.me(token), 200);
  await p.page.locator('#menu-button').click();
  await p.page.locator('#workspace-signout').click();
  await p.page.locator('#ask-yes').click();
  await p.on('connect');
  is('the key after Sign out', await B.api.me(token), 401);
  is('kept keys', p.keys.size, 0);
});

await step('OLD_SERVER', async () => {
  const p = await phone({ link: `filex://connect?${new URLSearchParams({ server: OLD.url, ticket: randomBytes(32).toString('base64url') })}` });
  await p.yesToLink();
  has('told', await p.told(), 'its filex is too old');
  await p.shot('phone-old-server');
  return p.wire.filter((w) => w.includes('device') || w.includes('console')).join(', ').slice(0, 300);
});

await step('UNREACHABLE', async () => {
  const p = await phone({ link: `filex://connect?${new URLSearchParams({ server: `http://${lan}:5999`, ticket: randomBytes(32).toString('base64url') })}` });
  await p.yesToLink();
  has('told', await p.told(), 'cannot reach');
  has('why', p.wire.join(' '), 'ERR_CONNECTION_REFUSED');
});

await step('UPLOAD_BUTTON', async () => {
  const { p } = await connected(A, 'filex Android - Upload');
  let browsers = 0;
  p.page.on('filechooser', () => { browsers++; });
  const press = async (times) => {
    await p.page.locator('.fe-fab').click();
    for (const t0 = Date.now(); p.picks.length < times && Date.now() - t0 < 10000;) await sleep(100);
    await sleep(500);
  };
  await press(1);
  await press(2);
  is('the root', p.picks, ['Files://', 'Files://']);
  await p.page.locator('[data-fe-path="Files://Docs"]').first().dblclick();
  await sleep(2000);
  await p.shot('phone-upload-docs');
  await press(3);
  is('the folder', p.picks[2], 'Files://Docs');
  is("the browser's own picker", browsers, 0);
});

await step('USED_AFTER_CONNECTING', async () => {
  const { p, token } = await connected(A, 'filex Android - First');
  const again = await phone({ link: p.state.link, label: 'filex Android - Second' });
  await again.yesToLink();
  has('told', await again.told(), 'already used by a phone');
  is('kept keys', again.keys.size, 0);
  is('the first phone goes on', await A.api.me(token), 200);
  return again.wire.filter((w) => w.includes('/device/')).join(', ');
});

/** What the app would call to give up something of an account on this phone. */
const GIVES_UP = /\.(deleteToken|forgetFolders|removePin|releaseFolder|cancelUploads|dropSave)$/;
const someone = async (name) => {
  const who = { email: `${name}-${randomBytes(3).toString('hex')}@example.org`, password: randomBytes(12).toString('hex') };
  const made = await A.api.call('POST', '/api/admin/users', { ...who, display_name: name, role: 'user' });
  if (made.status >= 300) throw new Error(`create ${name}: ${made.status} ${made.text.slice(0, 200)}`);
  return who;
};
/** The key a kept folder has, asked for as the app's native side does; `for_device` false: one the person made. */
const folderKey = async (token, forDevice) => {
  const res = await fetch(`${A.base}/api/tokens`, { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, body: JSON.stringify({ label: `Docs ${forDevice}`, scopes: 'read,write,delete,root:Files://Docs', ...(forDevice ? { for_device: true } : {}) }) });
  const body = await res.json();
  if (!body.token) throw new Error(`folder key: ${res.status} ${JSON.stringify(body).slice(0, 200)}`);
  return body.token;
};
const listWith = async (token) => (await fetch(`${A.base}/api/files/manager?action=index&path=${encodeURIComponent('Files://Docs')}`, { headers: { Authorization: `Bearer ${token}` } })).status;
/** Two people with a phone each, the first about to change the password. */
const twoPeople = async (tag) => {
  const who = await someone(`${tag}-one`), other = await someone(`${tag}-other`);
  const one = await connected(A, `filex Android - ${tag} one`, undefined, undefined, who);
  const two = await connected(A, `filex Android - ${tag} other`, undefined, undefined, other);
  one.p.holds();
  const keys = { app: one.token, folder: await folderKey(one.token, true), own: await folderKey(one.token, false), otherApp: two.token, otherFolder: await folderKey(two.token, true) };
  is('keys before', [await A.api.me(keys.app), await listWith(keys.folder), await listWith(keys.own), await A.api.me(keys.otherApp), await listWith(keys.otherFolder)], [200, 200, 200, 200, 200]);
  one.p.asked.length = 0;
  return { who, one, two, keys };
};
const othersGoOn = async (two, keys) => {
  is("the other person's keys", [await A.api.me(keys.otherApp), await listWith(keys.otherFolder)], [200, 200]);
  await two.p.page.reload();
  await two.p.files();
};

let live = '';
await step('PASSWORD_TICKED', async () => {
  const { who, one, two, keys } = await twoPeople('ticked');
  const said = await one.d.changePassword(randomBytes(12).toString('hex'), true);
  is('keys after', [await A.api.me(keys.app), await listWith(keys.folder), await listWith(keys.own)], [401, 401, 200]);
  is('the browser stays in', (await one.d.page.request.get('/api/auth/me')).status(), 200);
  // The next request of the open file view.
  one.p.wire.length = 0;
  await one.p.page.locator('[data-fe-path="Files://Docs"]').first().dblclick();
  for (const t0 = Date.now(); Date.now() - t0 < 15000 && (await one.p.view()) !== 'signedout';) await sleep(200);
  live = await one.p.view();
  has('the next request', one.p.wire.join(', '), ' 401');
  await one.p.shot('password-ticked-open');
  // And the next start of the app.
  await one.p.page.reload();
  await one.p.on('signedout');
  const words = [await one.p.page.locator('#signedout h1').textContent(), await one.p.text('#signedout-reason'), await one.p.text('#signin-again')];
  is('its account', (await one.p.text('#signedout-account')).includes(who.email), true);
  await one.p.shot('password-ticked-start');
  is('given up on this phone', one.p.asked.filter((a) => GIVES_UP.test(a)), []);
  await othersGoOn(two, keys);
  // Connected again: the same account, with what it had here.
  await one.d.devices();
  one.p.state.link = await one.d.code();
  await one.p.page.reload();
  const n = await askedOf(one.p, A, who.email);
  await one.d.numbers();
  await one.d.pick(n);
  await one.p.files();
  is('one account, one key', one.p.keys.size, 1);
  const fresh = [...one.p.keys.values()][0];
  is('a new key', [fresh !== keys.app, await A.api.me(fresh)], [true, 200]);
  is('given up after connecting again', one.p.asked.filter((a) => GIVES_UP.test(a)), []);
  await one.p.page.locator('#menu-button').click();
  await one.p.page.locator('#menu-offline').click();
  has('the kept file', await one.p.text('#offline-list'), 'readme.txt');
  await one.p.shot('password-ticked-again');
  return `answer=${JSON.stringify(said)} words=${JSON.stringify(words)}`;
});

await step('PASSWORD_TICKED_WHILE_OPEN', async () => {
  is('the screen after the refused request', live, 'signedout');
});

/** An answer of someone else than the server, readable by the app's page as the server's own are. */
const say = (status, body, headers = {}) => (req, res) => {
  if (!req.url.startsWith('/api/') || req.method === 'OPTIONS') return false;
  res.writeHead(status, { 'Access-Control-Allow-Origin': req.headers.origin ?? '*', 'Content-Type': typeof body === 'string' ? 'text/html' : 'application/json', ...headers });
  res.end(typeof body === 'string' ? body : JSON.stringify(body));
  return true;
};
const reload = (p, times = 1) => p.page.evaluate(async (n) => { for (let i = 0; i < n; i++) await document.querySelector('filex-explorer').reload().catch(() => undefined); }, times);

await step('SERVER_TROUBLE_KEEPS_THE_SCREEN', async () => {
  const { p, token } = await connected(A, 'filex Android - Trouble');
  await p.page.evaluate(() => { window.__errors = 0; document.querySelector('filex-explorer').addEventListener('error', () => { window.__errors++; }); });
  let questions = 0;
  p.page.on('request', (r) => { if (r.url().endsWith('/api/auth/me')) questions++; });
  const said = [];
  const cases = {
    'no network': (req, res) => { res.destroy(); return true; },
    403: say(403, { error: 'forbidden' }),
    500: say(500, { error: 'internal' }),
    502: say(502, '<h1>Bad gateway</h1>'),
    'a proxy sign-in page': say(401, '<!doctype html><title>Sign in</title>'),
    'a proxy that refuses all': say(401, { error: 'unauthorized' }),
    'a proxy that leads away': say(302, '', { Location: 'https://filex.test:8443/login' }),
  };
  for (const [what, answer] of Object.entries(cases)) {
    // Past the rest after the last question.
    await sleep(3200);
    questions = 0;
    const errors = await p.page.evaluate(() => window.__errors);
    instead = answer;
    try {
      await reload(p, 5);
      await sleep(1500);
    } finally { instead = null; }
    const failed = (await p.page.evaluate(() => window.__errors)) - errors;
    if (!failed) throw new Error(`${what}: the file view did not fail`);
    is(`${what}: the screen`, await p.view(), 'explorer');
    is(`${what}: questions`, questions, 1);
    said.push(`${what}: ${failed} failures`);
  }
  await reload(p);
  await p.files();
  is('the same key', [[...p.keys.values()][0] === token, await A.api.me(token)], [true, 200]);
  return said.join('; ');
});

await step('BACK_IN_FRONT', async () => {
  const { d, p, token } = await connected(A, 'filex Android - Return');
  const away = async () => {
    await p.page.evaluate(() => { window.__fire('appStateChange', { isActive: false }); });
    await sleep(300);
    p.wire.length = 0;
    await p.page.evaluate(() => { window.__fire('appStateChange', { isActive: true }); });
  };
  await away();
  await sleep(1500);
  has('asked', p.wire.join(), 'GET /api/auth/me 200');
  is('a good key', await p.view(), 'explorer');
  await d.disconnect('filex Android - Return');
  is('the key after Disconnect', await A.api.me(token), 401);
  is('nothing asked yet', await p.view(), 'explorer');
  p.asked.length = 0;
  await away();
  await p.on('signedout', 10);
  is('given up on this phone', p.asked.filter((a) => GIVES_UP.test(a)), []);
});

await step('UNSAVED_TEXT_STAYS', async () => {
  const { d, p, token } = await connected(A, 'filex Android - Unsaved');
  const note = `${A.dir}/files/note.md`;
  await p.page.locator('[data-fe-path="Files://note.md"]').first().click({ button: 'right' });
  await p.page.locator('.fe-ctx, .fe-sheet').last().getByRole('menuitem', { name: /^Open$/ }).click();
  const text = p.page.locator('.fe-preview__md-split-input');
  await text.fill('written on the phone');
  await d.disconnect('filex Android - Unsaved');
  const save = p.page.locator('.fe-preview__md-split-bar button');
  await save.click();
  await p.on('signedout', 10);
  is('not saved', readFileSync(note, 'utf8'), 'as it was\n');
  await p.shot('unsaved-signed-out');
  // Signed in again by a code, as the phone's camera app opens it.
  await d.devices();
  const link = await d.code();
  await p.page.evaluate((url) => { window.__fire('appUrlOpen', { url }); }, link);
  const n = await askedOf(p, A);
  await d.numbers();
  await d.pick(n);
  await p.on('explorer');
  is('the text', await text.inputValue(), 'written on the phone');
  await p.shot('unsaved-again');
  await save.click();
  for (const t0 = Date.now(); Date.now() - t0 < 10000 && readFileSync(note, 'utf8') !== 'written on the phone';) await sleep(200);
  is('saved with the new key', readFileSync(note, 'utf8'), 'written on the phone');
  is('a new key', [...p.keys.values()][0] !== token, true);
});

await step('PASSWORD_UNTICKED', async () => {
  const { one, two, keys } = await twoPeople('unticked');
  const said = await one.d.changePassword(randomBytes(12).toString('hex'), false);
  is('keys after', [await A.api.me(keys.app), await listWith(keys.folder), await listWith(keys.own)], [200, 200, 200]);
  one.p.wire.length = 0;
  await one.p.page.locator('[data-fe-path="Files://Docs"]').first().dblclick();
  await sleep(2000);
  is('still in the file view', await one.p.view(), 'explorer');
  is('refused', one.p.wire.filter((w) => w.endsWith(' 401')), []);
  await one.p.page.reload();
  await one.p.files();
  is('the same key', [...one.p.keys.values()][0] === keys.app, true);
  is('given up on this phone', one.p.asked.filter((a) => GIVES_UP.test(a)), []);
  await othersGoOn(two, keys);
  return `answer=${JSON.stringify(said)}`;
});

await step('LANGUAGE_PACK', async () => {
  const GERMAN = 'https://raw.githubusercontent.com/BRF-Tech/filex-lang-de/639a761bc1b28879bc4ad4430dfb4f9f1cecefa6/';
  const DE = JSON.parse(readFileSync('fixtures/mobile-de.json', 'utf8'));
  const [manifest, english] = await Promise.all(['filex-app.json', 'catalogue/filex-catalogue-en.json'].map(async (f) => (await fetch(GERMAN + f)).json()));
  const german = manifest.ui_locales.de;
  Object.assign(german, DE);
  const form = new FormData();
  form.append('manifest', new Blob([JSON.stringify(manifest)], { type: 'application/json' }), 'filex-app.json');
  const put = await A.api.call('POST', '/api/admin/app-plugins', form);
  if (put.status >= 300) throw new Error(`install: ${put.status} ${put.text.slice(0, 300)}`);
  const branding = (await A.api.call('GET', '/api/public/branding')).json;
  has('offered', JSON.stringify(branding.ui_locales), '"de"');
  const served = (await A.api.call('GET', '/api/public/ui-locales/de')).json;
  const mobile = Object.keys(DE).filter((k) => served.strings?.[k] === DE[k]);
  is('the app\'s keys served', mobile.length, Object.keys(DE).length);
  const look = (p) => p.page.evaluate(() => {
    const texts = new Set();
    const walk = (node) => {
      if (node.nodeType === 3) { const t = node.data.replace(/\s+/g, ' ').trim(); if (t) texts.add(t); return; }
      if (node.nodeType === 1) {
        if (/^(STYLE|SCRIPT|svg)$/.test(node.tagName)) return;
        for (const a of ['aria-label', 'title', 'placeholder']) { const v = node.getAttribute(a); if (v) texts.add(v.trim()); }
        if (node.shadowRoot) walk(node.shadowRoot);
      }
      for (const child of node.childNodes) walk(child);
    };
    walk(document.querySelector('#fx filex-explorer'));
    const shell = {};
    for (const el of document.querySelectorAll('[data-s]')) shell[el.dataset.s] = el.textContent;
    return { texts: [...texts], shell, lang: document.documentElement.lang };
  });
  const only = (texts, mine, other) => { const a = new Set(Object.values(mine)), b = new Set(Object.values(other)); return texts.filter((t) => a.has(t) && !b.has(t) && t !== 'Files'); };
  const said = [];
  const speaks = (what, seen, lang) => {
    const de = only(seen.texts, german, english), en = only(seen.texts, english, german);
    said.push(`${what}: lang=${seen.lang} german=${de.length} english=${en.length}`);
    is(`${what} lang`, seen.lang, lang);
    if (lang === 'de' ? de.length < 3 || en.length : en.length < 3 || de.length) throw new Error(`${what}: german ${de.slice(0, 5)}, english ${en.slice(0, 5)}`);
    is(`${what} the shell`, seen.shell.offline, lang === 'de' ? DE['mobile.offline'] : 'Offline files');
  };
  // A German phone, an account that chose nothing.
  const mine = async () => (await A.api.call('GET', '/api/auth/me')).json.user;
  const one = await connected(A, 'filex Android - German', ['de-DE'], async () => {
    // The browser's sign-in keeps the browser's language on the account.
    const me = await mine();
    said.push(`after the browser's sign-in the account has ${JSON.stringify(me.locale ?? null)}`);
    is('cleared', (await A.api.call('PATCH', `/api/admin/users/${me.id}`, { locale: '' })).status, 200);
    is('the account chose nothing', (await mine()).locale || '', '');
  });
  await sleep(1500);
  speaks('a German phone', await look(one.p), 'de');
  await one.p.shot('phone-german');
  // An English phone, an account set to German.
  const id = (await A.api.call('GET', '/api/auth/me')).json.user.id;
  is('the account\'s language', (await A.api.call('PATCH', `/api/admin/users/${id}`, { locale: 'de' })).status, 200);
  const two = await connected(A, 'filex Android - Account', ['en-US']);
  await sleep(1500);
  speaks('a German account', await look(two.p), 'de');
  // The pack taken off the server: English at the next start.
  const list = (await A.api.call('GET', '/api/admin/app-plugins')).json;
  const row = (Array.isArray(list) ? list : list.plugins ?? list.items ?? list.app_plugins ?? []).find((x) => x.name === manifest.name);
  if (!row) throw new Error(`the pack is not listed: ${JSON.stringify(list).slice(0, 300)}`);
  let off;
  for (const at of [row.name, row.id].filter(Boolean)) { off = await A.api.call('DELETE', `/api/admin/app-plugins/${at}`); if (off.status < 300) break; }
  if (off.status >= 300) throw new Error(`removing the pack: ${off.status} ${off.text.slice(0, 200)}`);
  is('gone', (await A.api.call('GET', '/api/public/ui-locales/de')).status, 404);
  await two.p.page.reload();
  await two.p.files();
  await sleep(1500);
  speaks('without the pack', await look(two.p), 'en');
  await A.api.call('PATCH', `/api/admin/users/${id}`, { locale: '' });
  return said.join('; ');
});

await browser.close();
await phones.close();
for (const s of servers) s.child.kill();
console.log(`RESULT=${failures ? `fail (${failures})` : 'pass'}`);
process.exit(failures ? 1 : 0);
