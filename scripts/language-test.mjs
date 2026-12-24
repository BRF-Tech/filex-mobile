#!/usr/bin/env node
// Which language the app speaks, on an emulator against a throwaway filex
// server with a language pack. The order, for the file view and the app's own
// screens and notifications alike: the account's language, else the phone's
// when the server or the app has it, else the server's default, else English.
//
//   ACCOUNT   an English phone, an account set to German: all in German
//   EMPTY     a German phone, an account that never chose: German as well,
//             and the account is not written to
//   NOTIFY    an upload's notification and the channels, in German
//   OFFLINE   no network at the next start: the app still speaks German
//   LOCKED    so does a locked account's prompt and its lock screen
//   TURKISH   an account set to Turkish, on an English phone
//   RELOADS   the page loaded again thirty times: the files are there each time
//   RTL       an account in a right-to-left language (pictures, light and dark)
//   FORGOTTEN no account left: the phone's language again
//   DEFAULT   a phone in a language nobody has: the server's default
//   REMOVED   the pack taken off the server: English
//
//   node scripts/language-test.mjs --serial SERIAL --server URL --host-server URL --admin-email EMAIL
//        --admin-password-file FILE --apk APK --test-apk APK --container NAME --out DIR [--adb PATH]
//
// The emulator needs a userdebug image (google_apis), whose WebView shows its
// page to DevTools. --container is the server's, restarted for DEFAULT. Each
// step prints NAME=pass|fail, the last line RESULT=pass|fail.
import { spawnSync } from 'node:child_process';
import { randomBytes, randomInt } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import {
  APP, TEST_BROWSER, byId, device, parseArgs, serverApi, shareToApp, shown, signInWithTestBrowser, sleep,
} from './lib/device.mjs';
import { arabicPack, germanPack, installPack } from './lib/language-packs.mjs';
import { spot, webview } from './lib/webview.mjs';

const args = parseArgs(process.argv.slice(2));
for (const need of ['serial', 'server', 'host-server', 'admin-email', 'admin-password-file', 'apk', 'test-apk', 'container', 'out']) {
  if (!args[need]) {
    console.error(`missing --${need}: see the top of scripts/language-test.mjs`);
    process.exit(2);
  }
}
const ADB = args.adb || process.env.ADB || 'adb';
const adminPassword = readFileSync(args['admin-password-file'], 'utf8').trim();
const host = args['host-server'].replace(/\/$/, '');
const api = serverApi(host);
args.out = resolve(args.out);
mkdirSync(args.out, { recursive: true });

const pin = String(randomInt(100000, 999999));
const dev = device(args.serial, ADB, { pin });
const { adb, sh, screen, tap, fill, until, keyboardDown } = dev;
const visible = (id) => (nodes) => { const n = byId(id)(nodes); return shown(n) && n; };
const picture = (name) => writeFileSync(join(args.out, `${name}.png`), dev.screenshot());
const start = () => sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
const stop = () => sh('am', 'force-stop', APP);
const phoneLanguage = (tag) => sh('cmd', 'locale', 'set-app-locales', APP, '--locales', tag);

let failures = 0;
const passed = new Set();
async function step(name, fn, ...needs) {
  const t0 = Date.now();
  const missing = needs.filter((n) => !passed.has(n));
  try {
    if (missing.length) throw new Error(`needs ${missing.join(', ')}`);
    const said = await fn();
    passed.add(name);
    console.log(`${name}=pass SECS=${Math.round((Date.now() - t0) / 1000)}${said ? ` ${said}` : ''}`);
  } catch (err) {
    failures++;
    console.log(`${name}=fail SECS=${Math.round((Date.now() - t0) / 1000)} reason=${JSON.stringify(String(err?.message ?? err))}`);
    try {
      picture(`fail-${name.toLowerCase()}`);
    } catch { /* the failure is counted already */ }
  }
}

/** Every problem of a step at once: one run says all that is wrong. */
function all(checks) {
  const wrong = checks.filter(Boolean);
  if (wrong.length) throw new Error(wrong.join('; '));
}
const same = (what, is, want) => (is === want ? '' : `${what}: "${is}", not "${want}"`);

