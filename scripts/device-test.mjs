#!/usr/bin/env node
// The device tests: what a person would otherwise check by hand on a phone,
// measured on an emulator against a throwaway filex server, with nobody at the
// screen. .github/workflows/android.yml runs it on every push and pull
// request; a signed release is refused without a green run
// (scripts/release-gate.mjs).
//
//   node scripts/device-test.mjs --serial SERIAL --server URL --host-server URL
//        --admin-email EMAIL --admin-password-file FILE --out DIR
//        [--old-apk APK] [--apk APK] [--debug-apk APK] [--test-apk APK]
//        [--pin PIN] [--big-mb N] [--only STEPS] [--adb PATH]
//
//   --server URL       the server as the emulator reaches it (http://10.0.2.2:5212)
//   --host-server URL  the same server from this computer (http://127.0.0.1:5212)
//   --admin-email, --admin-password-file
//                      its administrator; every test makes users of its own.
//                      The password is never printed.
//   --old-apk APK      the previous release, built from its tag and signed with
//                      the same key as --apk
//   --apk APK          this commit's release APK
//   --debug-apk, --test-apk
//                      this commit's debug APK and its device tests
//                      (assembleDebug, assembleDebugAndroidTest)
//   --pin PIN          the emulator's screen lock, which the app's lock needs
//                      (default 1111; set at the start, removed at the end)
//   --big-mb N         the size of KILLED's file (default 1024)
//   --only STEPS       comma-separated step and test class names (default: all).
//                      The steps from signin to push need upgrade before them.
//
// The steps (README.md, "Checks, device tests and the release gate", lists
// what each one measures):
//   PREPARE        screen kept on, the PIN, the stand-in browser as the
//                  default browser (the test APK's TestBrowserActivity) and
//                  the only one: the others are turned off until the end
//   UPGRADE        the previous release with two accounts, one behind the
//                  app's lock; this release installed over it: both accounts
//                  are still there, the locked one still asks for the PIN, the
//                  other opens without it
//   SIGNIN         this release's own sign-in, a third account
//   SIGNIN_KILLED  a fourth; the app's process is killed while the browser is
//                  in front, and the code that comes back still ends the sign-in
//   LOCK_SCREEN    Android's own lock screen brought up in the middle of a step:
//                  the wait enters the PIN and goes on (this script's own check)
//   KEEP           "Keep on phone" on a folder asks for notifications, and the
//                  folder is listed in Offline files with its last sync
//   LIST, SHARE    the file list, and a file shared from another app uploaded
//   KILLED         1 GB shared to the app; in the middle of its upload the app
//                  goes to the background and its process is killed: the
//                  upload goes on by itself, in a new process, to the last byte
//   DOWNLOAD       that file again, with the explorer's Download and Android's
//                  save dialog: the same bytes on the phone
//   PDF            a PDF opened from the list is drawn by the explorer, with
//                  nothing asked of any address but the server's; "Open in…"
//                  hands the same bytes to another app
//   PREVIEWS       a 3D model packed with Draco and a Lottie animation opened
//                  from the list: again no address but the server's
//   UPLOAD         the explorer's own Upload button opens the phone's picker
//                  through the app, for the folder on the screen, so that the
//                  upload goes on without the page; closed without a choice,
//                  the next Upload asks again
//   PUSH           notifications turned on in the settings of the release build,
//                  the app's process killed, a message encrypted for the phone
//                  sent through the stand-in UnifiedPush app: the notification
//                  shows and a tap opens the file; turned off, the server is
//                  told. The server is the test one behind lib/push-server.mjs
//                  on port 5213 (--push-port)
//   QR             "Scan a code": the camera is asked for, refused, and the app
//                  says what to do; allowed, a code held before a stand-in
//                  camera connects an account once the browser allows it, with
//                  one number on both sides; the same code again, an expired
//                  one, one of an older server and the person's no are each
//                  said; a code from the phone's own camera app is asked about
//                  first. The server is the test one behind
//                  lib/device-qr-server.mjs on port 5214 (--qr-port)
//   NO_BACKUP      with --without-backup-apk: the build without the camera
//                  backup, over the full one: its settings do not have it
//   then the instrumented test classes (src/androidTest), each in a process
//   of its own: DocumentsProviderTest, ServerFilesTest,
//   SaveHandOverTest, TwoWaySyncTest,
//   NotificationsTest, DeleteGuardTest, FolderKeyTest, BackupTest, UploadTest, KeyRaceTest, PushTest,
//   LockTest and LockAfterRestartTest
//
// A step whose earlier step failed is not run, and is a failure that says so.
//
// Each step prints NAME=pass|fail SECS=<s>, each class CLASS=<name> tests=
// passed= failures= skipped=, then DEVICE_TESTS= PASSED= FAILURES= SKIPPED=,
// UI_STEPS= UI_FAILURES= and last RESULT=pass|fail; the exit code is non-zero
// on a failure. A skipped test is a failure: every test needs the server. On a
// failure the screen and its UI tree are saved in DIR, the device's log at the
// end.
import { spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { makePdf } from './ci/make-pdf.mjs';
import { makeDracoModel, makeLottie } from './ci/make-previews.mjs';
import {
  APP, TEST_BROWSER, byId, device, parseArgs, serverApi, shareToApp, shown, signInWithTestBrowser, sleep, testBrowserPage,
} from './lib/device.mjs';
import { spot, webview } from './lib/webview.mjs';
import { deviceQrServer } from './lib/device-qr-server.mjs';
import { pushServer, sealPush } from './lib/push-server.mjs';
import qrcode from 'qrcode-generator';

const CLASSES = [
  'DocumentsProviderTest', 'ServerFilesTest', 'SaveHandOverTest', 'TwoWaySyncTest', 'NotificationsTest', 'DeleteGuardTest', 'FolderKeyTest', 'BackupTest', 'UploadTest', 'KeyRaceTest', 'PushTest',
  'LockTest', 'LockAfterRestartTest',
];
/** Words the build without the camera backup shows nowhere. */
const BACKUP_WORDS = /back(?:s|ed|ing)? ?up|camera|yede[kğ]|kamera/i;
const RUNNER = `${TEST_BROWSER}/androidx.test.runner.AndroidJUnitRunner`;

const args = parseArgs(process.argv.slice(2));
for (const need of ['serial', 'server', 'host-server', 'admin-email', 'admin-password-file', 'out']) {
  if (!args[need]) {
    console.error('usage: node scripts/device-test.mjs --serial SERIAL --server URL --host-server URL --admin-email EMAIL --admin-password-file FILE --out DIR [--old-apk APK] [--apk APK] [--debug-apk APK] [--test-apk APK] [--pin PIN] [--big-mb N] [--only STEPS] [--adb PATH]');
    process.exit(2);
  }
}
const adminPassword = readFileSync(args['admin-password-file'], 'utf8').trim();
const pin = args.pin ?? '1111';
const only = args.only ? new Set(args.only.split(',').map((s) => s.trim().toLowerCase())) : null;
const wants = (name) => !only || only.has(name.toLowerCase());
mkdirSync(args.out, { recursive: true });

const ADB = args.adb || process.env.ADB || 'adb';
const dev = device(args.serial, ADB, { pin });
const { adb, sh, screen, tap, longPress, fill, until, keyboardDown, focus, lockScreen, unlockScreen, lower, upper } = dev;
const api = serverApi(args['host-server']);
const address = args.server.replace(/\/$/, '');
const secs = (t0) => Math.round((Date.now() - t0) / 1000);
const fresh = () => randomBytes(4).toString('hex');
const person = (tag) => ({ email: `dt-${tag}-${fresh()}@example.org`, password: randomBytes(18).toString('hex') });

let uiSteps = 0;
let uiFailures = 0;
let browserRetries = 0;
const disabledBrowsers = [];
const CHROME = 'com.android.chrome';
const CUSTOM_TABS_SERVICE = 'android.support.customtabs.action.CustomTabsService';
const totals = { tests: 0, passed: 0, failures: 0, skipped: 0, broken: 0 };

/** The screen and its UI tree, for a step that failed. */
function evidence(name) {
  try {
    writeFileSync(join(args.out, `${name}.png`), dev.screenshot());
    sh('uiautomator', 'dump', '/sdcard/fx-dt-ui.xml');
    writeFileSync(join(args.out, `${name}.xml`), adb('exec-out', 'cat', '/sdcard/fx-dt-ui.xml').raw);
  } catch {
    // Evidence is best effort; the failure is already counted.
  }
}

/** The steps that did not pass, each with the step that failed first. */
const failed = new Map();

/**
 * One step. `needs`: the steps it builds on; when one of them failed it cannot
 * run, and says so (as a failure) instead of timing out on a screen that was
 * never reached.
 */
async function step(name, fn, { always = false, needs = [] } = {}) {
  if (!always && !wants(name)) return true;
  uiSteps++;
  const t0 = Date.now();
  const blocker = needs.find((n) => failed.has(n));
  if (blocker) {
    const root = failed.get(blocker);
    failed.set(name, root);
    uiFailures++;
    console.log(`${name}=fail SECS=0 reason="${root} failed, not run"`);
    return false;
  }
  try {
    if (name !== 'PREPARE') await unlockScreen();
    const note = await fn();
    console.log(`${name}=pass SECS=${secs(t0)}${note ? ` ${note}` : ''}`);
    return true;
  } catch (err) {
    failed.set(name, name);
    uiFailures++;
    console.log(`${name}=fail SECS=${secs(t0)} reason=${JSON.stringify(String(err?.message ?? err))}`);
    evidence(name.toLowerCase());
    // Whatever it left open (a sheet, the browser, the shade) is not the next step's to find.
    if (name !== 'PREPARE' && versionName()) {
      sh('cmd', 'statusbar', 'collapse');
      sh('am', 'force-stop', APP);
      sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
      await until('the app again', byId('menu-button'), 40).catch(() => undefined);
    }
    return false;
  }
}

/**
 * Android's lock screen, brought up as the power button does it. Seconds after
 * a boot the lock screen's own process can still be starting and miss that the
 * phone went to sleep; nothing locks then until the button is pressed again.
 */
async function raiseLockScreen() {
  for (const t0 = Date.now(); !lockScreen();) {
    if (Date.now() - t0 > 30_000) throw new Error('the lock screen did not come up');
    sh('input', 'keyevent', 'KEYCODE_WAKEUP');
    sh('input', 'keyevent', 'KEYCODE_SLEEP');
    for (const pressed = Date.now(); !lockScreen() && Date.now() - pressed < 6000;) await sleep(500);
  }
  sh('input', 'keyevent', 'KEYCODE_WAKEUP');
  await sleep(1000);
  if (!lockScreen()) throw new Error('the lock screen did not stay up');
}

function install(apk, ...flags) {
  const r = adb('install', ...flags, apk);
  if (r.code !== 0 || !/Success/.test(r.out)) throw new Error(`install ${apk}: ${(r.out + r.err).trim()}`);
}
const versionName = () => (sh('dumpsys', 'package', APP).match(/versionName=(\S+)/) || [])[1];

// --- the app's screens, as the person sees them ------------------------------

const appNode = (match) => (nodes) => nodes.find((n) => n.pkg === APP && match(n));
const connectShown = (nodes) => { const n = byId('server')(nodes); return shown(n) && n; };
const askYes = (nodes) => { const n = byId('ask-yes')(nodes); return shown(n) && n; };
const appbarEmail = (nodes) => byId('appbar-email')(nodes)?.text ?? '';
/** The device's own lock prompt (systemui), over the app. */
const lockPrompt = (nodes) => nodes.some((n) => n.pkg !== APP && n.pkg !== TEST_BROWSER && /systemui/.test(n.pkg));

async function enterPin() {
  await sleep(800);
  dev.type(pin);
  sh('input', 'keyevent', '66');
  await sleep(1500);
}

async function toConnect() {
  await until('Connect', connectShown, 30, lower);
  await keyboardDown();
}

/** `wait`: 40 for an app that was just started; its first screen read alone can take over 8 s. */
async function menu(itemId, wait = 10) {
  tap(await until('the menu button', byId('menu-button'), wait));
  tap(await until('the menu', (all) => { const n = byId(itemId)(all); return shown(n) && n; }, 10));
}

/** A text selection left by a long press: its bar covers the app's own. */
async function clearSelection() {
  const nodes = screen();
  if (!nodes.some((n) => n.pkg === APP && /^(Kopyala|Copy|Tümünü seç|Select all)$/.test(n.text))) return;
  const quiet = nodes.find((n) => n.pkg === APP && ((n.text === 'filex' && n.cls === 'TextView') || n.id === 'appbar-email'));
  if (quiet) {
    tap(quiet);
    await sleep(600);
  }
}

/** The file view of `email`, the explorer's first-run tour skipped. */
async function fileView(email, { noPrompt = false } = {}) {
  const skipTour = (nodes) => {
    const skip = nodes.find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
    if (skip) tap(skip);
  };
  await until(`the file view of ${email}`, (nodes) => appbarEmail(nodes) === email
    && nodes.some((n) => n.pkg === APP && n.text === 'readme.txt'), 60, async (nodes) => {
    if (noPrompt && lockPrompt(nodes)) throw new Error(`${email} asked for the device's lock`);
    skipTour(nodes);
  });
  // The tour comes a moment after the list, over everything.
  const end = Date.now() + 6000;
  while (Date.now() < end) {
    skipTour(screen());
    await sleep(700);
  }
  await clearSelection();
}

async function signIn(who, withLock, { atBrowser, server = address } = {}) {
  await toConnect();
  fill(await until('the address field', connectShown, 10), server);
  await sleep(400);
  await keyboardDown();
  const box = byId('biometric')(screen());
  if (withLock) {
    if (!shown(box)) throw new Error('the app does not offer its lock (is the screen lock set?)');
    if (!box.checked) tap(box);
  } else if (shown(box) && box.checked) {
    tap(box);
  }
  tap(await until('Add the account', (nodes) => { const n = byId('pair')(nodes); return shown(n) && n; }, 20, lower));
  let page = null;
  for (let attempt = 1; !page; attempt++) {
    page = await testBrowserPage(dev, 15).catch(() => null);
    if (page) break;
    // A release before the native hand-off (FilexNativePlugin.openAuth) opened
    // the page through @capacitor/browser, whose own activity can come up
    // before its listener is set and then opens nothing. The app keeps the
    // attempt: started again, it offers "Open the browser again".
    const stuck = focus().includes('BrowserControllerActivity');
    if (!stuck || attempt >= 4) throw new Error(`the app opened no browser${stuck ? ` in ${attempt} tries` : ` (${focus() || 'no window'} in front)`}`);
    browserRetries++;
    sh('input', 'keyevent', '4');
    sh('am', 'force-stop', APP);
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    tap(await until('Open the browser again', (nodes) => { const n = byId('open-again')(nodes); return shown(n) && n; }, 30));
  }
  await atBrowser?.();
  await signInWithTestBrowser(dev, { api, page, email: who.email, password: who.password, unlock: withLock ? enterPin : undefined });
  await fileView(who.email);
}

/** The app's process. */
const pid = () => sh('pidof', APP).trim();

/** `work` with the app's web page at hand (webview.mjs). */
async function inPage(work) {
  const page = await webview(ADB, args.serial, pid());
  try {
    return await work(page);
  } finally {
    page.close();
  }
}

/** The page loaded again with its requests counted from here, and `name` in the new list (not the old one still on the screen). */
async function reloaded(page, name) {
  page.requests.length = 0;
  await page.send('Page.enable');
  await page.evaluate('window.beforeReload = true');
  await page.send('Page.reload');
  for (const t0 = Date.now(); !(await page.evaluate(`!window.beforeReload && Boolean(document.querySelector('[data-fe-path="Files://${name}"]'))`).catch(() => false)); await sleep(500)) {
    if (Date.now() - t0 > 60_000) {
      const view = await page.evaluate("document.querySelector('#shell').hidden ? 'explorer' : document.querySelector('#shell').dataset.view").catch((err) => String(err));
      throw new Error(`${name} is not in the list after the reload (on the screen: ${view})`);
    }
  }
  await sleep(3000);
}

/** A tap on a file of the list: on its name, left of the row's middle and above it. */
async function openRow(page, name) {
  const row = await spot(dev, page, `[data-fe-path="Files://${name}"]`);
  tap({ ...row, x: row.x - (row.w >> 2), y: row.y - (row.h >> 2) });
}

/** Fails when the page or a worker of it asked any address but the app's own and the server's. */
function onlyTheServer(page) {
  const own = new Set([new URL(address).origin, 'https://localhost']);
  const others = [...new Set(page.requests.filter((u) => /^(https?|wss?):/.test(u)).map((u) => new URL(u).origin).filter((o) => !own.has(o)))];
  if (others.length) throw new Error(`requests went to ${others.join(', ')}`);
  if (!page.requests.some((u) => u.startsWith(new URL(address).origin))) throw new Error('no request was seen at all');
}

/** Connect's saved account of `email` (not its sign-out button). */
const savedAccount = (email) => appNode((n) => n.cls === 'Button' && n.text.includes(email)
  && !/Sign out|Çıkış/.test(`${n.text} ${n.desc}`));

// --- the run -------------------------------------------------------------------

console.log(`== device ${args.serial}: ${sh('getprop', 'ro.product.model').trim()}, Android ${sh('getprop', 'ro.build.version.release').trim()} (API ${sh('getprop', 'ro.build.version.sdk').trim()})`);
adb('logcat', '-c');
const plain = person('plain');
const locked = person('locked');

await step('PREPARE', async () => {
  sh('svc', 'power', 'stayon', 'true');
  sh('settings', 'put', 'system', 'screen_off_timeout', '1800000');
  sh('input', 'keyevent', 'KEYCODE_WAKEUP');
  sh('wm', 'dismiss-keyguard');
  sh('locksettings', 'clear', '--old', pin);
  const set = sh('locksettings', 'set-pin', pin);
  if (!/set/i.test(set)) throw new Error(`the screen lock: ${set.trim()}`);
  // Until the PIN has been entered once, the lock screen of a boot can still
  // come up over anything: it is brought up here and answered, and has to stay
  // away before the first step starts.
  await raiseLockScreen();
  for (let away = 0, t0 = Date.now(); away < 5; await sleep(1000)) {
    if (Date.now() - t0 > 90_000) throw new Error('the lock screen does not stay away');
    if (lockScreen()) {
      await unlockScreen();
      away = 0;
    } else {
      away++;
    }
  }
  if (args['test-apk']) install(args['test-apk'], '-r', '-t');
  // The stand-in browser takes the sign-in page: the default browser.
  const view = ['-a', 'android.intent.action.VIEW', '-c', 'android.intent.category.BROWSABLE', '-d', `${address}/admin/login`];
  const resolve = () => sh('cmd', 'package', 'resolve-activity', '--brief', ...view).trim().split(/\r?\n/).pop();
  sh('cmd', 'role', 'add-role-holder', '--user', '0', 'android.app.role.BROWSER', TEST_BROWSER);
  // The other browsers are turned off for the run as well (never the WebView's
  // provider, which the app itself needs): the default browser is not enough.
  // A release that opens the page through @capacitor/browser binds Chrome's
  // Custom Tabs service, and its session names Chrome's package in the intent.
  const webview = (sh('cmd', 'webviewupdate', 'getCurrentWebViewPackage').match(/\(([\w.]+),/) || [])[1];
  const installed = new Set([...sh('pm', 'list', 'packages').matchAll(/^package:([\w.]+)\s*$/gm)].map((m) => m[1]));
  const browsers = () => {
    const found = new Set();
    for (const out of [
      sh('cmd', 'package', 'query-activities', '--brief', ...view),
      sh('cmd', 'package', 'query-services', '--brief', '-a', CUSTOM_TABS_SERVICE),
    ]) {
      for (const m of out.matchAll(/([A-Za-z][\w.]*)\/[\w.$]+/g)) found.add(m[1]);
    }
    if (/^package:/m.test(sh('pm', 'list', 'packages', '-e', CHROME))) found.add(CHROME);
    return [...found].filter((p) => installed.has(p) && p !== TEST_BROWSER && p !== webview);
  };
  for (const p of browsers()) {
    const said = sh('pm', 'disable-user', '--user', '0', p);
    if (!/disabled/.test(said)) throw new Error(`could not turn ${p} off: ${said.trim()}`);
    disabledBrowsers.push(p);
  }
  const resolved = resolve();
  if (!resolved.startsWith(`${TEST_BROWSER}/`)) throw new Error(`the server's page would open in ${resolved}, not the test browser`);
  const left = browsers();
  if (left.length) throw new Error(`these browsers still take web pages: ${left.join(', ')}`);
  const health = await api.call('GET', '/healthz');
  if (health.status !== 200) throw new Error(`the server answers /healthz with ${health.status}`);
  return `browser=${resolved} turned_off=${disabledBrowsers.join(',') || 'none'}`;
}, { always: true });

if (wants('upgrade')) {
  await step('UPGRADE', async () => {
    if (!args['old-apk'] || !args.apk) throw new Error('needs --old-apk and --apk');
    const admin = await api.login(args['admin-email'], adminPassword);
    await api.createUser(admin, plain.email, plain.password);
    await api.createUser(admin, locked.email, locked.password);

    adb('uninstall', APP);
    install(args['old-apk']);
    const before = versionName();
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    await signIn(plain, false);
    await menu('switch-account');
    tap(await until('the question', askYes, 10));
    await signIn(locked, true);

    // This release over the previous one, as an update from the store does it.
    install(args.apk, '-r');
    const after = versionName();
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    // The account used last opens behind its lock, and only with the PIN.
    await until('the lock', (nodes) => {
      if (shown(byId('menu-button')(nodes))) throw new Error('the locked account opened without its lock after the update');
      return lockPrompt(nodes) || shown(byId('unlock')(nodes));
    }, 40);
    if (!lockPrompt(screen())) {
      tap(byId('unlock')(screen()));
      await until('the lock prompt', lockPrompt, 20);
    }
    await enterPin();
    await fileView(locked.email);

    // The other account is still saved and opens without the lock.
    await menu('switch-account');
    tap(await until('the question', askYes, 10));
    await toConnect();
    const nodes = screen();
    if (!savedAccount(locked.email)(nodes)) throw new Error('the locked account is not listed on Connect after the update');
    tap(await until(`${plain.email} on Connect`, savedAccount(plain.email), 10));
    await fileView(plain.email, { noPrompt: true });
    return `from=${before} to=${after} browser_retries=${browserRetries}`;
  }, { needs: ['PREPARE'] });

  await step('SIGNIN', async () => {
    // This release's own sign-in: a third account, added beside the two.
    const third = person('third');
    await api.createUser(await api.login(args['admin-email'], adminPassword), third.email, third.password);
    const before = browserRetries;
    await menu('switch-account');
    tap(await until('the question', askYes, 10));
    await signIn(third, false);
    if (browserRetries !== before) throw new Error('this release needed the browser opened again');
    return `account=${third.email}`;
  }, { needs: ['UPGRADE'] });

  await step('SIGNIN_KILLED', async () => {
    // Android takes the app's process while the person is in the browser: the
    // code that comes back starts the app again, and it finishes the sign-in.
    const fourth = person('killed');
    await api.createUser(await api.login(args['admin-email'], adminPassword), fourth.email, fourth.password);
    await menu('switch-account');
    tap(await until('the question', askYes, 10));
    await signIn(fourth, false, {
      atBrowser: async () => {
        const old = pid();
        if (!old) throw new Error('the app has no process');
        sh('su', '0', 'kill', '-9', old);
        await sleep(1500);
        if (pid() === old) throw new Error('the process was not killed');
        // With the task gone too, nothing of the app's screen is left to come back to.
        if (!focus().startsWith(TEST_BROWSER)) throw new Error(`${focus() || 'no window'} is in front after the kill`);
      },
    });
    return `account=${fourth.email}`;
  }, { needs: ['UPGRADE'] });

  await step('LOCK_SCREEN', async () => {
    // Android's lock screen in the middle of a step: the wait answers it and goes on.
    await until('the menu button', byId('menu-button'), 10);
    await raiseLockScreen();
    if (screen().some((n) => n.pkg === APP)) throw new Error('the app shows over the lock screen');
    await until('the menu button, behind the lock screen', byId('menu-button'), 10);
    if (lockScreen()) throw new Error('the lock screen is still up');
    return 'raised=1 cleared=1';
  }, { needs: ['UPGRADE'] });

  await step('KEEP', async () => {
    const row = await until('Docs', appNode((n) => n.text === 'Docs' && n.cls === 'TextView'), 10);
    // Its row's check box; a long press would also start a text selection.
    const box = await until('its check box', appNode((n) => n.cls === 'CheckBox' && Math.abs(n.y - row.y) < 60), 8).catch(() => null);
    if (box) tap(box);
    else longPress(row);
    await clearSelection();
    const bar = await until('the file actions', (nodes) => { const n = byId('file-actions')(nodes); return shown(n) && n; }, 10);
    tap(await until('Keep on phone', appNode((n) => /^(Keep on phone|Telefonda tut)$/.test(n.text) && Math.abs(n.y - bar.y) < bar.h), 10));
    // Android asks once, here: the sync's progress and problems are notifications.
    tap(await until('the notification question', (nodes) => nodes.find((n) => /permissioncontroller/.test(n.pkg)
      && n.id === 'permission_allow_button'), 20));
    await sleep(1500);
    const granted = /POST_NOTIFICATIONS: granted=true/.test(sh('dumpsys', 'package', APP));
    if (!granted) throw new Error('notifications are not allowed after "Allow"');
    await menu('menu-offline');
    try {
      // The row is one button to the accessibility tree: "Docs Last synced 08:21 PM".
      const synced = await until('Docs in Offline files, synced', appNode((n) => n.cls === 'Button'
        && /^Docs\s+(Last synced|Son eşitleme)/.test(n.text)), 120);
      return `status=${JSON.stringify(synced.text)}`;
    } finally {
      // Left open, the sheet would take the next steps' taps.
      const close = byId('offline-close')(screen());
      if (shown(close)) tap(close);
      await sleep(800);
    }
  }, { needs: ['UPGRADE'] });

  await step('LIST', async () => {
    const want = ['readme.txt', 'Docs', 'Photos'];
    await until(`the names ${want.join(', ')}`, (nodes) => want.every((w) => nodes.some((n) => n.pkg === APP && n.text === w)), 20);
    return `names=${want.length}`;
  }, { needs: ['UPGRADE'] });

  await step('SHARE', async () => {
    const name = `filex-dt-${Date.now()}.txt`;
    const shared = await shareToApp(dev, name);
    try {
      tap(await until('Upload here', byId('share-upload'), 20));
      await until(`${name} in the folder`, appNode((n) => n.text === name), 30);
    } finally {
      shared.done();
    }
    return `file=${name}`;
  }, { needs: ['UPGRADE'] });

  /** KILLED's file on the server, which DOWNLOAD fetches again. */
  let big = null;
  await step('KILLED', async () => {
    const megabytes = Number(args['big-mb'] ?? 1024);
    const name = `filex-dt-big-${Date.now()}.bin`;
    const cookie = await api.login(args['admin-email'], adminPassword);
    const there = async () => {
      const listed = await api.call('GET', `/api/files/manager?action=index&path=${encodeURIComponent('Files://')}`, { cookie });
      return JSON.parse(listed.text).files.find((f) => f.basename === name);
    };
    const shared = await shareToApp(dev, name, { megabytes });
    try {
      tap(await until('Upload here', (nodes) => { const n = byId('share-upload')(nodes); return shown(n) && n; }, 180));
    } finally {
      shared.done();
    }
    // The progress notification counts the bytes sent; the first ones are enough.
    const bytes = () => (sh('dumpsys', 'notification', '--noredact').match(/1 of 1 · ([1-9][\d.]*\s[kKMG]B) of [\d.]+\s[MG]B/) || [])[1];
    const started = Date.now();
    let sent;
    while (!(sent = bytes())) {
      if (Date.now() - started > 180_000) throw new Error('no progress notification of the upload');
      await sleep(250);
    }
    const old = pid();
    if (!old) throw new Error('the app has no process');
    sh('input', 'keyevent', 'KEYCODE_HOME');
    sh('su', '0', 'kill', '-9', old);
    if (await there()) throw new Error('the upload was over before the process was killed');
    const killed = Date.now();
    let file;
    let next = '';
    let asked = false;
    while (!(file = await there())) {
      next = pid() || next;
      if (!next && Date.now() - killed > 45_000 && !asked) {
        asked = true;
        writeFileSync(join(args.out, 'killed-jobs.txt'), sh('dumpsys', 'jobscheduler', APP));
      }
      if (Date.now() - killed > 600_000) throw new Error(`the upload did not end after the process was killed (process ${next || 'not started again'})`);
      await sleep(2000);
    }
    if (focus().startsWith(`${APP}/`)) throw new Error('the app came to the front by itself');
    if (next === old) throw new Error('the process was not killed');
    if (file.size !== megabytes * 1048576) throw new Error(`the server has ${file.size} bytes`);
    // The server lists the file a moment before it has put its bytes in place.
    let back;
    for (let i = 0; i < 10 && back !== shared.sha256; i++) {
      if (i) await sleep(3000);
      back = await (async () => {
        const res = await fetch(`${args['host-server'].replace(/\/$/, '')}/api/files/manager?action=download&path=${encodeURIComponent(`Files://${name}`)}`, { headers: { Cookie: cookie } });
        if (res.status !== 200) return `HTTP ${res.status}`;
        const digest = createHash('sha256');
        for await (const chunk of res.body) digest.update(chunk);
        return digest.digest('hex');
      })().catch((error) => error.message);
    }
    if (back !== shared.sha256) throw new Error(`the server has other bytes than the phone sent (${back})`);
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    big = { name, sha256: shared.sha256, bytes: file.size };
    return `megabytes=${megabytes} killed_after=${JSON.stringify(sent)} ended_after=${secs(killed)}s`;
  }, { needs: ['UPGRADE'] });

  await step('DOWNLOAD', async () => {
    if (!big) throw new Error('KILLED left no file on the server');
    // A fresh start: the list as the server has it now.
    sh('am', 'force-stop', APP);
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    const named = appNode((n) => n.text === big.name && n.h > 0);
    await until(`${big.name} in the list`, appNode((n) => n.text === big.name), 60);
    // A row below the list's edge is reported at the edge, as near to the box of the row above: scrolled to first.
    await inPage((page) => page.evaluate(`document.querySelector('[data-fe-path="Files://${big.name}"]').scrollIntoView({ block: 'center' })`));
    await sleep(1500);
    const row = await until(`${big.name} on the screen`, named, 10);
    const download = appNode((n) => /^(Download|İndir)$/.test(n.text.trim() || n.desc.trim()));
    const box = await until('its check box', (nodes) => {
      const at = named(nodes);
      const away = (n) => Math.abs(n.y - at.y);
      return at && nodes.filter((n) => n.pkg === APP && n.cls === 'CheckBox' && n.h > 0 && away(n) < 60).sort((a, b) => away(a) - away(b))[0];
    }, 8).catch(() => null);
    if (box) tap(box);
    else longPress(row);
    await sleep(1000);
    // On the explorer's own bar, else in the row's menu.
    tap(await until('Download', (nodes) => { const n = download(nodes); return shown(n) && n; }, 6).catch(async () => {
      longPress(row);
      return until('Download in the menu', (nodes) => { const n = download(nodes); return shown(n) && n; }, 10);
    }));
    tap(await until('the save dialog', (nodes) => {
      const save = nodes.find((n) => /documentsui/.test(n.pkg) && n.cls === 'Button' && /^(save|kaydet)$/i.test(n.text));
      const offered = save && nodes.find((n) => /documentsui/.test(n.pkg) && n.cls === 'EditText')?.text;
      if (offered && offered !== big.name) throw new Error(`the save dialog offers ${offered}, not ${big.name}`);
      return save;
    }, 20));
    const t0 = Date.now();
    const saved = `/sdcard/Download/${big.name}`;
    const size = () => Number(sh('stat', '-c', '%s', saved).trim()) || 0;
    while (size() !== big.bytes) {
      if (Date.now() - t0 > 600_000) throw new Error(`${size()} of ${big.bytes} bytes saved`);
      await sleep(2000);
    }
    const took = secs(t0);
    await sleep(1000);
    const got = sh('sha256sum', saved).trim().split(/\s/)[0];
    sh('rm', '-f', saved);
    if (got !== big.sha256) throw new Error('the phone has other bytes than the server');
    return `megabytes=${big.bytes / 1048576} in=${took}s`;
  }, { needs: ['KILLED'] });

  await step('PDF', async () => {
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    await until('the menu button', byId('menu-button'), 40);
    const page = await webview(ADB, args.serial, pid());
    try {
      await reloaded(page, 'page.pdf');
      await openRow(page, 'page.pdf');
      // This WebView has no PDF viewer: the explorer draws the page itself, with the worker it brings.
      let part = 0;
      for (const t0 = Date.now(); !(part > 0.05); await sleep(500)) {
        if (Date.now() - t0 > 40_000) throw new Error(`the page was not drawn (dark part: ${part}): ${await page.evaluate("document.querySelector('.fe-preview')?.textContent.trim().slice(0, 200) ?? 'no preview'")}`);
        part = await page.evaluate(`(() => {
          const canvas = document.querySelector('.filex-viewer-pdf__page canvas');
          if (!canvas) return 0;
          const { data } = canvas.getContext('2d').getImageData(0, 0, canvas.width, canvas.height);
          let n = 0;
          for (let i = 0; i < data.length; i += 4) if (data[i + 3] > 200 && data[i] + data[i + 1] + data[i + 2] < 150) n++;
          return n / (data.length / 4);
        })()`);
      }
      // The square is 40,000 of the page's 484,704 points.
      if (!(part > 0.07 && part < 0.12)) throw new Error(`another page was drawn (dark part: ${part})`);
      onlyTheServer(page);
      if (!page.requests.some((u) => /\/pdfWorker-[^/]*\.js$/.test(u))) throw new Error('the worker was not seen');
      await page.evaluate("document.querySelector('filex-explorer').closeTopLayer()");
      await sleep(1000);

      // And in the phone's own PDF app, from the bar under the list.
      const box = await spot(dev, page, '[data-fe-path="Files://page.pdf"] input[type="checkbox"]', 10).catch(() => null);
      if (box) tap(box);
      else longPress(await spot(dev, page, '[data-fe-path="Files://page.pdf"]'));
      await clearSelection();
      tap(await until('Open in…', appNode((n) => /^(Open in…|Birlikte aç…)$/.test(n.text.trim())), 15));
      const read = await until('the PDF in another app', (nodes) => nodes.find((n) => n.pkg === TEST_BROWSER && n.text.startsWith('FILEX_TEST_PDF ')), 40, (nodes) => {
        const choice = nodes.find((n) => n.text === 'Test PDF app');
        if (choice) tap(choice);
      });
      if (read.text !== `FILEX_TEST_PDF %PDF- ${makePdf().length}`) throw new Error(`the other app read "${read.text}"`);
      sh('am', 'force-stop', APP);
      sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
      await until('the menu button', byId('menu-button'), 40);
      return `requests=${page.requests.length} others=0 dark=${part.toFixed(3)} opened_in=another_app`;
    } finally {
      page.close();
    }
  }, { needs: ['UPGRADE'] });

  await step('PREVIEWS', async () => {
    const stamp = `${Date.now()}`;
    const model = `dt-${stamp}.glb`;
    const lottie = `dt-${stamp}.json`;
    const cookie = await api.login(args['admin-email'], adminPassword);
    for (const [name, bytes] of [[model, makeDracoModel()], [lottie, makeLottie(`lottie ${stamp}`)]]) {
      const form = new FormData();
      form.append('path', 'Files://');
      form.append('file[]', new Blob([bytes]), name);
      const res = await fetch(`${args['host-server'].replace(/\/$/, '')}/api/files/manager?action=upload&path=${encodeURIComponent('Files://')}`, { method: 'POST', headers: { Cookie: cookie }, body: form });
      if (!res.ok) throw new Error(`${name} to the server: HTTP ${res.status} ${(await res.text()).slice(0, 200)}`);
    }
    await until('the menu button', byId('menu-button'), 40);
    const page = await webview(ADB, args.serial, pid());
    try {
      await reloaded(page, model);
      const shown = [];
      for (const [name, there] of [
        // Drawn, or the explorer's own words that it cannot be shown here.
        [model, "document.querySelector('.filex-viewer-3d model-viewer') ? 'drawn' : document.querySelector('.filex-viewer-3d .filex-viewer-fallback p') && !document.querySelector('.filex-viewer-3d .filex-viewer-fallback__icon--spin') ? `says ${JSON.stringify(document.querySelector('.filex-viewer-3d .filex-viewer-fallback p').textContent.trim())}` : ''"],
        [lottie, `[...document.querySelectorAll('.fe-preview')].some((el) => el.textContent.includes('lottie ${stamp}')) ? 'text' : document.querySelector('.fe-preview canvas, .fe-preview svg.lottie') ? 'drawn' : ''`],
      ]) {
        await openRow(page, name);
        let how = '';
        for (const t0 = Date.now(); !(how = await page.evaluate(there)); await sleep(500)) {
          if (Date.now() - t0 > 40_000) throw new Error(`no preview of ${name}`);
        }
        // What the preview asks for once it is there.
        await sleep(5000);
        onlyTheServer(page);
        // Without a viewer for it, the file itself is not asked for either.
        if (!how.startsWith('says') && !page.requests.some((u) => u.startsWith(new URL(address).origin) && u.includes(name))) throw new Error(`${name} was not asked of the server`);
        shown.push(how);
        await page.evaluate("document.querySelector('filex-explorer').closeTopLayer()");
        await sleep(1000);
      }
      return `requests=${page.requests.length} others=0 draco_model=${shown[0]} lottie=${shown[1]}`;
    } finally {
      page.close();
    }
  }, { needs: ['UPGRADE'] });

  await step('UPLOAD', async () => {
    await until('the menu button', byId('menu-button'), 40);
    await inPage(async (page) => {
      // What the page asks of the app: its own file input opens the same system picker.
      await page.evaluate(`(() => {
        const { nativePromise } = window.Capacitor;
        window.pickedFor = [];
        window.Capacitor.nativePromise = (plugin, method, options) => {
          if (method === 'pickUploads') window.pickedFor.push(options.path);
          return nativePromise(plugin, method, options);
        };
      })()`);
      for (const times of [1, 2]) {
        tap(await spot(dev, page, '.fe-fab'));
        await until("the phone's picker", (nodes) => nodes.some((n) => /documentsui/.test(n.pkg)), 20);
        const asked = await page.evaluate('window.pickedFor');
        if (asked.length !== times || asked.some((path) => path !== 'Files://')) throw new Error(`the app was asked to pick for ${JSON.stringify(asked)}`);
        sh('input', 'keyevent', '4');
        await until('the app again', byId('menu-button'), 20);
        await sleep(1000);
      }
    });
    return 'picker=phone folder=Files:// asked=2';
  }, { needs: ['UPGRADE'] });

  /** Stays up after PUSH: the account it added has this address. */
  let push = null;
  await step('PUSH', async () => {
    const port = Number(args['push-port'] ?? 5213);
    const title = `Ada shared a file ${fresh()}`;
    push = await pushServer(args['host-server'], port, [{ id: 7, target: { kind: 'file', storage: 'Files', path: 'Docs/notes.txt' } }]);
    try {
      const fifth = person('push');
      await api.createUser(await api.login(args['admin-email'], adminPassword), fifth.email, fifth.password);
      await menu('switch-account');
      tap(await until('the question', askYes, 10));
      const at = new URL(address);
      at.port = String(port);
      await signIn(fifth, false, { server: at.origin });

      await menu('menu-settings');
      // uiautomator does not say whether a WebView's switch is on: the page does, once the change is through.
      const turned = async (page, on) => {
        for (const t0 = Date.now(); ; await sleep(500)) {
          const now = await page.evaluate("(({ checked, disabled }) => disabled ? null : checked)(document.getElementById('set-push-on'))");
          if (now === on) return;
          if (Date.now() - t0 > 40_000) throw new Error(`the notification switch did not turn ${on ? 'on' : 'off'}: ${await page.evaluate("document.getElementById('set-push-why').textContent.trim()") || 'no reason given'}`);
        }
      };
      await inPage(async (page) => {
        const flip = await spot(dev, page, '#set-push-on');
        await turned(page, false);
        tap(flip);
        const allowed = () => /POST_NOTIFICATIONS: granted=true/.test(sh('dumpsys', 'package', APP));
        if (!allowed()) tap(await until('the notification question', (nodes) => nodes.find((n) => /permissioncontroller/.test(n.pkg) && n.id === 'permission_allow_button'), 30));
        await turned(page, true);
      });
      const { subscription } = push.seen;
      if (subscription?.kind !== 'unifiedpush') throw new Error(`the server got ${JSON.stringify(Object.keys(subscription ?? {}))}`);

      sh('input', 'keyevent', 'KEYCODE_HOME');
      const old = pid();
      sh('su', '0', 'kill', '-9', old);
      // Gone for certain: a message handed to a process on its way out is lost with it.
      for (const t0 = Date.now(); pid() === old; await sleep(250)) {
        if (Date.now() - t0 > 20_000) throw new Error('the process was not killed');
      }
      const token = subscription.endpoint.split('/').pop();
      const sealed = sealPush(subscription.keys, JSON.stringify({ v: 1, id: 7, title, body: 'notes.txt', tag: 'dt-7' }));
      sh('am', 'broadcast', '-n', `${TEST_BROWSER}/sh.brf.filex.device.TestDistributor`, '-a', 'sh.brf.filex.device.DELIVER',
        '--es', 'token', token, '--es', 'bytes', sealed.toString('base64url'));
      const posted = () => sh('dumpsys', 'notification', '--noredact').includes(title);
      for (const t0 = Date.now(); !posted(); await sleep(1000)) {
        if (Date.now() - t0 > 60_000) throw new Error('no notification of the message');
      }
      if (pid() === old) throw new Error('the process was not killed');
      sh('cmd', 'statusbar', 'expand-notifications');
      tap(await until('the notification', (nodes) => nodes.find((n) => n.text === title), 20));
      await until('notes.txt, where the notification leads', appNode((n) => n.text === 'notes.txt'), 60);

      await menu('menu-settings');
      await inPage(async (page) => {
        const still = await spot(dev, page, '#set-push-on');
        await turned(page, true);
        tap(still);
        await turned(page, false);
        if (!push.seen.deleted) throw new Error('the server was not told that notifications are off');
        tap(await spot(dev, page, '#settings-close'));
      });
      return 'build=release sealed_by=node';
    } finally {
      sh('cmd', 'statusbar', 'collapse');
    }
  }, { needs: ['UPGRADE'] });

  let qr = null;
  await step('QR', async () => {
    const port = Number(args['qr-port'] ?? 5214);
    const sixth = person('qr');
    await api.createUser(await api.login(args['admin-email'], adminPassword), sixth.email, sixth.password);
    const at = new URL(address);
    at.port = String(port);
    qr = await deviceQrServer(args['host-server'], port, sixth, at.origin);
    const said = (page, selector, what, seconds = 30) => page.evaluate(`new Promise((done) => {
      const end = Date.now() + ${seconds * 1000};
      (function look() {
        const el = document.querySelector(${JSON.stringify(selector)});
        const text = el && el.offsetParent ? el.textContent.trim() : '';
        if (text || Date.now() > end) done(text); else setTimeout(look, 200);
      })();
    })`).then((text) => { if (!what.test(text)) throw new Error(`${selector} says "${text}", not ${what}`); return text; });
    sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
    await menu('switch-account', 40);
    tap(await until('the question', askYes, 10));
    await toConnect();
    await inPage(async (page) => {
      // The phone's own question, answered no: the app says where to allow it, and the address can still be typed.
      tap(await spot(dev, page, '#scan-open'));
      tap(await until('the camera question', (nodes) => nodes.find((n) => /permissioncontroller/.test(n.pkg) && n.id === 'permission_deny_button'), 30));
      await said(page, '#scan [data-error]', /camera|kamera/i);
      sh('pm', 'grant', APP, 'android.permission.CAMERA');

      // What the camera sees from here on: a code on a screen, in a room.
      const point = (link) => {
        const code = qrcode(0, 'M');
        code.addData(link);
        code.make();
        const n = code.getModuleCount();
        const cells = Array.from({ length: n }, (_, y) => Array.from({ length: n }, (_x, x) => (code.isDark(y, x) ? 1 : 0)).join('')).join('/');
        return page.evaluate(`(() => {
          const rows = ${JSON.stringify(cells)}.split('/');
          navigator.mediaDevices.getUserMedia = async () => {
            const c = document.createElement('canvas');
            c.width = 1280; c.height = 720;
            const p = c.getContext('2d');
            let t = 0;
            const draw = () => {
              p.setTransform(1, 0, 0, 1, 0, 0);
              p.fillStyle = '#777'; p.fillRect(0, 0, 1280, 720);
              p.translate(640 + 8 * Math.sin(t), 360); p.rotate(0.12 + 0.02 * Math.sin(t++));
              const u = 480 / rows.length;
              p.fillStyle = '#e8e8e8'; p.fillRect(-240 - 4 * u, -240 - 4 * u, 480 + 8 * u, 480 + 8 * u);
              p.fillStyle = '#1c1c1c';
              rows.forEach((row, y) => [...row].forEach((d, x) => { if (d === '1') p.fillRect(-240 + x * u, -240 + y * u, u + 0.6, u + 0.6); }));
            };
            draw();
            const timer = setInterval(draw, 100);
            const stream = c.captureStream(10);
            const track = stream.getTracks()[0];
            const stop = track.stop.bind(track);
            track.stop = () => { clearInterval(timer); window.cameraStopped = (window.cameraStopped || 0) + 1; stop(); };
            return stream;
          };
        })()`);
      };
      const refusedWith = async (link, what) => {
        await point(link);
        tap(await spot(dev, page, '#scan-open'));
        await said(page, '#connect [data-error]', what);
      };

      const wifi = 'WIFI:S:home;T:WPA;;';
      await point(wifi);
      tap(await spot(dev, page, '#scan-again'));
      await said(page, '#scan-note', /not a code for|bağlamak için bir kod değil/);
      tap(await spot(dev, page, '#scan-cancel'));

      const code = qr.code();
      await point(code.link);
      tap(await spot(dev, page, '#scan-open'));
      // The heading is the code's address; what the server calls itself is said to be that.
      const heading = await said(page, '#consent-title', /./);
      if (!heading.includes(at.host) || heading.includes('Device tests')) throw new Error(`the heading is "${heading}"`);
      await said(page, '#consent-name', /Device tests/);
      await said(page, '#consent-other', /Not the account on this phone|başka bir hesap/);
      if ((await said(page, '#consent-email', /./)) !== sixth.email) throw new Error('the question names another account');
      await said(page, '#consent-insecure', /./);
      await sleep(1000);
      evidence('qr-question');
      // An address made long so that its end, the part that counts, is cut off.
      const measured = await page.evaluate(`(async () => {
        const host = 'files.firma.com.' + 'a-very-long-part-of-the-name'.repeat(4) + '.evil.example';
        const title = document.querySelector('#consent-title'), line = document.querySelector('#consent-server'), was = [title.textContent, line.textContent];
        title.textContent = title.textContent.replace(${JSON.stringify(at.host)}, host);
        line.textContent = host;
        const wide = [document.documentElement, title, line].filter((el) => el.scrollWidth > el.clientWidth).map((el) => el.id || 'page');
        const reached = [];
        for (const id of ['#consent-yes', '#consent-no']) {
          const el = document.querySelector(id);
          el.scrollIntoView({ block: 'nearest', behavior: 'instant' });
          await new Promise((done) => setTimeout(done, 300));
          const r = el.getBoundingClientRect(), top = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
          const ok = r.top >= -1 && r.bottom <= innerHeight + 1 && r.left >= 0 && r.right <= innerWidth && top === el;
          reached.push(ok || [id, r.left, r.top, r.right, r.bottom, innerHeight, top?.id || top?.tagName].join(' '));
        }
        title.scrollIntoView({ block: 'start', behavior: 'instant' });
        await new Promise((done) => setTimeout(done, 1000));
        window.unlong = () => { [title.textContent, line.textContent] = was; };
        return { width: innerWidth, wide, reached, shown: title.textContent.includes(host) };
      })()`);
      evidence('qr-long-address');
      await page.evaluate('window.unlong()');
      if (measured.width > 360 || measured.wide.length || measured.reached.some((ok) => ok !== true) || !measured.shown) throw new Error(`a long address: ${JSON.stringify(measured)}`);
      if (await page.evaluate('window.cameraStopped') !== 2) throw new Error('the camera was left on');
      if (qr.newest().state !== 'claimed') throw new Error(`the server says ${qr.newest().state}`);
      tap(await spot(dev, page, '#consent-yes'));
      if ((await said(page, '#consent-check', /^\d\d$/)) !== qr.newest().check) throw new Error('the phone shows another number than the browser');
      evidence('qr-number');
      await sleep(3000);
      if (appbarEmail(screen()) === sixth.email) throw new Error('the phone was in before the browser allowed it');
      if (!qr.newest().name.startsWith('filex Android - ')) throw new Error(`the browser is told "${qr.newest().name}"`);
      qr.allow();
      await fileView(sixth.email);
      if (qr.newest().state !== 'connected') throw new Error(`the server says ${qr.newest().state}`);
      if (qr.newest().lost.join() !== 'exchange,confirm') throw new Error(`asked again after: ${qr.newest().lost}`);

      await menu('switch-account');
      tap(await until('the question', askYes, 10));
      await toConnect();
      await refusedWith(code.link, /already used|daha önce/);
      await refusedWith(qr.code({ expired: true }).link, /no longer valid|artık geçerli değil/);
      // The published server behind the stand-in has no such route.
      if ((await fetch(`${args['host-server'].replace(/\/$/, '')}/api/auth/device/claim`, { method: 'POST', body: '{}' })).status === 404) {
        await refusedWith(`filex://connect?${new URLSearchParams({ server: address, ticket: code.ticket })}`, /too old|sürümü eski/);
      }
      await refusedWith(`filex://connect?${new URLSearchParams({ server: `${at.origin}/moved`, ticket: code.ticket })}`, /not as a filex does|filex gibi değil/);
      await point(qr.code().link);
      tap(await spot(dev, page, '#scan-open'));
      await said(page, '#consent-title', /./);
      tap(await spot(dev, page, '#consent-no'));
      await toConnect();
      await sleep(1000);
      if (qr.newest().state !== 'refused') throw new Error(`the no did not reach the server (${qr.newest().state})`);
    });

    // Read by the phone's own camera app: nothing is asked of that server before the person says so.
    const outside = qr.code();
    sh('am', 'start', '-W', '-a', 'android.intent.action.VIEW', '-d', `'${outside.link}'`);
    const go = await until('the question about the link', askYes, 30);
    if (qr.newest().state !== 'waiting') throw new Error('the server was asked before the person said yes');
    tap(go);
    await until('the account it is about', (nodes) => { const n = byId('consent-email')(nodes); return shown(n) && n.text === sixth.email && n; }, 30);
    tap(await until('Cancel', (nodes) => { const n = byId('consent-no')(nodes); return shown(n) && n; }, 20, lower));
    await toConnect();
    tap(await until('the saved account', (nodes) => { const n = savedAccount(sixth.email)(nodes); return shown(n) && n; }, 30, upper));
    await fileView(sixth.email);
    return `account=${sixth.email}`;
  }, { needs: ['UPGRADE'] });

  if (args['without-backup-apk']) {
    await step('NO_BACKUP', async () => {
      sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
      await menu('menu-settings', 40);
      await inPage((page) => spot(dev, page, '#set-backup-on'));
      install(args['without-backup-apk'], '-r');
      sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
      await menu('menu-settings', 40);
      const title = await inPage(async (page) => {
        await spot(dev, page, '#set-wifi');
        // innerText: what a person can read on the screen.
        const [backup, words, all] = await page.evaluate("[document.getElementById('set-backup-on').getClientRects().length, document.getElementById('settings-title').textContent, document.getElementById('settings-sheet').innerText]");
        const spoken = all.split('\n').filter((line) => BACKUP_WORDS.test(line));
        if (spoken.length) throw new Error(`the settings speak of the backup: ${spoken.join(' / ')}`);
        if (backup) throw new Error('the camera backup is in the settings');
        return words;
      });
      if (!/^(Sync and notifications|Eşitleme ve bildirimler)$/.test(title)) throw new Error(`the settings are named "${title}"`);
      const asked = sh('dumpsys', 'package', APP).match(/READ_MEDIA_\w+|ACCESS_MEDIA_LOCATION|READ_EXTERNAL_STORAGE/g);
      if (asked) throw new Error(`the package asks for ${[...new Set(asked)].join(', ')}`);
      // The notification channels, as Android's settings list them: the kinds of the uploads, no backup.
      const channels = [...sh('dumpsys', 'notification', '--noredact').matchAll(/NotificationChannel\{mId='(transfer-[a-z]+)', mName=([^,]*)/g)];
      if (!channels.length) throw new Error('the notification channels were not read');
      const wrong = channels.filter(([, , name]) => BACKUP_WORDS.test(name));
      if (wrong.length) throw new Error(`a notification channel speaks of the backup: ${wrong[0][2]}`);
      return `title=${JSON.stringify(title)} channels=${JSON.stringify([...new Set(channels.map(([, , name]) => name))])}`;
    }, { needs: ['UPGRADE'] });
  }
  push?.close();
  qr?.close();
}

// --- the instrumented tests ------------------------------------------------------

/** One class in a process of its own; `am instrument -r` reports every test with a status code. */
function runClass(cls) {
  const t0 = Date.now();
  const r = spawnSync(ADB, ['-s', args.serial, 'shell', 'am', 'instrument', '-w', '-r',
    '-e', 'class', `sh.brf.filex.device.${cls}`,
    '-e', 'server', address, '-e', 'adminEmail', args['admin-email'], '-e', 'adminPassword', adminPassword,
    RUNNER], { encoding: 'utf8', timeout: 25 * 60 * 1000, maxBuffer: 64 << 20 });
  const out = `${r.stdout ?? ''}${r.stderr ?? ''}`;
  writeFileSync(join(args.out, `${cls}.txt`), out);
  const results = [];
  let current = {};
  let last = null;
  for (const line of out.split(/\r?\n/)) {
    let m = line.match(/^INSTRUMENTATION_STATUS: (\w+)=(.*)$/);
    if (m) {
      current[m[1]] = m[2];
      last = m[1];
      continue;
    }
    m = line.match(/^INSTRUMENTATION_STATUS_CODE: (-?\d+)$/);
    if (m) {
      const code = Number(m[1]);
      if (code !== 1 && code !== 2) results.push({ test: current.test, code, stack: current.stack ?? '' });
      current = {};
      last = null;
      continue;
    }
    if (last && !line.startsWith('INSTRUMENTATION_')) current[last] += `\n${line}`;
  }
  const crashed = /INSTRUMENTATION_RESULT: shortMsg=|INSTRUMENTATION_FAILED|Process crashed/.test(out) || r.error;
  const passed = results.filter((x) => x.code === 0).length;
  const failures = results.filter((x) => x.code === -1 || x.code === -2);
  const skipped = results.filter((x) => x.code === -3 || x.code === -4).length;
  totals.tests += results.length;
  totals.passed += passed;
  totals.failures += failures.length;
  totals.skipped += skipped;
  const broken = crashed || results.length === 0;
  if (broken) totals.broken++;
  console.log(`CLASS=${cls} tests=${results.length} passed=${passed} failures=${failures.length} skipped=${skipped} SECS=${secs(t0)}${broken ? ` broken=${JSON.stringify(r.error ? String(r.error.message) : (out.match(/shortMsg=(.*)/) || [])[1] ?? 'no test ran')}` : ''}`);
  for (const f of failures) {
    console.log(`  FAILED ${cls}.${f.test}`);
    for (const l of f.stack.split('\n').slice(0, 14)) console.log(`    ${l}`);
  }
  if (broken || failures.length || skipped) evidence(cls);
}

const classes = CLASSES.filter(wants);
if (classes.length) {
  const ready = await step('INSTALL_DEBUG', async () => {
    if (!args['debug-apk'] || !args['test-apk']) throw new Error('needs --debug-apk and --test-apk');
    // The release is signed with another key than the debug build and its tests.
    adb('uninstall', APP);
    install(args['debug-apk']);
    install(args['test-apk'], '-r', '-t');
    return `version=${versionName()}`;
  }, { always: true, needs: ['PREPARE'] });
  if (ready) {
    for (const cls of classes) {
      await unlockScreen().catch((err) => console.log(`LOCK_SCREEN before ${cls}: ${err.message}`));
      runClass(cls);
    }
  } else {
    for (const cls of classes) {
      totals.broken++;
      console.log(`CLASS=${cls} tests=0 passed=0 failures=0 skipped=0 SECS=0 broken="${failed.get('INSTALL_DEBUG')} failed, not run"`);
    }
  }
}

// --- the end ----------------------------------------------------------------------

writeFileSync(join(args.out, 'logcat.txt'), adb('logcat', '-d', '-v', 'threadtime').raw);
sh('locksettings', 'clear', '--old', pin);
sh('cmd', 'role', 'remove-role-holder', '--user', '0', 'android.app.role.BROWSER', TEST_BROWSER);
for (const p of disabledBrowsers) sh('pm', 'enable', '--user', '0', p);
sh('rm', '-f', '/sdcard/fx-dt-ui.xml', '/sdcard/fx-smoke-ui.xml');

console.log(`DEVICE_TESTS=${totals.tests} PASSED=${totals.passed} FAILURES=${totals.failures} SKIPPED=${totals.skipped} BROKEN_CLASSES=${totals.broken}`);
console.log(`UI_STEPS=${uiSteps} UI_FAILURES=${uiFailures}`);
const pass = uiFailures === 0 && totals.failures === 0 && totals.skipped === 0 && totals.broken === 0
  && (classes.length === 0 || totals.tests > 0);
console.log(pass ? 'RESULT=pass' : 'RESULT=fail');
process.exit(pass ? 0 : 1);
