#!/usr/bin/env node
// Smoke run of the Android app on one device, emulator or phone, through adb
// only (no input on the computer running it): install, sign in through the
// browser, list the files, upload a file shared to the app.
//
//   node scripts/smoke-android.mjs --serial SERIAL --server URL --email EMAIL --password-file FILE
//                                  [--apk APK] [--fresh] [--expect NAME,NAME] [--out DIR] [--adb PATH]
//
//   --serial SERIAL       the device, as `adb devices` lists it (required)
//   --server URL          the filex server as the phone reaches it, e.g.
//                         http://localhost:5212 after `adb reverse tcp:5212 tcp:5212`
//   --email, --password-file
//                         the account the browser signs in with; the password is
//                         read from the file and never printed
//   --apk APK             install this APK first (adb install -r)
//   --fresh               clear the app's data first: no saved account, a new pairing
//   --expect NAMES        comma-separated names the first listing must show
//   --out DIR             a screenshot per step (default: no screenshots)
//   --adb PATH            the adb to use (default: $ADB, else adb)
//
// Every step prints NAME=pass|fail SECS=<seconds> (and a reason when it
// failed); the last line is RESULT=pass or RESULT=fail, and the exit code is
// non-zero when a step failed. Language-independent: the app's controls are
// found by their ids, which uiautomator shows as resource-id.
import { spawnSync } from 'node:child_process';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const APP = 'sh.brf.filex';
const args = parse(process.argv.slice(2));
if (!args.serial || !args.server) {
  console.error('usage: node scripts/smoke-android.mjs --serial SERIAL --server URL --email EMAIL --password-file FILE [--apk APK] [--fresh] [--expect NAMES] [--out DIR] [--adb PATH]');
  process.exit(2);
}
const ADB = args.adb || process.env.ADB || 'adb';
const password = args['password-file'] ? readFileSync(args['password-file'], 'utf8').trim() : '';
if (args.out) mkdirSync(args.out, { recursive: true });
let failed = false;

function parse(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const key = argv[i].replace(/^--/, '');
    if (key === 'fresh') out.fresh = true;
    else out[key] = argv[++i];
  }
  return out;
}

function adb(...rest) {
  const r = spawnSync(ADB, ['-s', args.serial, ...rest], { encoding: 'buffer', maxBuffer: 64 << 20 });
  if (r.error) throw r.error;
  return { code: r.status, out: r.stdout.toString('utf8'), raw: r.stdout, err: r.stderr.toString('utf8') };
}
const sh = (...rest) => adb('shell', ...rest).out;
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** The screen's nodes: text, description, id (the HTML id for the app's own controls), class, centre. */
function screen() {
  sh('uiautomator', 'dump', '/sdcard/fx-smoke-ui.xml');
  const xml = adb('exec-out', 'cat', '/sdcard/fx-smoke-ui.xml').out;
  const nodes = [];
  for (const m of xml.matchAll(/<node [^>]*>/g)) {
    const attr = (k) => (m[0].match(new RegExp(`${k}="([^"]*)"`)) || [])[1] ?? '';
    const b = attr('bounds').match(/\[(\d+),(\d+)\]\[(\d+),(\d+)\]/);
    if (!b) continue;
    nodes.push({
      text: unescape(attr('text')),
      desc: unescape(attr('content-desc')),
      id: attr('resource-id').split('/').pop(),
      cls: attr('class').split('.').pop(),
      pkg: attr('package'),
      x: (Number(b[1]) + Number(b[3])) >> 1,
      y: (Number(b[2]) + Number(b[4])) >> 1,
      w: Number(b[3]) - Number(b[1]),
      h: Number(b[4]) - Number(b[2]),
    });
  }
  return nodes;
}
function unescape(s) {
  return s.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
}
/** A node with no area is in the tree but not on screen (under the keyboard, say): tapping its centre hits whatever covers it. */
const shown = (n) => Boolean(n && n.w > 0 && n.h > 0);
const tap = (n) => {
  if (!shown(n)) throw new Error(`${n ? n.text || n.id || n.cls : 'the control'} is not on screen`);
  sh('input', 'tap', String(n.x), String(n.y));
};
/** Closes the on-screen keyboard, which can cover a button: a phone's keyboard is taller than an emulator's. While it is open, the keyboard takes Back for itself. */
async function keyboardDown() {
  for (let i = 0; i < 3 && /mInputShown=true/.test(sh('dumpsys', 'input_method')); i++) {
    sh('input', 'keyevent', '4');
    await sleep(600);
  }
}
/**
 * `input text` takes no spaces and treats some characters specially. One character a
 * call: with a phone's own keyboard (Samsung's, in Chrome) a longer string loses
 * characters ("admin@local" came out as "admincal").
 */