async function inPage(work) {
  const page = await webview(ADB, args.serial, sh('pidof', APP).trim());
  try {
    return await work(page);
  } finally {
    page.close();
  }
}

/** What the page says: the file view's texts, the shell's own by their key, and how it is set. */
const LOOK = `(() => {
  const texts = [];
  const walk = (node) => {
    if (node.nodeType === 3) { const t = node.data.replace(/\\s+/g, ' ').trim(); if (t) texts.push(t); return; }
    if (node.nodeType === 1) {
      if (/^(STYLE|SCRIPT|svg)$/.test(node.tagName)) return;
      for (const a of ['aria-label', 'title', 'placeholder']) { const v = node.getAttribute(a); if (v) texts.push(v.trim()); }
      if (node.shadowRoot) walk(node.shadowRoot);
    }
    for (const child of node.childNodes) walk(child);
  };
  const fx = document.querySelector('#fx filex-explorer');
  if (fx) walk(fx);
  const shell = {};
  for (const el of document.querySelectorAll('[data-s]')) shell[el.dataset.s] = el.textContent;
  const root = fx && (fx.shadowRoot || fx).querySelector('[dir]');
  return {
    texts: [...new Set(texts)], shell, lang: document.documentElement.lang, dir: document.documentElement.dir || 'ltr',
    fxDir: root ? root.getAttribute('dir') : '', phone: [...navigator.languages].join(','),
    view: document.querySelector('#shell').hidden ? 'explorer' : document.querySelector('#shell').dataset.view,
  };
})()`;
const look = () => inPage((page) => page.evaluate(LOOK));

/** The language of the file view: the texts on the screen that only the one language has. */
let german;
let english;
function explorerIn(texts) {
  const de = new Set(Object.values(german));
  const en = new Set(Object.values(english));
  // "Files" is the storage's own name.
  const hits = (mine, theirs) => texts.filter((t) => mine.has(t) && !theirs.has(t) && t !== 'Files');
  return { de: hits(de, en), en: hits(en, de) };
}
function germanView(seen) {
  const { de, en } = explorerIn(seen.texts);
  return de.length >= 3 && !en.length ? '' : `the file view: ${de.length} German texts, ${en.length} English (${en.slice(0, 4).join(', ')})`;
}
function englishView(seen) {
  const { de, en } = explorerIn(seen.texts);
  return en.length >= 3 && !de.length ? '' : `the file view: ${en.length} English texts, ${de.length} German (${de.slice(0, 4).join(', ')})`;
}
const fixture = (code) => JSON.parse(readFileSync(new URL(`../tests/fixtures/mobile-${code}.json`, import.meta.url), 'utf8'));
const DE = fixture('de');
const AR = fixture('ar');
/** The questions of the lock and of signing out: the app's own words, whatever a pack has (src/own-words.ts). */
const OWN_DE = { prompt: 'filex entsperren', unlock: 'Entsperren', title: 'filex ist gesperrt', signOut: 'Abmelden', cancel: 'Abbrechen' };
const OWN = { prompt: 'Unlock filex', unlock: 'Unlock', title: 'filex is locked', signOut: 'Sign out of this account on this phone? Where the server allows it, the phone’s key there is revoked too.' };
/** The shell in a pack's words, and in English where the pack has none. */
const shellIn = (seen, pack) => [
  ...['uploadBackground', 'offline', 'switchAccount', 'menuSignOut', 'cancelStep'].map((key) => same(`the app's ${key}`, seen.shell[key], pack[`mobile.${key}`])),
  same('a text the pack lacks', seen.shell.savedAccounts, 'Saved accounts'),
  // The packs have these too: the app keeps its own.
  same('the app’s own word', seen.shell.signOut, pack === DE ? OWN_DE.signOut : 'Sign out'), same('the answer no', seen.shell.cancel, pack === DE ? OWN_DE.cancel : 'Cancel'),
];

