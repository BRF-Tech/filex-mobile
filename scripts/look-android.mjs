#!/usr/bin/env node
// A screenshot of every screen of the app's own (everything outside the file
// list): Connect and its states, the server interface's bar, the browser
// hand-off, the file view's bar and menu, the questions, the offline files,
// a share from another app, the lock, the signed-out screen. For looking at
// the shell's design across themes, widths and languages, not a test.
//
//   node scripts/look-android.mjs --serial SERIAL --server URL --email EMAIL --password-file FILE --out DIR
//        [--prefix NAME-] [--theme light|dark] [--width 360|412|tablet|landscape] [--lang tr|en]
//        [--only PHASES] [--revoke "COMMAND"] [--pin PIN] [--adb PATH]
//
//   --server URL    the filex server as the device reaches it; an http:// one
//                   also shows the "not encrypted" marks
//   --theme, --width, --lang
//                   set on an EMULATOR before the run and put back after it.
//                   On a phone nothing is changed: its own settings are shot.
//   --only PHASES   comma-separated: start, live, waiting, files, share, saved,
//                   offline, signedout, lock (default: all that can run)
//   --revoke CMD    run on this computer before the signed-out screen; it has
//                   to revoke the newest key of the account on the server
//   --pin PIN       emulator only: a screen-lock PIN set for the lock screens
//                   (an account lock needs one) and removed after the run
//
// Every shot is DIR/<prefix><screen>.png; each line printed is
// SCREEN=shot|fail. The app's data is cleared at the start and at the end.
import { execSync } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, byId, device, parseArgs, shown, signInThroughBrowser, sleep } from './lib/device.mjs';
import { spot, webview } from './lib/webview.mjs';

const args = parseArgs(process.argv.slice(2));
if (!args.serial || !args.server || !args.out) {
  console.error('usage: node scripts/look-android.mjs --serial SERIAL --server URL --email EMAIL --password-file FILE --out DIR [--prefix P] [--theme light|dark] [--width 360|412|tablet|landscape] [--lang tr|en] [--only PHASES] [--revoke CMD] [--pin PIN] [--adb PATH]');
  process.exit(2);
}
const password = args['password-file'] ? readFileSync(args['password-file'], 'utf8').trim() : '';
const prefix = args.prefix ?? '';
const only = new Set((args.only ?? 'start,live,waiting,files,share,saved,offline,signedout,lock').split(',').map((s) => s.trim()));
mkdirSync(args.out, { recursive: true });
const dev = device(args.serial, args.adb);
const { sh, screen, tap, longPress, fill, until, keyboardDown, focus, lower } = dev;
const address = args.server.replace(/\/$/, '');
const emulator = sh('getprop', 'ro.kernel.qemu').trim() === '1';
let failures = 0;

const appNode = (match) => (nodes) => nodes.find((n) => n.pkg === APP && match(n));
const text = (re) => appNode((n) => re.test(n.text) || re.test(n.desc));

/** Saves the screen, only while the app is in front. */
async function shot(name) {
  await sleep(700);
  if (!focus().startsWith(`${APP}/`)) throw new Error(`not shot: ${focus() || 'another window'} is in front`);
  writeFileSync(join(args.out, `${prefix}${name}.png`), dev.screenshot());
  console.log(`${name.toUpperCase()}=shot`);
}

async function phase(name, fn) {
  if (!only.has(name)) return;
  try {
    await fn();
  } catch (err) {
    failures++;
    console.log(`${name.toUpperCase()}=fail reason=${JSON.stringify(String(err?.message ?? err))}`);
    // What was on screen, for finding why: the app's nodes only.
    const nodes = screen().filter((n) => n.pkg === APP && (n.text || n.desc || n.id));
    writeFileSync(join(args.out, `${prefix}${name}-fail.txt`),
      `${focus()}\n${nodes.map((n) => `${n.cls} id=${n.id} text=${JSON.stringify(n.text)} desc=${JSON.stringify(n.desc)} ${n.x},${n.y} ${n.w}x${n.h}`).join('\n')}\n`);
  }
}

