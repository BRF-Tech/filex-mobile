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

export function device(serial, adbPath) {
  const ADB = adbPath || process.env.ADB || 'adb';
  function adb(...rest) {
    const r = spawnSync(ADB, ['-s', serial, ...rest], { encoding: 'buffer', maxBuffer: 64 << 20 });
    if (r.error) throw r.error;
    return { code: r.status, out: r.stdout.toString('utf8'), raw: r.stdout, err: r.stderr.toString('utf8') };
  }
  const sh = (...rest) => adb('shell', ...rest).out;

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

  /** The window in front, as the window manager names it ("sh.brf.filex/sh.brf.filex.MainActivity"). */
  const focus = () => (sh('dumpsys', 'window').match(/mCurrentFocus=Window\{\S+ \S+ ([^}\s]+)\}/) || [])[1] ?? '';

  const screenshot = () => adb('exec-out', 'screencap', '-p').raw;

  return { adb, sh, screen, tap, longPress, keyboardDown, type, fill, until, focus, screenshot };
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