const people = [];
let admin;
async function person(name, locale) {
  const who = { name, email: `${name}-${randomBytes(4).toString('hex')}@example.org`, password: randomBytes(18).toString('hex') };
  await api.createUser(admin, who.email, who.password);
  who.cookie = await api.login(who.email, who.password);
  who.id = JSON.parse((await api.call('GET', '/api/auth/me', { cookie: who.cookie })).text).user.id;
  await setLocale(who, locale);
  people.push(who);
  return who;
}
async function setLocale(who, locale) {
  const set = await api.call('PATCH', `/api/admin/users/${who.id}`, { cookie: admin, body: { locale } });
  if (set.status !== 200) throw new Error(`the language of ${who.name}: HTTP ${set.status}`);
}
const accountLocale = async (who) => JSON.parse((await api.call('GET', '/api/auth/me', { cookie: who.cookie })).text).user.locale ?? '';

async function enterPin() {
  await sleep(800);
  dev.type(pin);
  sh('input', 'keyevent', '66');
  await sleep(1500);
}

/** The whole phone in one language: a new start of Android above its kernel (userdebug images). */
async function systemLanguage(tag) {
  adb('root');
  adb('wait-for-device');
  sh('setprop', 'persist.sys.locale', tag);
  sh('stop');
  await sleep(3000);
  sh('start');
  await sleep(10000);
  for (const t0 = Date.now(); !/Service package: found/.test(sh('service', 'check', 'package')) || sh('pidof', 'com.android.systemui').trim() === ''; await sleep(2000)) {
    if (Date.now() - t0 > 180000) throw new Error('Android did not come back');
  }
  await sleep(15000);
  sh('input', 'keyevent', 'KEYCODE_WAKEUP');
  sh('wm', 'dismiss-keyguard');
  await sleep(2000);
}

async function files() {
  await until('the file list', (nodes) => nodes.some((n) => n.pkg === APP && n.text === 'readme.txt'), 60);
  await sleep(1500);
}
/** The tour comes up over the list a moment after it, once in a new install. */
async function skipTour() {
  for (const t0 = Date.now(); Date.now() - t0 < 10000; await sleep(700)) {
    const skip = screen().find((n) => n.pkg === APP && Object.values(TOUR).includes(n.text));
    if (!skip) continue;
    tap(skip);
    await sleep(1000);
    return;
  }
}
const TOUR = { en: 'Skip tour', tr: 'Turu atla' };

/** A new install, in `phone`'s language ('' the system's), with `who` signed in. */
async function fresh(phone, who, { lock = false } = {}) {
  sh('pm', 'clear', APP);
  if (phone) phoneLanguage(phone);
  sh('pm', 'grant', APP, 'android.permission.POST_NOTIFICATIONS');
  start();
  await until('Connect', visible('server'), 60);
  const connect = await look();
  await signIn(who, { lock });
  return connect;
}
async function signIn(who, { lock = false } = {}) {
  fill(await until('the address field', visible('server'), 30), args.server);
  await sleep(400);
  await keyboardDown();
  if (lock) tap(await until('the lock choice', visible('biometric'), 10));
  tap(await until('Add the account', visible('pair'), 10));
  await signInWithTestBrowser(dev, { api, email: who.email, password: who.password, unlock: lock ? enterPin : undefined });
  await files();
  await skipTour();
}

function install(apk, ...flags) {
  const r = adb('install', ...flags, apk);
  if (r.code !== 0 || !/Success/.test(r.out)) throw new Error(`install ${apk}: ${(r.out + r.err).trim()}`);
}

const who = {};
await step('PREPARE', async () => {
  sh('svc', 'power', 'stayon', 'true');
  sh('settings', 'put', 'secure', 'autofill_service', 'null');
  sh('input', 'keyevent', 'KEYCODE_WAKEUP');
  sh('wm', 'dismiss-keyguard');
  admin = await api.login(args['admin-email'], adminPassword);
  const pack = await germanPack();
  german = pack.manifest.ui_locales.de;
  english = pack.english;
  TOUR.de = german['tour.skip'];
  await installPack(host, admin, pack.manifest);
  await installPack(host, admin, arabicPack());
  const offered = JSON.parse((await api.call('GET', '/api/public/branding')).text);
  who.german = await person('german', 'de');
  who.nothing = await person('nothing', '');
  who.locked = await person('locked', 'de');
  who.turkish = await person('turkish', 'tr');
  who.arabic = await person('arabic', 'ar');
  install(args.apk);
  install(args['test-apk'], '-t');
  sh('cmd', 'role', 'add-role-holder', '--user', '0', 'android.app.role.BROWSER', TEST_BROWSER);
  sh('pm', 'disable-user', '--user', '0', 'com.android.chrome');
  return `languages=${offered.locales.join(',')}`;
});