const type = (text) => {
  for (const ch of text) sh('input', 'text', ch.replace(/([\\"'`$&|;<>()*?~!#])/g, '\\$1').replace(/ /g, '%s'));
};
/** Empties a field and types into it. */
function fill(n, text) {
  tap(n);
  sh('input', 'keycombination', '113', '29');
  sh('input', 'keyevent', '67');
  type(text);
}

async function until(what, find, seconds, act) {
  const end = Date.now() + seconds * 1000;
  for (;;) {
    let nodes = screen();
    // The phone's autofill service offering to keep the test sign-in: always "no".
    const keep = nodes.find((n) => n.pkg === 'android' && n.id === 'autofill_save_no');
    if (keep) {
      tap(keep);
      await sleep(800);
      nodes = screen();
    }
    const hit = find(nodes);
    if (hit) return hit;
    if (act) await act(nodes);
    if (Date.now() > end) throw new Error(`timed out waiting for ${what}`);
    await sleep(1000);
  }
}
const byId = (id) => (nodes) => nodes.find((n) => n.id === id && n.pkg === APP);

/** Runs a step and saves its screenshot; INSTALL saves none, as the app is not in front yet. */
async function step(name, fn, shot = true) {
  const t0 = Date.now();
  try {
    const note = await fn();
    console.log(`${name}=pass SECS=${Math.round((Date.now() - t0) / 1000)}${note ? ` ${note}` : ''}`);
  } catch (err) {
    failed = true;
    console.log(`${name}=fail SECS=${Math.round((Date.now() - t0) / 1000)} reason=${JSON.stringify(String(err?.message ?? err))}`);
  } finally {
    if (args.out && shot) writeFileSync(join(args.out, `${name.toLowerCase()}.png`), adb('exec-out', 'screencap', '-p').raw);
  }
  return !failed;
}

console.log(`== device ${args.serial}: ${sh('getprop', 'ro.product.model').trim()}, Android ${sh('getprop', 'ro.build.version.release').trim()}`);

if (args.apk) {
  await step('INSTALL', () => {
    const r = adb('install', '-r', args.apk);
    if (r.code !== 0 || !/Success/.test(r.out)) throw new Error((r.out + r.err).trim());
    return `version=${(sh('dumpsys', 'package', APP).match(/versionName=(\S+)/) || [])[1]}`;
  }, false);
}

const ok = await step('LAUNCH', async () => {
  if (args.fresh) sh('pm', 'clear', APP);
  sh('am', 'force-stop', APP);
  sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
  // Connect, or the account used last: its file view, or its lock.
  const first = await until('the first screen', (nodes) => {
    if (nodes.some((n) => n.pkg !== APP && /biometric/i.test(n.id))) {
      throw new Error('the saved account asks for its lock; unlock it by hand or run with --fresh');
    }
    return byId('server')(nodes) || byId('menu-button')(nodes) || byId('unlock')(nodes);
  }, 30);
  return `screen=${first.id}`;
});

if (ok) {
  const signedIn = await step('SIGN_IN', async () => {
    const nodes = screen();
    if (byId('menu-button')(nodes)) {
      // The account used last is open: Connect is behind the menu and a confirmation.
      tap(byId('menu-button')(nodes));
      tap(await until('the menu', (all) => { const n = byId('switch-account')(all); return shown(n) && n; }, 10));
      tap(await until('the confirmation', (all) => { const n = byId('ask-yes')(all); return shown(n) && n; }, 10));
    } else if (byId('locked-other')(nodes)) {
      tap(byId('locked-other')(nodes));
    }
    // Signing in again replaces a saved account of the same address and
    // email, its lock included: on someone's phone that is their account.
    const address = args.server.replace(/^https:\/\//, '').replace(/\/$/, '');
    const saved = (await until('the Connect screen', (all) => byId('server')(all) && all, 10))
      .find((n) => n.pkg === APP && n.cls === 'Button' && n.text.includes(args.email) && n.text.includes(address));
    if (saved) throw new Error(`${args.email} on ${address} is already saved on this device; signing in again would replace it (remove it in the app first, or run with --fresh)`);
    fill(await until('the address field', byId('server'), 10), args.server);
    await sleep(500);
    await keyboardDown();
    tap(await until('Continue in the browser', (nodes) => { const n = byId('pair')(nodes); return shown(n) && n; }, 10));
    const started = Date.now();
    let filled = false;
    await until('the file view after sign-in', byId('menu-button'), 90, async (all) => {
      // The browser's own first-run and notification questions, once per device.
      const prompt = all.find((n) => n.pkg !== APP
        && /^(Use without an account|No thanks|Accept & continue|Hesap olmadan kullan|Hayır, teşekkürler|Kabul et ve devam et)$/i.test(n.text));
      if (prompt) return tap(prompt);
      // The explorer's first-run tour covers the rest of the page for a new account.
      const skip = all.find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
      if (skip) return tap(skip);
      const email = all.find((n) => n.id === 'email' && n.cls === 'EditText');
      const pass = all.find((n) => n.id === 'password' && n.cls === 'EditText');
      if (email && pass && !filled) {
        if (!password) throw new Error('the server asks for a password: pass --email and --password-file');
        // Password first: the keyboard it opens can cover the password field, never the
        // email field above it.
        filled = true;
        fill(pass, password);
        await sleep(500);
        const field = (nodes, id) => nodes.find((n) => n.id === id && n.cls === 'EditText');
        fill(field(screen(), 'email') ?? email, args.email ?? '');
        await sleep(500);
        // Read the fields back before sending: a wrong try counts toward the server's lockout.
        const now = screen();
        if (field(now, 'email')?.text !== (args.email ?? '')) throw new Error(`the email field reads "${field(now, 'email')?.text}"`);
        const dots = field(now, 'password')?.text ?? '';
        if (dots && [...dots].length !== [...password].length) throw new Error('the password field has the wrong length');
        sh('input', 'keyevent', '66');
      }
    });
    return `return=${((Date.now() - started) / 1000).toFixed(1)}s`;
  });

  if (signedIn) await step('LIST', async () => {
    const want = (args.expect ?? '').split(',').map((s) => s.trim()).filter(Boolean);
    const seen = await until(`the names ${want.join(', ') || '(any)'}`, (nodes) => {
      const names = new Set(nodes.filter((n) => n.cls === 'TextView').map((n) => n.text));
      return (want.length ? want.every((w) => names.has(w)) : nodes.some((n) => /File list|Dosya listesi/i.test(n.text))) && names;
    }, 30, async (nodes) => {
      const skip = nodes.find((n) => /^(Skip tour|Turu atla)$/.test(n.text));
      if (skip) tap(skip);
    });
    return `names=${seen.size}`;
  });

  if (signedIn) await step('SHARE_UPLOAD', async () => {
    const name = `filex-smoke-${Date.now()}.txt`;
    sh(`echo filex smoke ${name} > /sdcard/Download/${name}`);
    sh('am', 'broadcast', '-a', 'android.intent.action.MEDIA_SCANNER_SCAN_FILE', '-d', `file:///sdcard/Download/${name}`);
    let id;
    for (let i = 0; i < 10 && !id; i++) {
      await sleep(500);
      id = (sh('content', 'query', '--uri', 'content://media/external/file', '--projection', '_id',
        '--where', `"_display_name='${name}'"`).match(/_id=(\d+)/) || [])[1];
    }
    if (!id) throw new Error('the media store did not list the test file');
    // The URI is the intent's data as well: `am` grants read access to the
    // data, not to EXTRA_STREAM (an app's startActivity copies it into ClipData).
    const uri = `content://media/external/file/${id}`;
    try {
      sh('am', 'start', '-a', 'android.intent.action.SEND', '-d', uri, '-t', 'text/plain',
        '--eu', 'android.intent.extra.STREAM', uri, '--grant-read-uri-permission', '-n', `${APP}/.MainActivity`);
      tap(await until('Upload here', byId('share-upload'), 20));
      await until(`${name} in the folder`, (nodes) => nodes.find((n) => n.text === name && n.pkg === APP), 30);
      return `file=${name}`;
    } finally {
      sh('content', 'delete', '--uri', uri);
    }
  });
}

sh('rm', '-f', '/sdcard/fx-smoke-ui.xml');
console.log(failed ? 'RESULT=fail' : 'RESULT=pass');
process.exit(failed ? 1 : 0);