// The emulator's settings for this run, and what they were.
const sizes = { 360: ['1080x2400', '480'], 412: ['1080x2400', '420'], tablet: ['1600x2560', '320'], landscape: ['2400x1080', '420'] };
const before = emulator ? {
  night: /yes/.test(sh('cmd', 'uimode', 'night')),
} : null;
if (emulator) {
  if (args.theme) sh('cmd', 'uimode', 'night', args.theme === 'dark' ? 'yes' : 'no');
  if (args.width) {
    const [size, density] = sizes[args.width] ?? sizes[412];
    sh('wm', 'size', size);
    sh('wm', 'density', density);
  }
  if (args.pin && only.has('lock')) sh('locksettings', 'set-pin', args.pin);
} else if (args.theme || args.width || args.pin) {
  console.log('NOTE=not an emulator: theme, width and PIN are left as they are');
}

function fresh() {
  sh('pm', 'clear', APP);
  if (emulator && args.lang) sh('cmd', 'locale', 'set-app-locales', APP, '--locales', args.lang === 'tr' ? 'tr-TR' : 'en-US');
  sh('am', 'force-stop', APP);
  sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
}

const connectShown = (nodes) => { const n = byId('server')(nodes); return shown(n) && n; };
async function toConnect() {
  await until('Connect', connectShown, 20);
  await keyboardDown();
}
async function typeAddress(value) {
  fill(await until('the address field', connectShown, 10), value);
  await sleep(400);
  await keyboardDown();
  await clearSelection();
}
/** Two saves of other apps, as sync/Edits.kt keeps them, for the picture. They reach the server later: into Docs, where they move nothing in the list. */
function waitingSaves() {
  if (!emulator) return;
  const home = `/data/data/${APP}`;
  const id = sh('su', '0', 'cat', `${home}/shared_prefs/filex.sync.xml`).match(/name="a\.([0-9a-f-]{36})"/)?.[1];
  if (!id) return console.log('NOTE=no account for the waiting saves');
  const edits = `${home}/files/sync/edits`;
  [['Budget 2027 with every department and its notes.ods', {}], ['Minutes.odt', { doubt: true }]].forEach(([name, over], n) => {
    const at = `${edits}/00000000-0000-4000-8000-00000000000${n}`;
    const about = Buffer.from(JSON.stringify({ account: id, path: `Files://Docs/${name}`, base: '1:1', made: Date.now(), open: false, ...over })).toString('base64');
    sh(`su 0 sh -c 'mkdir -p ${at} && echo ${about} | base64 -d > ${at}/about.json && echo x > ${at}/content'`);
  });
  sh(`su 0 sh -c 'chown -R $(stat -c %u:%g ${home}) ${edits} && restorecon -RF ${home}/files/sync'`);
}
/** The file view, its first-run tour skipped. */
async function fileView() {
  await until('the file list', (nodes) => nodes.some((n) => n.pkg === APP && n.text === 'readme.txt') && nodes, 40, async (nodes) => {
    const skip = nodes.find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
    if (skip) tap(skip);
  });
  // The tour comes a moment after the list, over everything, the app's bar too.
  const end = Date.now() + 8000;
  while (Date.now() < end) {
    const skip = screen().find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
    if (skip) {
      tap(skip);
      await sleep(800);
      break;
    }
    await sleep(700);
  }
  await clearSelection();
}
/** A text selection left by a long press or a return from the browser: its bar covers the screen's top. */
async function clearSelection() {
  const nodes = screen();
  if (!nodes.some((n) => n.pkg === APP && /^(Kopyala|Copy|Tümünü seç|Select all)$/.test(n.text))) return;
  // A tap on plain text in the same page ends it; Escape would also clear the explorer's selection.
  const quiet = nodes.find((n) => n.pkg === APP && ((n.text === 'filex' && n.cls === 'TextView') || n.id === 'appbar-email'));
  if (!quiet) return;
  tap(quiet);
  await sleep(600);
}
async function menu(itemId) {
  tap(await until('the menu button', byId('menu-button'), 10));
  tap(await until('the menu', (all) => { const n = byId(itemId)(all); return shown(n) && n; }, 10));
}
const askYes = (nodes) => { const n = byId('ask-yes')(nodes); return shown(n) && n; };
const savedRow = (nodes) => nodes.find((n) => n.pkg === APP && n.cls === 'Button' && n.text.includes(args.email ?? '@'));
/** The device's screen-lock prompt (an account's lock, or the lock asked when its key is sealed). */
const lockPrompt = (nodes) => nodes.some((n) => n.pkg !== APP && /systemui/.test(n.pkg));
async function enterPin() {
  await sleep(800);
  dev.type(args.pin);
  sh('input', 'keyevent', '66');
  await sleep(1500);
}

