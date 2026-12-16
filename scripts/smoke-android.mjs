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
    });
  }
  return nodes;
}
function unescape(s) {
  return s.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
}
const tap = (n) => sh('input', 'tap', String(n.x), String(n.y));
/** `input text` takes no spaces and treats some characters specially. */
const type = (text) => sh('input', 'text', text.replace(/([\\"'`$&|;<>()*?~!#])/g, '\\$1').replace(/ /g, '%s'));

async function until(what, find, seconds, act) {
  const end = Date.now() + seconds * 1000;
  for (;;) {
    const nodes = screen();
    const hit = find(nodes);
    if (hit) return hit;
    if (act) await act(nodes);
    if (Date.now() > end) throw new Error(`timed out waiting for ${what}`);
    await sleep(1000);
  }
}
const byId = (id) => (nodes) => nodes.find((n) => n.id === id && n.pkg === APP);

async function step(name, fn) {
  const t0 = Date.now();
  try {
    const note = await fn();
    console.log(`${name}=pass SECS=${Math.round((Date.now() - t0) / 1000)}${note ? ` ${note}` : ''}`);
  } catch (err) {
    failed = true;
    console.log(`${name}=fail SECS=${Math.round((Date.now() - t0) / 1000)} reason=${JSON.stringify(String(err?.message ?? err))}`);
  } finally {
    if (args.out) writeFileSync(join(args.out, `${name.toLowerCase()}.png`), adb('exec-out', 'screencap', '-p').raw);
  }
  return !failed;
}

console.log(`== device ${args.serial}: ${sh('getprop', 'ro.product.model').trim()}, Android ${sh('getprop', 'ro.build.version.release').trim()}`);

if (args.apk) {
  await step('INSTALL', () => {
    const r = adb('install', '-r', args.apk);
    if (r.code !== 0 || !/Success/.test(r.out)) throw new Error((r.out + r.err).trim());
    return `version=${(sh('dumpsys', 'package', APP).match(/versionName=(\S+)/) || [])[1]}`;
  });
}

const ok = await step('LAUNCH', async () => {
  if (args.fresh) sh('pm', 'clear', APP);
  sh('am', 'force-stop', APP);
  sh('am', 'start', '-W', '-n', `${APP}/.MainActivity`);
  await until('the Connect screen', byId('server'), 30);
});

if (ok) {
  await step('SIGN_IN', async () => {
    let nodes = screen();
    if (!byId('pair')(nodes)) {
      tap(byId('fallback-toggle')(nodes) ?? nodes.find((n) => n.pkg === APP && /explorer|gezgin/i.test(n.text)));
      await sleep(800);
    }
    tap(await until('the address field', byId('server'), 10));
    sh('input', 'keycombination', '113', '29');
    sh('input', 'keyevent', '67');
    type(args.server);
    await sleep(500);
    tap(await until('Continue in the browser', byId('pair'), 10));
    const started = Date.now();
    let filled = false;
    await until('the file view after sign-in', byId('switch-account'), 90, async (all) => {
      // The browser's own first-run and notification questions, once per device.
      const prompt = all.find((n) => n.pkg !== APP
        && /^(Use without an account|No thanks|Accept & continue|Hesap olmadan kullan|Hayır, teşekkürler|Kabul et ve devam et)$/i.test(n.text));
      if (prompt) return tap(prompt);
      const email = all.find((n) => n.id === 'email' && n.cls === 'EditText');
      const pass = all.find((n) => n.id === 'password' && n.cls === 'EditText');
      if (email && pass && !filled) {
        if (!password) throw new Error('the server asks for a password: pass --email and --password-file');
        tap(email);
        type(args.email ?? '');
        tap(pass);
        type(password);
        sh('input', 'keyevent', '66');
        filled = true;
      }
    });
    return `return=${((Date.now() - started) / 1000).toFixed(1)}s`;
  });

  await step('LIST', async () => {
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

  await step('SHARE_UPLOAD', async () => {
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

console.log(failed ? 'RESULT=fail' : 'RESULT=pass');
process.exit(failed ? 1 : 0);
