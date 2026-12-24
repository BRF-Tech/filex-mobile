// One Android device through adb, for the scripts that drive the app
// (smoke-android.mjs, look-android.mjs): its screen as uiautomator sees it,
// taps, typing, waits, screenshots. Nothing here runs on the computer's own
// input.
import { spawnSync } from 'node:child_process';

export const APP = 'sh.brf.filex';
export const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** Command-line flags: `--name value`, and the bare flags listed in `bare`. */
export function parseArgs(argv, bare = []) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const key = argv[i].replace(/^--/, '');
    if (bare.includes(key)) out[key] = true;
    else out[key] = argv[++i];
  }
  return out;
}

function unescape(s) {
  return s.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
}

/** A node with no area is in the tree but not on screen (under the keyboard, say): tapping its centre hits whatever covers it. */
export const shown = (n) => Boolean(n && n.w > 0 && n.h > 0);

/** The app's own control with this HTML id (uiautomator shows it as resource-id). */
export const byId = (id) => (nodes) => nodes.find((n) => n.id === id && n.pkg === APP);

/**
 * `pin`: the screen lock the script itself has set. With it, a wait that finds
 * Android's lock screen in the way enters it and goes on waiting; without it
 * the lock screen is left alone.
 */
export function device(serial, adbPath, { pin } = {}) {
  const ADB = adbPath || process.env.ADB || 'adb';
  function adb(...rest) {
    const r = spawnSync(ADB, ['-s', serial, ...rest], { encoding: 'buffer', maxBuffer: 64 << 20 });
    if (r.error) throw r.error;
    return { code: r.status, out: r.stdout.toString('utf8'), raw: r.stdout, err: r.stderr.toString('utf8') };
  }
  const sh = (...rest) => adb('shell', ...rest).out;

  /** The screen's nodes: text, description, id (the HTML id for the app's own controls), class, centre. */
  function screen() {
    // A dump that fails leaves the file as it was: the screen before would pass for this one.
    sh('rm', '-f', '/sdcard/fx-smoke-ui.xml');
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
        checked: attr('checked') === 'true',
        x: (Number(b[1]) + Number(b[3])) >> 1,
        y: (Number(b[2]) + Number(b[4])) >> 1,
        w: Number(b[3]) - Number(b[1]),
        h: Number(b[4]) - Number(b[2]),
      });
    }
    return nodes;
  }

  const tap = (n) => {
    if (!shown(n)) throw new Error(`${n ? n.text || n.id || n.cls : 'the control'} is not on screen`);
    sh('input', 'tap', String(n.x), String(n.y));
  };
  const longPress = (n) => {
    if (!shown(n)) throw new Error(`${n ? n.text || n.id || n.cls : 'the control'} is not on screen`);
    sh('input', 'swipe', String(n.x), String(n.y), String(n.x), String(n.y), '900');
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

  /**
   * Empties a field and types into it. The field is emptied from its end
   * with Delete, not with Ctrl+A: a select-all leaves Android's copy bar
   * over the page after the field is gone.
   */
  function fill(n, text) {
    tap(n);
    sh('input', 'keyevent', '123');
    sh('input', 'keyevent', ...Array(80).fill('67'));
    type(text);
  }

  /** Android's own lock screen is up. The app's lock prompt and the pulled-down notifications are SystemUI's as well, and are not it. */
  const lockScreen = () => /^\s*showing=true\s*$/m.test(sh('dumpsys', 'window', 'policy'));

  /** Android's lock screen out of the way, whatever is under it. */
  async function unlockScreen() {
    if (!lockScreen()) return;
    if (!pin) throw new Error('the lock screen is up and there is no PIN for it');
    for (let attempt = 0; attempt < 5; attempt++) {
      sh('input', 'keyevent', 'KEYCODE_WAKEUP');
      sh('wm', 'dismiss-keyguard');
      await sleep(1500);
      if (!lockScreen()) return;
      type(pin);
      sh('input', 'keyevent', '66');
      await sleep(2000);
      if (!lockScreen()) return;
    }
    throw new Error('the lock screen does not go away');
  }

  async function until(what, find, seconds, act) {
    let end = Date.now() + seconds * 1000;
    let unlocks = 0;
    for (;;) {
      let nodes = screen();
      // The lock screen can come up at any moment (the emulator's own does, some
      // time after a boot). Only when nothing of the app shows, so a wait costs
      // no more than before, and before `find`: it is never what is waited for.
      if (pin && !nodes.some((n) => n.pkg === APP) && lockScreen()) {
        if (++unlocks > 3) throw new Error(`the lock screen keeps coming back, waiting for ${what}`);
        const t0 = Date.now();
        await unlockScreen();
        end += Date.now() - t0;
        console.log(`LOCK_SCREEN_CLEARED waiting_for=${JSON.stringify(what)}`);
        continue;
      }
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

  /** The window in front, as the window manager names it ("sh.brf.filex/sh.brf.filex.MainActivity"). */
  const focus = () => (sh('dumpsys', 'window').match(/mCurrentFocus=Window\{\S+ \S+ ([^}\s]+)\}/) || [])[1] ?? '';

  const screenshot = () => adb('exec-out', 'screencap', '-p').raw;

  /** Moves Connect down or up, as `until`'s `act`: with a few accounts saved the address, and on a small screen the buttons, are past its edge. */
  const scrollConnect = (from, to) => async (nodes) => {
    if (!['accounts', 'scan-open', 'server', 'pair', 'consent-email'].some((id) => shown(byId(id)(nodes)))) return;
    const [width, height] = sh('wm', 'size').match(/(\d+)x(\d+)\s*$/).slice(1).map(Number);
    sh('input', 'swipe', ...[width / 2, height * from, width / 2, height * to, 400].map((n) => String(Math.round(n))));
  };
  const lower = scrollConnect(0.8, 0.35);
  const upper = scrollConnect(0.35, 0.8);

  return { adb, sh, screen, tap, longPress, keyboardDown, type, fill, until, focus, screenshot, lockScreen, unlockScreen, lower, upper };
}

/**
 * Signs in through the server's page in the browser, from the moment "Add the
 * account to this phone" was tapped until the file view is back: the browser's
 * first-run questions, the explorer's tour and the server's login form.
 * The password is never printed.
 */
export async function signInThroughBrowser(dev, { email, password, unlock }) {
  const { screen, tap, fill, until, sh } = dev;
  let filled = false;
  await until('the file view after sign-in', byId('menu-button'), 90, async (all) => {
    // The browser's own first-run and notification questions, once per device.
    const prompt = all.find((n) => n.pkg !== APP
      && /^(Use without an account|No thanks|Accept & continue|Hesap olmadan kullan|Hayır, teşekkürler|Kabul et ve devam et)$/i.test(n.text));
    if (prompt) return tap(prompt);
    // The account's lock, asked when the new key is sealed.
    if (unlock && all.some((n) => n.pkg !== APP && /systemui|android/.test(n.pkg) && /password|pin|biometric/i.test(n.id))) {
      await unlock();
      return;
    }
    // The explorer's first-run tour covers the rest of the page for a new account.
    const skip = all.find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
    if (skip) return tap(skip);
    const field = (nodes, id) => nodes.find((n) => n.id === id && n.cls === 'EditText');
    const emailField = field(all, 'email');
    const pass = field(all, 'password');
    if (emailField && pass && !filled) {
      if (!password) throw new Error('the server asks for a password: pass --email and --password-file');
      // Password first: the keyboard it opens can cover the password field, never the
      // email field above it.
      filled = true;
      fill(pass, password);
      await sleep(500);
      fill(field(screen(), 'email') ?? emailField, email ?? '');
      await sleep(500);
      // Read the fields back before sending: a wrong try counts toward the server's lockout.
      const now = screen();
      if (field(now, 'email')?.text !== (email ?? '')) throw new Error(`the email field reads "${field(now, 'email')?.text}"`);
      const dots = field(now, 'password')?.text ?? '';
      if (dots && [...dots].length !== [...password].length) throw new Error('the password field has the wrong length');
      sh('input', 'keyevent', '66');
    }
  });
}

/**
 * A file shared to the app from another app, as `am` can send it: a text file in
 * Downloads, listed by the media store, its URI granted to the app. The app's
 * share bar is open when this returns; `done()` removes the file again.
 */
export async function shareToApp(dev, name, { megabytes = 0 } = {}) {
  const { sh } = dev;
  if (megabytes) sh(`dd if=/dev/urandom of=/sdcard/Download/${name} bs=1048576 count=${megabytes}`);
  else sh(`echo filex share ${name} > /sdcard/Download/${name}`);
  const sha256 = sh('sha256sum', `/sdcard/Download/${name}`).trim().split(/\s/)[0];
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
  sh('am', 'start', '-a', 'android.intent.action.SEND', '-d', uri, '-t', 'text/plain',
    '--eu', 'android.intent.extra.STREAM', uri, '--grant-read-uri-permission', '-n', `${APP}/.MainActivity`);
  return { sha256, done: () => sh('content', 'delete', '--uri', uri) };
}

/**
 * A filex server's HTTP API from this computer, for the half of a sign-in a
 * person does in the server's page: a browser session, the admin's new users,
 * the code the page hands back to the app. Passwords are never printed.
 */
export function serverApi(base) {
  const root = base.replace(/\/$/, '');
  async function call(method, path, { body, cookie } = {}) {
    const headers = { Accept: 'application/json' };
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    if (cookie) headers.Cookie = cookie;
    const res = await fetch(root + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    const text = await res.text();
    return { status: res.status, text, res };
  }
  return {
    call,
    async login(email, password) {
      const { status, text, res } = await call('POST', '/api/auth/login', { body: { email, password } });
      if (status !== 200) throw new Error(`sign-in as ${email}: HTTP ${status} ${text.slice(0, 200)}`);
      const cookie = res.headers.getSetCookie().map((c) => c.split(';')[0]).filter((c) => c.includes('=')).join('; ');
      if (!cookie) throw new Error(`sign-in as ${email} set no cookie`);
      return cookie;
    },
    async createUser(adminCookie, email, password) {
      const { status, text } = await call('POST', '/api/admin/users', {
        cookie: adminCookie, body: { email, display_name: email.split('@')[0], role: 'user', password },
      });
      if (status < 200 || status > 299) throw new Error(`create ${email}: HTTP ${status} ${text.slice(0, 200)}`);
    },
    /** The page's half of the desktop sign-in: the code for the app's state and challenge. */
    async complete(cookie, state, challenge, label) {
      const { status, text } = await call('POST', '/api/auth/desktop/complete', { cookie, body: { state, challenge, label } });
      if (status !== 200) throw new Error(`desktop/complete: HTTP ${status} ${text.slice(0, 200)}`);
      return JSON.parse(text).code;
    },
  };
}

/** The device tests' stand-in browser (android/app/src/androidTest, sh.brf.filex.device.TestBrowserActivity). */
export const TEST_BROWSER = 'sh.brf.filex.test';
const BROWSER_PREFIX = 'FILEX_TEST_BROWSER ';

/** The stand-in browser's page, once the app has opened it. */
export function testBrowserPage(dev, seconds = 30) {
  return dev.until('the test browser', (nodes) => nodes.find((n) => n.pkg === TEST_BROWSER && n.text.startsWith(BROWSER_PREFIX)), seconds);
}

/**
 * Signs in after "Add the account" was tapped, with the stand-in browser in
 * front: it shows the address the app opened, the server's half is done over
 * the API (what a person does in the server's page), and the code goes back to
 * the app the way the page sends it, as a filex://auth link. Returns when the
 * file view is there; `unlock` answers the device's lock when the new key is
 * sealed with it. `page` is the browser's page when the caller already waited
 * for it.
 */
export async function signInWithTestBrowser(dev, { api, email, password, unlock, page }) {
  const { sh, tap, until } = dev;
  page ??= await testBrowserPage(dev);
  const url = new URL(page.text.slice(BROWSER_PREFIX.length));
  const state = url.searchParams.get('desktop_state');
  const challenge = url.searchParams.get('desktop_challenge');
  if (!state || !challenge) throw new Error(`the app opened ${url.origin}${url.pathname} without a sign-in request`);
  const code = await api.complete(await api.login(email, password), state, challenge, url.searchParams.get('client') || 'filex Android');
  sh('am', 'start', '-a', 'android.intent.action.VIEW', '-d', `'filex://auth?state=${encodeURIComponent(state)}&code=${encodeURIComponent(code)}'`);
  await until('the file view after sign-in', byId('menu-button'), 60, async (all) => {
    if (unlock && all.some((n) => n.pkg !== APP && n.pkg !== TEST_BROWSER && /systemui/.test(n.pkg))) {
      await unlock();
      return;
    }
    const skip = all.find((n) => n.pkg === APP && /^(Skip tour|Turu atla)$/.test(n.text));
    if (skip) tap(skip);
  });
}