try {
  await phase('start', async () => {
    fresh();
    await toConnect();
    await shot('connect');
    // An address nobody answers: the waiting state, then the error under the form.
    await typeAddress('10.255.255.1:5212');
    tap(await until('Add the account', (nodes) => { const n = byId('pair')(nodes); return shown(n) && n; }, 20, lower));
    await sleep(1800);
    await shot('loading');
    await until('the error after the address timed out', connectShown, 45);
    await keyboardDown();
    await shot('connect-error');
    await typeAddress(address);
    await shot('connect-http');
  });

  await phase('live', async () => {
    if (!byId('live')(screen())) { fresh(); await toConnect(); }
    await typeAddress(address);
    tap(await until('Open server interface', byId('live'), 10));
    const host = address.replace(/^https?:\/\//, '');
    const bar = await until('the server interface', appNode((n) => !n.id.match(/^(server|live)$/) && n.text.includes(host) && n.cls === 'TextView'), 30);
    await sleep(4000);
    await shot('live');
    // The bar's own Close, beside the address (the page under it may have a "Close" of its own).
    const close = await until('Close', appNode((n) => /Button$/.test(n.cls) && Math.abs(n.y - bar.y) < 90
      && (/^(Kapat|Close)$/i.test(n.text) || /^(Kapat|Close)$/i.test(n.desc))), 10);
    tap(close);
    await until('the question', byId('button1'), 10);
    await shot('live-confirm');
    tap(byId('button1')(screen()));
    await toConnect();
  });

  await phase('waiting', async () => {
    // A browser still signed in to the server would hand the code back at once.
    if (emulator) sh('pm', 'clear', 'com.android.chrome');
    if (!byId('pair')(screen())) { fresh(); await toConnect(); }
    await typeAddress(address);
    tap(await until('Add the account', (nodes) => { const n = byId('pair')(nodes); return shown(n) && n; }, 20, lower));
    await until('the browser', () => !focus().startsWith(`${APP}/`) && focus().includes('/'), 30);
    await sleep(1500);
    sh('input', 'keyevent', '4');
    const code = await until('the waiting screen', (nodes) => { const n = byId('code')(nodes); return shown(n) && n; }, 20, async () => {
      if (!focus().startsWith(`${APP}/`)) sh('input', 'keyevent', '4');
    });
    if (!code) throw new Error('no code field');
    await keyboardDown();
    await clearSelection();
    await shot('waiting');
    tap(await until('Cancel', byId('cancel'), 10));
    await toConnect();
  });

  await phase('files', async () => {
    if (!byId('pair')(screen())) { fresh(); await toConnect(); }
    await typeAddress(address);
    const lock = byId('biometric')(screen());
    if (lock?.checked) tap(lock);
    tap(await until('Add the account', (nodes) => { const n = byId('pair')(nodes); return shown(n) && n; }, 20, lower));
    await signInThroughBrowser(dev, { email: args.email, password });
    await fileView();
    await shot('explorer');
    await menu('menu-offline');
    await sleep(300);
    // The menu closes as the sheet opens: the menu itself is shot on its own below.
    await until('the offline files', byId('offline-close'), 10);
    await shot('offline-empty');
    tap(byId('offline-close')(screen()));
    tap(await until('the menu button', byId('menu-button'), 10));
    await until('the menu', (all) => shown(byId('menu-offline')(all)), 10);
    await shot('menu');
    sh('input', 'keyevent', '4');
    await sleep(500);
    // One file selected: its row's check box, else a long press on its name.
    const row = await until('readme.txt', appNode((n) => n.text === 'readme.txt' && n.cls === 'TextView'), 10);
    // A long press would also start a text selection, whose bar covers the app's own.
    const box = await until('its check box', appNode((n) => n.cls === 'CheckBox' && Math.abs(n.y - row.y) < 60), 8).catch(() => null);
    if (box) tap(box);
    else longPress(row);
    await clearSelection();
    const bar = await until('the file actions', (nodes) => { const n = byId('file-actions')(nodes); return shown(n) && n; }, 10);
    await shot('file-actions');
    const save = await until('Save offline', appNode((n) => /^(Çevrimdışı kaydet|Save offline)$/.test(n.text) && Math.abs(n.y - bar.y) < bar.h), 10);
    tap(save);
    await until('the status line', (nodes) => { const n = byId('transfer')(nodes); return shown(n) && n; }, 20);
    await shot('toast');
    await sleep(5500);
    waitingSaves();
    await menu('menu-offline');
    // Shot either way, so the phases after this one start from the file view.
    const listed = await until('the saved file', (nodes) => nodes.some((n) => n.pkg === APP && n.text.includes('readme.txt') && n.cls === 'Button'), 10)
      .then(() => true, () => false);
    await shot('offline');
    const shut = byId('offline-close')(screen());
    if (shown(shut)) tap(shut);
    await sleep(600);
    await menu('menu-settings');
    const page = await webview(args.adb || process.env.ADB || 'adb', args.serial, sh('pidof', APP).trim());
    try {
      await spot(dev, page, '#set-backup-on');
      await shot('settings');
      // Without a UnifiedPush app on the phone, and on a server without it, this says why.
      tap(await spot(dev, page, '#set-push-on'));
      await sleep(6000);
      await shot('settings-push');
      const [width, height] = sh('wm', 'size').match(/(\d+)x(\d+)\s*$/).slice(1).map(Number);
      sh('input', 'swipe', ...[width / 2, height * 0.8, width / 2, height * 0.25, 300].map((n) => String(Math.round(n))));
      await sleep(1200);
      await shot('settings-end');
      tap(await spot(dev, page, '#settings-close'));
    } finally {
      page.close();
    }
    if (!listed) console.log('OFFLINE-LIST=empty after saving readme.txt');
    await menu('workspace-signout');
    await until('the question', askYes, 10);
    await shot('ask');
    tap(byId('ask-no')(screen()));
  });

  await phase('share', async () => {
    await until('the file view', byId('menu-button'), 10);
    const name = `filex-look-${Date.now()}.txt`;
    sh(`echo filex look > /sdcard/Download/${name}`);
    sh('am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE', '-d', `file:///sdcard/Download/${name}`);
    let id;
    for (let i = 0; i < 10 && !id; i++) {
      await sleep(500);
      id = (sh('content', 'query', '--uri', 'content://media/external/file', '--projection', '_id',
        '--where', `"_display_name='${name}'"`).match(/_id=(\d+)/) || [])[1];
    }
    if (!id) throw new Error('the media store did not list the test file');
    const uri = `content://media/external/file/${id}`;
    try {
      sh('am', 'start', '-a', 'android.intent.action.SEND', '-d', uri, '-t', 'text/plain',
        '--eu', 'android.intent.extra.STREAM', uri, '--grant-read-uri-permission', '-n', `${APP}/.MainActivity`);
      await until('the share bar', byId('share-upload'), 20);
      await shot('share');
      tap(byId('share-dismiss')(screen()));
    } finally {
      sh('content', 'delete', '--uri', uri);
    }
  });

  await phase('saved', async () => {
    await menu('switch-account');
    await until('the question', askYes, 10);
    await shot('ask-switch');
    tap(askYes(screen()));
    await toConnect();
    await shot('connect-saved');
  });

  await phase('offline', async () => {
    if (!emulator) throw new Error('needs an emulator (airplane mode)');
    sh('cmd', 'connectivity', 'airplane-mode', 'enable');
    try {
      await sleep(3000);
      tap(await until('the saved account', savedRow, 10));
      await until('the file view', byId('menu-button'), 40);
      await sleep(1500);
      // The offline files open by themselves; behind them, the file view says the server cannot be reached.
      await shot('unreachable');
      const close = byId('offline-close')(screen());
      if (shown(close)) {
        tap(close);
        await sleep(800);
        await shot('unreachable-state');
      }
    } finally {
      sh('cmd', 'connectivity', 'airplane-mode', 'disable');
    }
    await sleep(4000);
    await menu('switch-account');
    tap(await until('the question', askYes, 10));
    await toConnect();
  });

  await phase('signedout', async () => {
    if (!args.revoke) throw new Error('needs --revoke');
    execSync(args.revoke, { stdio: ['ignore', 'ignore', 'inherit'] });
    tap(await until('the saved account', savedRow, 10));
    await until('the signed-out screen', (nodes) => shown(byId('signin-again')(nodes)), 40);
    await shot('signedout');
    tap(byId('signout')(screen()));
    await toConnect();
    await shot('connect-note');
  });

  await phase('lock', async () => {
    if (!emulator || !args.pin) throw new Error('needs an emulator and --pin');
    fresh();
    await toConnect();
    await typeAddress(address);
    const lock = await until('the lock choice', byId('biometric'), 10);
    if (!lock.checked) tap(lock);
    tap(await until('Add the account', (nodes) => { const n = byId('pair')(nodes); return shown(n) && n; }, 20, lower));
    await signInThroughBrowser(dev, { email: args.email, password, unlock: enterPin });
    await fileView();
    // A new start opens the account behind its lock; the prompt is turned away.
    sh('am', 'force-stop', APP);
    sh('am', 'start', '-n', `${APP}/.MainActivity`);
    await until('the lock prompt', (nodes) => lockPrompt(nodes) || shown(byId('unlock')(nodes)), 30);
    sh('input', 'keyevent', '4');
    await until('the lock screen', (nodes) => shown(byId('unlock')(nodes)), 20, async (nodes) => {
      if (lockPrompt(nodes)) sh('input', 'keyevent', '4');
    });
    await shot('locked');
    // Sign out of the locked account, the prompt turned away.
    tap(byId('locked-other')(screen()));
    await toConnect();
    await shot('connect-saved-locked');
    tap(await until('Sign out', appNode((n) => n.cls === 'Button' && `${n.text} ${n.desc}`.includes(args.email ?? '@')
      && /Çıkış|Sign out/.test(`${n.text} ${n.desc}`)), 10));
    tap(await until('the question', askYes, 10));
    await until('the lock prompt', lockPrompt, 20);
    sh('input', 'keyevent', '4');
    await sleep(2000);
    await until('the app', () => focus().startsWith(`${APP}/`), 10);
    await shot('signout-cancelled');
  });
} finally {
  sh('pm', 'clear', APP);
  sh('rm', '-f', '/sdcard/fx-smoke-ui.xml');
  if (emulator) {
    if (args.pin && only.has('lock')) sh('locksettings', 'clear', '--old', args.pin);
    sh('cmd', 'connectivity', 'airplane-mode', 'disable');
    sh('wm', 'size', 'reset');
    sh('wm', 'density', 'reset');
    sh('cmd', 'uimode', 'night', before.night ? 'yes' : 'no');
  }
}
console.log(failures ? `RESULT=fail FAILED=${failures}` : 'RESULT=pass');
process.exit(failures ? 1 : 0);
