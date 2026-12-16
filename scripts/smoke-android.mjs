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
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { APP, byId, device, parseArgs, shown, signInThroughBrowser, sleep } from './lib/device.mjs';

const args = parseArgs(process.argv.slice(2), ['fresh']);
if (!args.serial || !args.server) {
  console.error('usage: node scripts/smoke-android.mjs --serial SERIAL --server URL --email EMAIL --password-file FILE [--apk APK] [--fresh] [--expect NAMES] [--out DIR] [--adb PATH]');
  process.exit(2);
}
const password = args['password-file'] ? readFileSync(args['password-file'], 'utf8').trim() : '';
if (args.out) mkdirSync(args.out, { recursive: true });
let failed = false;
const dev = device(args.serial, args.adb);
const { adb, sh, screen, tap, fill, until, keyboardDown } = dev;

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
    await signInThroughBrowser(dev, { email: args.email, password });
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
