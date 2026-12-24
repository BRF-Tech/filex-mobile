#!/usr/bin/env node
// The store screenshots: the release build of the app on an emulator, against
// the example servers of server.sh, with the files of sample-files.py. Every
// picture is the emulator's own screen; nothing is drawn over it. The status
// bar is Android's demo mode (a fixed clock, no notification icons).
//
//   node scripts/store/screens.mjs --serial SERIAL --apk APK --test-apk APK --server-dir DIR --samples DIR --out DIR
//        [--lang en|tr] [--format phone|seven|ten] [--adb PATH]
//
//   --server-dir   server.sh's directory: admin-password and ca.pem
//   --samples      sample-files.py's directory
//   --out          receives <locale>/<supply's folder>/<nn>_<screen>.png, the
//                  raw screens; finish.py makes the store's files of them
//
// Only an emulator with a userdebug image (google_apis) will do: the script
// installs the run's CA and sets a screen lock. Each line is
// SCREEN=<lang>/<format>/<name> shot, the last one RESULT=pass or fail.
import { spawnSync } from 'node:child_process';
import { mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import {
  APP, TEST_BROWSER, byId, device, parseArgs, serverApi, shown, signInWithTestBrowser, sleep,
} from '../lib/device.mjs';
import { spot, webview } from '../lib/webview.mjs';

const args = parseArgs(process.argv.slice(2));
for (const need of ['serial', 'apk', 'test-apk', 'server-dir', 'samples', 'out']) {
  if (!args[need]) {
    console.error('usage: node scripts/store/screens.mjs --serial SERIAL --apk APK --test-apk APK --server-dir DIR --samples DIR --out DIR [--lang en|tr] [--format phone|seven|ten] [--adb PATH]');
    process.exit(2);
  }
}
const ADB = args.adb || process.env.ADB || 'adb';
const PIN = '1111';
const password = readFileSync(join(args['server-dir'], 'admin-password'), 'utf8').trim();

/** What the store takes: 9:16 upright, 16:9 on its side, 1080 px at least. The emulator's screen is cut at 1920 px. */
const FORMATS = {
  phone: { dir: 'phoneScreenshots', size: '1080x1920', density: '420' },
  seven: { dir: 'sevenInchScreenshots', size: '1080x1920', density: '280' },
  ten: { dir: 'tenInchScreenshots', size: '1920x1080', density: '240' },
};
const LANGS = {
  en: {
    locale: 'en-US', email: 'alex@example.com', host: 'http://127.0.0.1:5221', server: 'files.example.com', second: 'home.example.com',
    storage: 'Files', photos: 'Photos', trips: 'Trips', pdf: 'Packing list.pdf', picture: 'Sunrise on the ridge.jpg', camera: 'Camera',
  },
  tr: {
    locale: 'tr-TR', email: 'deniz@example.com', host: 'http://127.0.0.1:5222', server: 'dosyalar.example.com', second: 'ev.example.com',
    storage: 'Dosyalar', photos: 'Fotoğraflar', trips: 'Geziler', pdf: 'Çanta listesi.pdf', picture: 'Sırtta gün doğumu.jpg', camera: 'Kamera',
  },
};
const langs = args.lang ? [args.lang] : Object.keys(LANGS);
const formats = args.format ? [args.format] : Object.keys(FORMATS);

const dev = device(args.serial, ADB, { pin: PIN });
const { adb, sh, screen, tap, fill, until, keyboardDown, focus } = dev;
if (sh('getprop', 'ro.kernel.qemu').trim() !== '1' && sh('getprop', 'ro.boot.qemu').trim() !== '1') {
  console.error('not an emulator: nothing was changed');
  process.exit(2);
}
mkdirSync(args.out, { recursive: true });
let where = 'prepare';

function install(apk, ...flags) {
  const r = adb('install', '-r', ...flags, apk);
  if (!/Success/.test(r.out)) throw new Error(`install ${apk}: ${(r.out + r.err).trim()}`);
}

/** The emulator made ready once: awake, the run's CA, the stand-in browser, the two camera pictures. */
async function prepare() {
  sh('svc', 'power', 'stayon', 'true');
  sh('settings', 'put', 'system', 'screen_off_timeout', '1800000');
  sh('settings', 'put', 'global', 'private_dns_mode', 'off');
  sh('settings', 'put', 'secure', 'autofill_service', 'null');
  sh('input', 'keyevent', 'KEYCODE_WAKEUP');
  sh('wm', 'dismiss-keyguard');

  const ca = join(args['server-dir'], 'ca.pem');
  const hash = spawnSync('openssl', ['x509', '-noout', '-subject_hash_old', '-in', ca], { encoding: 'utf8' }).stdout.trim();
  adb('push', ca, '/data/local/tmp/ca.pem');
  const users = '/data/misc/user/0/cacerts-added';
  sh(`su 0 sh -c 'mkdir -p ${users} && cp /data/local/tmp/ca.pem ${users}/${hash}.0 && chown -R system:system ${users} && chmod 755 ${users} && chmod 644 ${users}/${hash}.0 && restorecon -R ${users}'`);
  if (!sh(`su 0 ls ${users}`).includes(hash)) throw new Error('the CA was not installed');
  // The servers' names, in a hosts file laid over the system's where its resolver looks (init's mounts).
  const names = Object.values(LANGS).flatMap((l) => [l.server, l.second]);
  const hosts = join(args.out, 'hosts');
  writeFileSync(hosts, ['127.0.0.1 localhost', '::1 ip6-localhost', ...names.map((n) => `10.0.2.2 ${n}`), ''].join('\n'));
  adb('push', hosts, '/data/local/tmp/hosts');
  sh("su 0 sh -c 'chmod 644 /data/local/tmp/hosts && chcon u:object_r:system_file:s0 /data/local/tmp/hosts && nsenter -t 1 -m -- mount -o bind /data/local/tmp/hosts /system/etc/hosts'");
  for (const name of names) {
    let answer = '';
    for (let tries = 0; tries < 15 && !answer.includes('(10.0.2.2)'); tries += 1) {
      answer = sh(`ping -c 1 -W 2 ${name} 2>&1`);
      if (!answer.includes('(10.0.2.2)')) await sleep(2000);
    }
    if (!answer.includes('(10.0.2.2)')) throw new Error(`the emulator does not find ${name}: ${answer.trim()}; hosts: ${sh('su 0 nsenter -t 1 -m -- cat /system/etc/hosts 2>&1').trim()}`);
  }

  install(args.apk);
  install(args['test-apk'], '-t');
  sh('cmd', 'role', 'add-role-holder', '--user', '0', 'android.app.role.BROWSER', TEST_BROWSER);
  sh('pm', 'disable-user', '--user', '0', 'com.android.chrome');
  sh('settings', 'put', 'global', 'sysui_demo_allowed', '1');

  sh('mkdir', '-p', '/sdcard/DCIM/Camera');
  for (const name of readdirSync(join(args.samples, 'camera'))) {
    adb('push', join(args.samples, 'camera', name), `/sdcard/DCIM/Camera/${name}`);
    sh('am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE', '-d', `file:///sdcard/DCIM/Camera/${name}`);
  }
}

/** The sample files on the server, put there by its own user: folders first, then what is in them. */
async function seed(L, lang) {
  const api = serverApi(L.host);
  const cookie = await api.login(L.email, password);
  const { text } = await api.call('GET', '/api/auth/me', { cookie });
  const me = JSON.parse(text).user;
  const set = await api.call('PATCH', `/api/admin/users/${me.id}`, { cookie, body: { locale: lang, display_name: L.email.split('@')[0].replace(/^./, (c) => c.toUpperCase()) } });
  if (set.status !== 200) throw new Error(`the account's language: HTTP ${set.status} ${set.text.slice(0, 200)}`);
  const folder = async (path, name) => {
    const r = await api.call('POST', `/api/files/manager?action=newfolder&path=${encodeURIComponent(path)}`, { cookie, body: { path, name } });
    if (r.status !== 200) throw new Error(`folder ${name}: HTTP ${r.status} ${r.text.slice(0, 200)}`);
  };
  const upload = async (path, file, name) => {
    const form = new FormData();
    form.append('path', path);
    form.append('file[]', new Blob([readFileSync(file)]), name);
    const r = await fetch(`${L.host}/api/files/manager?action=upload&path=${encodeURIComponent(path)}`, { method: 'POST', headers: { Cookie: cookie }, body: form });
    if (!r.ok) throw new Error(`${name}: HTTP ${r.status} ${(await r.text()).slice(0, 200)}`);
  };
  const root = join(args.samples, lang);
  const walk = async (dir, path) => {
    for (const name of readdirSync(dir).sort()) {
      const at = join(dir, name);
      if (statSync(at).isDirectory()) {
        await folder(path, name);
        await walk(at, `${path}${path.endsWith('://') ? '' : '/'}${name}`);
      } else {
        await upload(path, at, name);
      }
    }
  };
  await walk(root, `${L.storage}://`);
  await folder(`${L.storage}://`, L.camera);
  return api;
}

const demo = (...extra) => sh('am', 'broadcast', '-a', 'com.android.systemui.demo', ...extra.flatMap((v, i) => [i % 2 ? undefined : '-e', v]).filter((v) => v !== undefined));
function cleanStatusBar() {
  // Entered anew each time: every "wifi show" adds another icon.
  demo('command', 'exit');
  demo('command', 'enter');
  demo('command', 'clock', 'hhmm', '0930');
  demo('command', 'battery', 'level', '100', 'plugged', 'false');
  demo('command', 'network', 'wifi', 'show', 'level', '4', 'fully', 'true');
  demo('command', 'network', 'mobile', 'hide');
  demo('command', 'network', 'airplane', 'hide');
  demo('command', 'notifications', 'visible', 'false');
}

async function inPage(work) {
  const page = await webview(ADB, args.serial, sh('pidof', APP).trim());
  try {
    return await work(page);
  } finally {
    page.close();
  }
}
/** Until `expression` holds in the page. */
async function holds(page, what, expression, seconds = 30) {
  for (const t0 = Date.now(); !(await page.evaluate(expression).catch(() => false)); await sleep(400)) {
    if (Date.now() - t0 > seconds * 1000) throw new Error(`timed out waiting for ${what}`);
  }
}

async function shoot(out, lang, format, name) {
  cleanStatusBar();
  // Every picture on screen is loaded, and nothing says it is still loading.
  await inPage((page) => holds(page, 'the pictures', `(() => {
    const seen = (el) => { const r = el.getBoundingClientRect(); return r.width > 0 && r.height > 0 && r.top < innerHeight && r.bottom > 0; };
    return [...document.images].filter(seen).every((i) => i.complete && i.naturalWidth > 0)
      && ![...document.querySelectorAll('[class*="skeleton"], [class*="spinner"], [aria-busy="true"]')].some(seen);
  })()`, 40));
  await sleep(2500);
  if (!focus().startsWith(`${APP}/`)) throw new Error(`not shot: ${focus() || 'another window'} is in front`);
  writeFileSync(join(out, `${name}.png`), dev.screenshot());
  console.log(`SCREEN=${lang}/${format}/${name} shot`);
}

const connectShown = (nodes) => { const n = byId('server')(nodes); return shown(n) && n; };
const askYes = (nodes) => { const n = byId('ask-yes')(nodes); return shown(n) && n; };
const lockPrompt = (nodes) => nodes.some((n) => n.pkg !== APP && n.pkg !== TEST_BROWSER && /systemui/.test(n.pkg));
async function enterPin() {
  await sleep(800);
  dev.type(PIN);
  sh('input', 'keyevent', '66');
  await sleep(1500);
}
async function menu(item) {
  tap(await until('the menu button', byId('menu-button'), 40));
  tap(await until('the menu', (all) => { const n = byId(item)(all); return shown(n) && n; }, 10));
}
async function toConnect() {
  await menu('switch-account');
  tap(await until('the question', askYes, 10));
  await until('Connect', connectShown, 20);
}

async function signIn(L, api, server, { lock = false } = {}) {
  fill(await until('the address field', connectShown, 40), server);
  await sleep(400);
  await keyboardDown();
  await inPage((page) => page.evaluate(`(() => { const b = document.getElementById('biometric'); if (b.checked !== ${lock}) b.click(); })()`));
  tap(await inPage((page) => spot(dev, page, '#pair')));
  await signInWithTestBrowser(dev, { api, email: L.email, password, unlock: lock ? enterPin : undefined });
  await inPage(async (page) => {
    await holds(page, 'the file list', `Boolean(document.querySelector('[data-fe-path="${L.storage}://${L.photos}"]'))`, 60);
    // The first-run tour comes a moment after the list.
    for (const end = Date.now() + 8000; Date.now() < end; await sleep(500)) {
      await page.evaluate("[...document.querySelectorAll('button')].find((b) => /^(Skip tour|Turu atla)$/.test(b.textContent.trim()))?.click()");
    }
  });
}

/** A tap on a row or a card of the file view. */
async function open(page, path) {
  await page.evaluate(`document.querySelector('[data-fe-path="${path}"]').scrollIntoView({ block: 'center' })`);
  await sleep(500);
  const row = await spot(dev, page, `[data-fe-path="${path}"]`);
  tap({ ...row, y: row.y - (row.h >> 2) });
}
const toRoot = (L) => inPage(async (page) => {
  await page.evaluate("(async () => { const fx = document.querySelector('filex-explorer'); while (fx.canGoUp?.()) await fx.goUp(); })()");
  await holds(page, 'the first folder', `Boolean(document.querySelector('[data-fe-path="${L.storage}://${L.photos}"]'))`);
});
/** Selects one item of the list and taps `words` in the app's own bar under it. */
async function selectAnd(L, name, words) {
  await inPage(async (page) => {
    const path = `${L.storage}://${name}`;
    await spot(dev, page, `[data-fe-path="${path}"]`);
    await page.evaluate(`document.querySelector('[data-fe-path="${path}"] input[type="checkbox"], [data-fe-path="${path}"] [role="checkbox"]').click()`);
    await holds(page, words, `[...document.querySelectorAll('#file-actions button')].some((b) => ${words}.test(b.textContent.trim()))`, 15);
    await page.evaluate(`[...document.querySelectorAll('#file-actions button')].find((b) => ${words}.test(b.textContent.trim())).click()`);
    await sleep(2500);
    await page.evaluate(`document.querySelector('[data-fe-path="${path}"] input[type="checkbox"], [data-fe-path="${path}"] [role="checkbox"]').click()`);
  });
}

async function set(lang, format, api) {
  const L = LANGS[lang];
  const F = FORMATS[format];
  const phone = format === 'phone';
  const out = join(args.out, L.locale, F.dir);
  mkdirSync(out, { recursive: true });
  const shot = (name) => { where = `${lang}-${format}-${name}`; return shoot(out, lang, format, name); };

  where = `${lang}-${format}-start`;
  sh('am', 'force-stop', APP);
  sh('wm', 'size', F.size);
  sh('wm', 'density', F.density);
  sh('cmd', 'uimode', 'night', 'no');
  await sleep(4000);
  sh('pm', 'clear', APP);
  for (const p of ['POST_NOTIFICATIONS', 'READ_MEDIA_IMAGES', 'READ_MEDIA_VISUAL_USER_SELECTED', 'ACCESS_MEDIA_LOCATION']) sh('pm', 'grant', APP, `android.permission.${p}`);
  sh('cmd', 'locale', 'set-app-locales', APP, '--locales', L.locale);
  sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
  if (phone) {
    await signIn(L, api, L.second);
    await toConnect();
  }
  await signIn(L, api, L.server);
  await shot('01_files');

  await inPage(async (page) => {
    await open(page, `${L.storage}://${L.photos}`);
    await holds(page, 'the pictures\' folder', `Boolean(document.querySelector('[data-fe-path="${L.storage}://${L.photos}/${L.picture}"]'))`);
    await page.evaluate("document.querySelector('[data-testid=\"view-" + (format === 'seven' ? 'grid' : 'gallery') + "\"]').click()");
  });
  await sleep(1500);
  await shot('02_photos');
  await inPage(async (page) => {
    await open(page, `${L.storage}://${L.photos}/${L.picture}`);
    await holds(page, 'the preview', "Boolean([...document.querySelectorAll('.fe-preview img')].some((i) => i.complete && i.naturalWidth > 800))", 40);
  });
  await shot('03_preview');
  await inPage((page) => page.evaluate("document.querySelector('filex-explorer').closeTopLayer(), document.querySelector('[data-testid=\"view-list\"]').click()"));
  await sleep(1000);
  await toRoot(L);

  where = `${lang}-${format}-offline`;
  await selectAnd(L, L.trips, '/^(Keep on phone|Telefonda tut)$/');
  await selectAnd(L, L.pdf, '/^(Save offline|Çevrimdışı kaydet)$/');
  await menu('menu-offline');
  await inPage((page) => holds(page, 'the kept folder, synced', "/Last synced|Son eşitleme/.test(document.getElementById('offline-list').textContent) && document.querySelectorAll('#offline-list .pin').length >= 2", 120));
  await sleep(4000);
  await shot('04_offline');
  await inPage((page) => page.evaluate("document.getElementById('offline-close').click()"));

  if (phone) {
    where = `${lang}-${format}-share`;
    const id = (sh('content', 'query', '--uri', 'content://media/external/images/media', '--projection', '_id', '--where', `"_display_name='IMG_0001.jpg'"`).match(/_id=(\d+)/) || [])[1];
    if (!id) throw new Error('the media store does not list the camera picture');
    const uri = `content://media/external/images/media/${id}`;
    sh('am', 'start', '-a', 'android.intent.action.SEND', '-d', uri, '-t', 'image/jpeg', '--eu', 'android.intent.extra.STREAM', uri, '--grant-read-uri-permission', '-n', `${APP}/.MainActivity`);
    await until('the share bar', (nodes) => shown(byId('share-upload')(nodes)), 30);
    await inPage((page) => page.evaluate(`(() => { for (let el = document.querySelector('[data-fe-path="${L.storage}://${L.photos}"]'); el; el = el.parentElement) el.scrollTop = 0; })()`));
    await shot('05_share');
    await inPage((page) => page.evaluate("document.getElementById('share-dismiss').click()"));
  }

  where = `${lang}-${format}-backup`;
  await inPage(async (page) => {
    await open(page, `${L.storage}://${L.camera}`);
    await holds(page, 'the backup\'s folder', "document.querySelector('filex-explorer').canGoUp()");
  });
  await sleep(1500);
  await menu('menu-settings');
  await inPage(async (page) => {
    await spot(dev, page, '#set-backup-on');
    await page.evaluate("document.getElementById('set-folder-here').click()");
    await holds(page, 'the chosen folder', `document.getElementById('set-folder').textContent === '${L.storage}://${L.camera}' && document.getElementById('settings-error').textContent === '' && !document.getElementById('set-backup-on').disabled`);
    await page.evaluate("document.getElementById('set-backup-on').click()");
    await holds(page, 'the backup', "/Everything is backed up|Her şey yedekl|yedeklendi/.test(document.getElementById('set-backup-state').textContent)", 120);
    await page.evaluate("document.getElementById('settings-body').scrollTop = 0; document.activeElement?.blur()");
  });
  await shot('08_camera_backup');
  await inPage((page) => page.evaluate("document.getElementById('settings-close').click()"));

  if (phone) {
    where = `${lang}-${format}-accounts`;
    await toConnect();
    await keyboardDown();
    await shot('07_accounts');

    where = `${lang}-${format}-lock`;
    sh('locksettings', 'set-pin', PIN);
    sh('pm', 'clear', APP);
    sh('cmd', 'locale', 'set-app-locales', APP, '--locales', L.locale);
    sh('cmd', 'uimode', 'night', 'yes');
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    await signIn(L, api, L.server, { lock: true });
    sh('am', 'force-stop', APP);
    sh('am', 'start', '-n', `${APP}/.MainActivity`);
    await until('the lock prompt', (nodes) => lockPrompt(nodes) || shown(byId('unlock')(nodes)), 30);
    sh('input', 'keyevent', '4');
    await until('the lock screen', (nodes) => shown(byId('unlock')(nodes)), 20, async (nodes) => {
      if (lockPrompt(nodes)) sh('input', 'keyevent', '4');
    });
    await shot('06_lock');
    sh('locksettings', 'clear', '--old', PIN);
    sh('cmd', 'uimode', 'night', 'no');
  }
}

let ok = true;
try {
  await prepare();
  for (const lang of langs) {
    where = `${lang}-seed`;
    const api = await seed(LANGS[lang], lang);
    for (const format of formats) {
      try {
        await set(lang, format, api);
      } catch (err) {
        ok = false;
        console.log(`SCREEN=${where} fail reason=${JSON.stringify(String(err?.message ?? err))}`);
        writeFileSync(join(args.out, `fail-${where}.png`), dev.screenshot());
        writeFileSync(join(args.out, `fail-${where}.txt`), `${focus()}\n${screen().map((n) => `${n.pkg} ${n.cls} id=${n.id} text=${JSON.stringify(n.text)} ${n.x},${n.y} ${n.w}x${n.h}`).join('\n')}\n`);
        sh('locksettings', 'clear', '--old', PIN);
      }
    }
  }
} catch (err) {
  ok = false;
  console.log(`SCREEN=${where} fail reason=${JSON.stringify(String(err?.message ?? err))}`);
  writeFileSync(join(args.out, `fail-${where}.png`), dev.screenshot());
} finally {
  demo('command', 'exit');
  sh('wm', 'size', 'reset');
  sh('wm', 'density', 'reset');
}
console.log(ok ? 'RESULT=pass' : 'RESULT=fail');
process.exit(ok ? 0 : 1);