await step('ACCOUNT', async () => {
  await fresh('en-US', who.german);
  picture('de-account');
  const seen = await look();
  console.log(`  phone=${seen.phone} lang=${seen.lang} german=${explorerIn(seen.texts).de.length} english=${explorerIn(seen.texts).en.length}`);
  tap(await until('the menu', visible('menu-button'), 10));
  await sleep(700);
  picture('de-menu');
  all([germanView(seen), ...shellIn(seen, DE), same('lang', seen.lang, 'de'),
    same('the menu button', (await inPage((page) => page.evaluate("document.querySelector('#menu-button').getAttribute('aria-label')"))), DE['mobile.menu'])]);
}, 'PREPARE');

/** The first native answer after a reload can be lost (6 of 43 times on Android 16): the app must not wait for it with an empty screen. */
await step('RELOADS', async () => {
  let slowest = 0;
  for (let i = 1; i <= 30; i++) {
    await inPage(async (page) => {
      await page.send('Page.enable');
      await page.evaluate('window.beforeReload = true');
      await page.send('Page.reload');
      const t0 = Date.now();
      while (!(await page.evaluate("!window.beforeReload && Boolean(document.querySelector('[data-fe-path]'))").catch(() => false))) {
        if (Date.now() - t0 > 30_000) throw new Error(`reload ${i}: no file list, on the screen: ${(await page.evaluate(LOOK)).view}`);
        await sleep(200);
      }
      slowest = Math.max(slowest, Date.now() - t0);
    });
  }
  return `slowest=${slowest}ms`;
}, 'ACCOUNT');

await step('EMPTY', async () => {
  const connect = await fresh('de-DE', who.nothing);
  picture('de-empty');
  const seen = await look();
  const kept = await accountLocale(who.nothing);
  console.log(`  phone=${seen.phone} lang=${seen.lang} german=${explorerIn(seen.texts).de.length} english=${explorerIn(seen.texts).en.length} account="${kept}"`);
  all([same('Connect before a server is known', connect.shell.title, 'Connect to your filex'),
    germanView(seen), ...shellIn(seen, DE), same('lang', seen.lang, 'de'), same('the account', kept, '')]);
}, 'PREPARE');

