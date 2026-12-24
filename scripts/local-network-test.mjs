#!/usr/bin/env node
// Android 17's local network permission on an emulator (API 37): an app that
// targets it reaches a server at home only once the person allows it. The
// release build is driven on the screen against a throwaway filex server:
//
//   PLATFORM  the app's page gets no answer from the server before the
//             permission is there: Android itself drops the connection
//   INTERNET  an address on the internet is never followed by the question
//   ASKED     a name that leads to a private address: the app says why, then
//             Android asks; refused, the app says what to do
//   SETTINGS  and its button opens the app's page in Android's settings
//   ALLOWED   allowed: the sign-in goes on, the files are there, and the same
//             request as in PLATFORM is answered
//   REVOKED   taken away again in the settings: the app says so at its next
//             start, without asking by itself, and offers the settings
//   RESTORED  given back: the files again
//   SAVED     a server saved before the app asked: the question at the next start
//   TURKISH   the question and the refusal in Turkish (pictures)
//   LocalNetworkTest (src/androidTest, on the debug build): the background work
//
//   node scripts/local-network-test.mjs --serial SERIAL --server URL --host-server URL --admin-email EMAIL
//        --admin-password-file FILE --apk APK --debug-apk APK --test-apk APK --out DIR [--adb PATH]
//
// The emulator needs a userdebug image (google_apis): its hosts file is laid
// over for the two example names. Each step prints NAME=pass|fail, the last
// line RESULT=pass|fail; pictures go to DIR.
import { randomBytes } from 'node:crypto';
import { mkdirSync, readFileSync, readdirSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import {
  APP, TEST_BROWSER, byId, device, parseArgs, serverApi, shown, signInWithTestBrowser, sleep,
} from './lib/device.mjs';
import { webview } from './lib/webview.mjs';

const args = parseArgs(process.argv.slice(2));
for (const need of ['serial', 'server', 'host-server', 'admin-email', 'admin-password-file', 'apk', 'debug-apk', 'test-apk', 'out']) {
  if (!args[need]) {
    console.error(`missing --${need}: see the top of scripts/local-network-test.mjs`);
    process.exit(2);
  }
}
const ADB = args.adb || process.env.ADB || 'adb';
const PERMISSION = 'android.permission.ACCESS_LOCAL_NETWORK';
const HOME = 'nas.example.org';
const AWAY = 'files.example.net';
const at = new URL(args.server);
const home = `http://${HOME}:${at.port || 80}`;
const adminPassword = readFileSync(args['admin-password-file'], 'utf8').trim();
const api = serverApi(args['host-server']);
const person = { email: `ln-${randomBytes(4).toString('hex')}@example.org`, password: randomBytes(18).toString('hex') };
args.out = resolve(args.out);
mkdirSync(args.out, { recursive: true });

const dev = device(args.serial, ADB);
const { adb, sh, screen, tap, fill, until, keyboardDown, focus } = dev;
const sdk = Number(sh('getprop', 'ro.build.version.sdk').trim());
if (sdk < 37) {
  console.error(`Android API ${sdk}: the permission exists from 37`);
  process.exit(2);
}

/** The emulator takes the picture itself: `screencap` ends with the same assertion as in settle(). */
function picture(name) {
  const into = join(args.out, 'shot');
  rmSync(into, { recursive: true, force: true });
  mkdirSync(into);
  const said = adb('emu', 'screenrecord', 'screenshot', into);
  const [file] = readdirSync(into);
  if (file) renameSync(join(into, file), join(args.out, `${name}.png`));
  else console.log(`PICTURE=none ${name}: ${(said.out + said.err).trim()}`);
  rmSync(into, { recursive: true, force: true });
}
const visible = (id) => (nodes) => { const n = byId(id)(nodes); return shown(n) && n; };
const start = () => sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
const granted = () => new RegExp(`${PERMISSION}: granted=true`).test(sh('dumpsys', 'package', APP));
/** Android's own permission dialog. */
const dialog = (button) => (nodes) => nodes.find((n) => /permissioncontroller/.test(n.pkg) && n.id === button);
const anyDialog = (nodes) => nodes.find((n) => /permissioncontroller/.test(n.pkg));

let failures = 0;
async function step(name, fn) {
  const t0 = Date.now();
  try {
    const note = await fn();
    console.log(`${name}=pass SECS=${Math.round((Date.now() - t0) / 1000)}${note ? ` ${note}` : ''}`);
    return true;
  } catch (err) {
    failures++;
    console.log(`${name}=fail SECS=${Math.round((Date.now() - t0) / 1000)} reason=${JSON.stringify(String(err?.message ?? err))}`);
    try {
      picture(`fail-${name.toLowerCase()}`);
    } catch { /* the failure is counted already */ }
    return false;
  }
}

/** Installs; a freshly started Android 17 emulator restarts its own services once in a while. */
async function install(apk, ...flags) {
  let r;
  for (let tries = 0; tries < 6; tries++) {
    r = adb('install', ...flags, apk);
    if (r.code === 0 && /Success/.test(r.out)) return;
    if (!/Broken pipe|find service|DeadObject|device offline/i.test(r.out + r.err)) break;
    await sleep(15000);
  }
  throw new Error(`install ${apk}: ${(r.out + r.err).trim()}`);
}

async function inPage(work) {
  const page = await webview(ADB, args.serial, sh('pidof', APP).trim());
  try {
    return await work(page);
  } finally {
    page.close();
  }
}
/** What the page's own request to the server comes to: "answered", or the error's name. */
const request = () => inPage((page) => page.evaluate(
  `fetch('${home}/healthz', { mode: 'no-cors', signal: AbortSignal.timeout(8000) }).then(() => 'answered', (e) => e.name)`,
));

/** Types the address on Connect and presses "Add the account to this phone". */
async function connect(server) {
  fill(await until('the address field', visible('server'), 30), server);
  await sleep(400);
  await keyboardDown();
  tap(await until('Add the account', visible('pair'), 10));
}
const connectError = (seconds) => until('the reason on Connect', (nodes) => {
  if (visible('ask')(nodes) || visible('ask-yes')(nodes)) throw new Error('the app asked');
  if (anyDialog(nodes)) throw new Error('Android asked');
  return visible('server')(nodes) && nodes.some((n) => n.pkg === APP && /Cannot reach the server/.test(n.text));
}, seconds);

async function files() {
  await until('the file list', (nodes) => nodes.some((n) => n.pkg === APP && n.text === 'readme.txt'), 60, async (nodes) => {
    const skip = nodes.find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
    if (skip) tap(skip);
  });
}

/**
 * The Android 17 image ends its own screen or system service (and with it
 * every app) each time something reads the screen's pixels: an assertion in
 * the emulator's graphics driver, "!hasReadColorBufferDma". Two things do by
 * themselves: the colours behind the gesture bar, so the three-button bar is
 * turned on, and the picture of an app that leaves the screen, so those are
 * turned off, which counts from the next start of the system. Waits until it
 * stays up.
 */
async function settle() {
  const bar = 'com.android.internal.systemui.navbar.threebutton';
  const noPictures = 'android:bool/config_disableTaskSnapshots';
  const end = Date.now() + 6 * 60000;
  const set = () => /^true/m.test(sh('cmd', 'overlay', 'lookup', 'android', noPictures))
    && new RegExp(`\\[x\\] ${bar.replaceAll('.', '\\.')}`).test(sh('cmd', 'overlay', 'list'));
  while (!set()) {
    if (Date.now() > end) throw new Error(`the emulator's settings do not hold: ${sh('cmd', 'overlay', 'lookup', 'android', noPictures).trim()}`);
    sh('cmd', 'overlay', 'enable-exclusive', '--category', bar);
    sh(`su 0 cmd overlay fabricate --target android --name fxtest ${noPictures} 0x12 0x1`);
    sh('su 0 cmd overlay enable --user 0 com.android.shell:fxtest');
    await sleep(3000);
  }
  sh("su 0 sh -c 'stop; sleep 2; start'");
  let pid = '';
  let since = Date.now();
  while (Date.now() < end) {
    await sleep(5000);
    const now = `${sh('pidof', 'surfaceflinger').trim()} ${sh('pidof', 'system_server').trim()}`;
    if (now !== pid || !/^package:/.test(sh('pm', 'path', 'android').trim()) || sh('getprop', 'sys.boot_completed').trim() !== '1') {
      pid = now;
      since = Date.now();
    } else if (Date.now() - since > 30000) {
      if (!set()) throw new Error('the emulator lost its settings');
      return;
    }
  }
  throw new Error('the emulator does not stay up');
}

/** WIFI or MOBILE: the network the phone uses now. */
const transport = () => {
  const text = sh('dumpsys', 'connectivity');
  const id = (text.match(/Active default network: (\d+)/) || [])[1];
  return (text.match(new RegExp(`network\\{${id}\\}[^\\n]*?ni\\{(\\w+)`)) || [])[1] ?? `network ${id}`;
};
async function toWifi() {
  sh('svc', 'wifi', 'enable');
  sh('cmd', 'wifi', 'connect-network', 'AndroidWifi', 'open');
  await sleep(5000);
  sh('svc', 'data', 'disable');
  for (const end = Date.now() + 60000; transport() !== 'WIFI';) {
    if (Date.now() > end) throw new Error(`no Wi-Fi: ${transport()}`);
    await sleep(2000);
  }
  await sleep(3000);
}

async function prepare() {
  await settle();
  sh('svc', 'power', 'stayon', 'true');
  sh('settings', 'put', 'secure', 'autofill_service', 'null');
  sh('settings', 'put', 'global', 'private_dns_mode', 'off');
  sh('input', 'keyevent', 'KEYCODE_WAKEUP');
  sh('wm', 'dismiss-keyguard');
  // 203.0.113.0/24 is set aside for documentation: an internet address where nobody answers.
  const hosts = join(args.out, 'hosts');
  writeFileSync(hosts, ['127.0.0.1 localhost', '::1 ip6-localhost', `${at.hostname} ${HOME}`, `203.0.113.7 ${AWAY}`, ''].join('\n'));
  adb('push', hosts, '/data/local/tmp/hosts');
  sh("su 0 sh -c 'chmod 644 /data/local/tmp/hosts && chcon u:object_r:system_file:s0 /data/local/tmp/hosts && nsenter -t 1 -m -- mount -o bind /data/local/tmp/hosts /system/etc/hosts'");
  for (let tries = 0; !sh(`ping -c 1 -W 2 ${HOME} 2>&1`).includes(`(${at.hostname})`); tries++) {
    if (tries > 15) throw new Error(`the emulator does not find ${HOME}`);
    await sleep(2000);
  }
  await api.createUser(await api.login(args['admin-email'], adminPassword), person.email, person.password);
  await install(args.apk);
  await install(args['test-apk'], '-t');
  sh('cmd', 'role', 'add-role-holder', '--user', '0', 'android.app.role.BROWSER', TEST_BROWSER);
  sh('pm', 'disable-user', '--user', '0', 'com.android.chrome');
  sh('cmd', 'locale', 'set-app-locales', APP, '--locales', 'en-US');
  console.log(`API=${sdk} BUILD=${sh('getprop', 'ro.build.fingerprint').trim()} TARGET=${(sh('dumpsys', 'package', APP).match(/targetSdk=(\d+)/) || [])[1]}`);
}

if (await step('PREPARE', prepare)) {
  start();
  await step('PLATFORM', async () => {
    await until('Connect', visible('server'), 60);
    if (granted()) throw new Error('the permission is there from the start');
    // On both kinds of network: the emulator starts on mobile data, with the same private address.
    const answers = [];
    for (const wifi of [false, true]) {
      if (wifi) await toWifi();
      const answer = await request();
      answers.push(`${transport()}: ${answer}`);
      if (answer === 'answered') throw new Error(`the server answered without the permission (${answers.join(', ')})`);
    }
    return `the page's request, ${answers.join(', ')}`;
  });
  await step('INTERNET', async () => {
    await connect(`https://${AWAY}`);
    await connectError(60);
  });
  await step('ASKED', async () => {
    await connect(home);
    await until('why the app needs the local network', (nodes) => visible('ask-yes')(nodes) && nodes.some((n) => n.pkg === APP && n.text.includes(HOME) && /local network/.test(n.text)), 30);
    if (anyDialog(screen())) throw new Error('Android asked before the app said why');
    picture('en-1-why');
    tap(visible('ask-yes')(screen()));
    tap(await until('Android\'s question', dialog('permission_deny_button'), 15, () => undefined));
    await until('what to do now', visible('local-network-settings'), 20);
    picture('en-2-refused');
    if (granted()) throw new Error('granted after a refusal');
  });
  await step('SETTINGS', async () => {
    tap(await until('the settings button', visible('local-network-settings'), 10));
    await until('Android\'s settings', (nodes) => nodes.some((n) => /settings|permissioncontroller/.test(n.pkg) && /filex/.test(n.text)), 20);
    picture('en-3-settings');
    sh('input', 'keyevent', '4');
    await until('the app again', visible('server'), 20);
  });
  await step('ALLOWED', async () => {
    await connect(home);
    tap(await until('why the app needs the local network', visible('ask-yes'), 30));
    const allow = await until('Android\'s question', dialog('permission_allow_button'), 15);
    picture('en-4-android');
    tap(allow);
    await signInWithTestBrowser(dev, { api, email: person.email, password: person.password });
    await files();
    const answer = await request();
    if (answer !== 'answered') throw new Error(`the page's request: ${answer}`);
    return `the page's request: ${answer}`;
  });
  await step('REVOKED', async () => {
    sh('pm', 'revoke', APP, PERMISSION);
    await sleep(2000);
    start();
    await until('why the files are not there', visible('local-network-settings'), 40);
    if (visible('ask-yes')(screen()) || anyDialog(screen())) throw new Error('asked by itself');
    picture('en-5-revoked');
  });
  await step('RESTORED', async () => {
    sh('pm', 'grant', APP, PERMISSION);
    tap(await until('Try again', visible('local-network-retry'), 10));
    await files();
  });
  await step('SAVED', async () => {
    // As after an update from a version that did not ask yet.
    await inPage((page) => page.evaluate("localStorage.removeItem('filex.mobile.localNetworkAsked')"));
    await sleep(1500);
    sh('pm', 'revoke', APP, PERMISSION);
    await sleep(2000);
    start();
    tap(await until('why the app needs the local network', visible('ask-yes'), 40));
    tap(await until('Android\'s question', dialog('permission_allow_button'), 15));
    await files();
  });
  await step('TURKISH', async () => {
    sh('pm', 'clear', APP);
    sh('cmd', 'locale', 'set-app-locales', APP, '--locales', 'tr-TR');
    start();
    await connect(home);
    await until('why the app needs the local network', visible('ask-yes'), 30);
    picture('tr-1-why');
    tap(visible('ask-yes')(screen()));
    tap(await until('Android\'s question', dialog('permission_deny_button'), 15));
    await until('what to do now', visible('local-network-settings'), 20);
    await sleep(800);
    picture('tr-2-refused');
  });
  await step('BACKGROUND', async () => {
    adb('uninstall', APP);
    await install(args['debug-apk']);
    const out = sh('am', 'instrument', '-w', '-r', '-e', 'class', 'sh.brf.filex.device.LocalNetworkTest',
      '-e', 'server', args.server.replace(/\/$/, ''), '-e', 'adminEmail', args['admin-email'], '-e', 'adminPassword', adminPassword,
      `${TEST_BROWSER}/androidx.test.runner.AndroidJUnitRunner`);
    writeFileSync(join(args.out, 'LocalNetworkTest.txt'), out.replaceAll(adminPassword, '***'));
    const ok = out.match(/^OK \((\d+) tests?\)/m);
    const codes = [...out.matchAll(/^INSTRUMENTATION_STATUS_CODE: (-?\d+)/gm)].map((m) => m[1]);
    if (!ok || codes.some((c) => c === '-3' || c === '-4')) {
      throw new Error((out.match(/^INSTRUMENTATION_STATUS: stack=([\s\S]*?)\nINSTRUMENTATION/m) || [])[1]?.slice(0, 1500).replaceAll(adminPassword, '***') ?? 'the tests did not pass');
    }
    return `tests=${ok[1]}`;
  });
}
writeFileSync(join(args.out, 'logcat.txt'), adb('logcat', '-d', '-b', 'main,system,crash', '-t', '20000').out.replaceAll(adminPassword, '***'));
console.log(`FOCUS=${focus()}`);
console.log(`RESULT=${failures ? 'fail' : 'pass'}`);
process.exit(failures ? 1 : 0);