await step('NOTIFY', async () => {
  const shared = await shareToApp(dev, `filex-lang-${Date.now()}.txt`, { megabytes: 40 });
  let bar;
  try {
    const button = await until('the share bar', visible('share-upload'), 30);
    bar = [same('the share bar', button.text, DE['mobile.uploadHere']),
      screen().some((n) => n.text === '1 Datei zum Hochladen') ? '' : 'the share bar does not say "1 Datei zum Hochladen"'];
    picture('de-share');
    // The app tells of a finished upload only while it is not on the screen.
    tap(button);
    await sleep(700);
    sh('input', 'keyevent', 'KEYCODE_HOME');
    const done = DE['mobile.android.upload_done_title'];
    for (let i = 0; i < 90 && !sh('dumpsys', 'notification', '--noredact').includes(done); i++) await sleep(1000);
  } finally {
    shared.done();
  }
  const dump = sh('dumpsys', 'notification', '--noredact');
  const channels = [...dump.matchAll(/NotificationChannel\{mId='([\w-]+)', mName=([^,]*)/g)].map((m) => `${m[1]}=${m[2]}`);
  sh('cmd', 'statusbar', 'expand-notifications');
  await sleep(1500);
  picture('de-notification');
  sh('cmd', 'statusbar', 'collapse');
  await sleep(800);
  all([...bar, ...['transfer_channel_progress', 'transfer_channel_problems', 'upload_done_title'].map((key) => (
    dump.includes(DE[`mobile.android.${key}`]) ? '' : `no "${DE[`mobile.android.${key}`]}" (${[...new Set(channels)].join(', ')})`)),
  dump.includes('1 Datei ist auf dem Server.') ? '' : 'the notification does not say "1 Datei ist auf dem Server."']);
}, 'EMPTY');

const network = (on) => {
  sh('svc', 'wifi', on ? 'enable' : 'disable');
  sh('svc', 'data', on ? 'enable' : 'disable');
};
await step('OFFLINE', async () => {
  stop();
  network(false);
  try {
    await sleep(3000);
    start();
    await until('the offline files', (nodes) => visible('offline-close')(nodes) || nodes.some((n) => n.pkg === APP && [DE['mobile.retry'], 'Try again'].includes(n.text)), 60);
    await sleep(800);
    picture('de-offline');
    const said = await inPage((page) => page.evaluate("document.querySelector('.empty-title') ? [...document.querySelectorAll('.unreachable .empty-title, .unreachable .primary')].map((e) => e.textContent.trim()).join('|') : ''"));
    all([same('without a network', said, `${DE['mobile.unreachableTitle']}|${DE['mobile.retry']}`), same('lang', (await look()).lang, 'de')]);
  } finally {
    network(true);
    await sleep(8000);
  }
}, 'EMPTY');

await step('LOCKED', async () => {
  sh('locksettings', 'set-pin', pin);
  await fresh('en-US', who.locked, { lock: true });
  stop();
  start();
  const prompt = await until('the lock', (nodes) => nodes.find((n) => n.pkg !== APP && [OWN_DE.prompt, OWN.prompt, DE['mobile.android.unlock']].includes(n.text)), 40);
  picture('de-lock-prompt');
  sh('input', 'keyevent', '4');
  const unlock = await until('the lock screen', visible('unlock'), 20);
  await sleep(500);
  picture('de-locked');
  const seen = await look();
  all([same('the prompt', prompt.text, OWN_DE.prompt), same('the button', unlock.text, OWN_DE.unlock),
    same('the title', seen.shell.lockedTitle, OWN_DE.title), same('the other way', seen.shell.otherAccount, DE['mobile.otherAccount'])]);
}, 'PREPARE');
sh('locksettings', 'clear', '--old', pin);

await step('TURKISH', async () => {
  await fresh('en-US', who.turkish);
  const seen = await look();
  picture('tr-account');
  all([same('the app', seen.shell.offline, 'Çevrimdışı dosyalar'), same('lang', seen.lang, 'tr'),
    seen.texts.some((t) => /[ğışçöüİ]/i.test(t)) ? '' : 'the file view has no Turkish text']);
}, 'PREPARE');

await step('RTL', async () => {
  await fresh('en-US', who.arabic);
  const seen = await look();
  picture('rtl-light');
  tap(await until('the menu', visible('menu-button'), 10));
  await sleep(700);
  picture('rtl-menu');
  tap(await until('the settings', visible('menu-settings'), 10));
  // Of the page: Android's own tree of it can stay on the screen before.
  await inPage((page) => spot(dev, page, '#settings-close', 20));
  sh('cmd', 'uimode', 'night', 'yes');
  await sleep(2000);
  picture('rtl-settings-dark');
  const wide = await inPage((page) => page.evaluate('document.documentElement.scrollWidth - innerWidth'));
  sh('cmd', 'uimode', 'night', 'no');
  all([same('the direction', seen.dir, 'rtl'), same('the file view’s direction', seen.fxDir, 'rtl'), ...shellIn(seen, AR),
    wide > 0 ? `the page is ${wide}px too wide` : '']);
}, 'PREPARE');

await step('FORGOTTEN', async () => {
  stop();
  start();
  await files();
  tap(await until('the menu', visible('menu-button'), 10));
  tap(await until('sign out', visible('workspace-signout'), 10));
  const yes = await until('the question', visible('ask-yes'), 10);
  picture('rtl-question');
  const asked = await inPage((page) => page.evaluate("document.querySelector('#ask-text').textContent + '|' + document.querySelector('#ask-no').textContent"));
  tap(yes);
  await until('Connect', visible('server'), 40);
  await sleep(500);
  picture('en-forgotten');
  const seen = await look();
  all([same('the question', asked, `${OWN.signOut}|Cancel`), same('its answer', yes.text, 'Sign out'),
    same('the app', seen.shell.title, 'Connect to your filex'), same('lang', seen.lang, 'en'), same('the direction', seen.dir, 'ltr')]);
}, 'RTL');

/** Out of the file view, to the accounts and Connect. */
async function toAccounts() {
  tap(await until('the menu', visible('menu-button'), 10));
  tap(await until('the accounts', visible('switch-account'), 10));
  tap(await until('the question', visible('ask-yes'), 10));
  await until('Connect', visible('server'), 30);
  await sleep(500);
}
await step('TWO', async () => {
  await fresh('en-US', who.arabic);
  await toAccounts();
  await signIn(who.german);
  const second = await look();
  // The second account goes: its words with it, the first one keeps its own.
  tap(await until('the menu', visible('menu-button'), 10));
  tap(await until('sign out', visible('workspace-signout'), 10));
  tap(await until('the question', visible('ask-yes'), 10));
  await until('Connect', visible('server'), 40);
  await sleep(500);
  const between = await look();
  picture('two-between');
  const row = screen().find((n) => n.pkg === APP && n.text.includes(who.arabic.email));
  if (!row) throw new Error('the first account is not listed');
  tap(row);
  await files();
  const first = await look();
  picture('two-first');
  all([...shellIn(second, DE), same('lang', second.lang, 'de'), same('after signing out', between.shell.offline, 'Offline files'), same('lang', between.lang, 'en'),
    same('the direction', between.dir, 'ltr'), ...shellIn(first, AR), same('lang', first.lang, 'ar'), same('the direction', first.dir, 'rtl')]);
}, 'PREPARE');

await step('DEFAULT', async () => {
  const set = await api.call('PATCH', '/api/admin/instance-settings', { cookie: admin, body: { 'instance.default_locale': 'de' } });
  if (set.status !== 200) throw new Error(`the server's default language: HTTP ${set.status} ${set.text.slice(0, 200)}`);
  const again = spawnSync('docker', ['restart', args.container], { encoding: 'utf8' });
  if (again.status !== 0) throw new Error(`docker restart: ${again.stderr}`);
  for (const t0 = Date.now(); (await api.call('GET', '/healthz').catch(() => ({}))).status !== 200; await sleep(1000)) {
    if (Date.now() - t0 > 60000) throw new Error('the server did not come back');
  }
  // The system's own list: an app's own language would stand before the system's English.
  sh('cmd', 'locale', 'set-app-locales', APP, '--locales', '');
  await systemLanguage('ja-JP');
  await fresh('', who.nothing);
  picture('de-default');
  const seen = await look();
  console.log(`  phone=${seen.phone} lang=${seen.lang} german=${explorerIn(seen.texts).de.length} english=${explorerIn(seen.texts).en.length}`);
  all([same('the phone', seen.phone, 'ja-JP'), germanView(seen), ...shellIn(seen, DE)]);
}, 'PREPARE');
await systemLanguage('en-US');

await step('REMOVED', async () => {
  const back = await api.call('PATCH', '/api/admin/instance-settings', { cookie: admin, body: { 'instance.default_locale': '' } });
  if (back.status !== 200) throw new Error(`the server's default language: HTTP ${back.status} ${back.text.slice(0, 200)}`);
  await fresh('en-US', who.german);
  const listed = JSON.parse((await api.call('GET', '/api/admin/app-plugins', { cookie: admin })).text).plugins;
  const pack = listed.find((p) => p.name === 'lang-de');
  const gone = await api.call('DELETE', `/api/admin/app-plugins/${pack.id}?confirm=lang-de`, { cookie: admin });
  if (gone.status > 299) throw new Error(`remove the pack: HTTP ${gone.status} ${gone.text.slice(0, 200)}`);
  stop();
  start();
  await files();
  const seen = await look();
  picture('en-removed');
  all([englishView(seen), same('the app', seen.shell.offline, 'Offline files'), same('lang', seen.lang, 'en')]);
}, 'PREPARE');

writeFileSync(join(args.out, 'logcat.txt'), [adminPassword, ...people.map((p) => p.password)].reduce(
  (text, secret) => text.replaceAll(secret, '***'), adb('logcat', '-d', '-b', 'main,system,crash', '-t', '20000').out));
console.log(`RESULT=${failures ? 'fail' : 'pass'}`);
process.exit(failures ? 1 : 0);
