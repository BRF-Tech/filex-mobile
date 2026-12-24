import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import ts from 'typescript';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const explorerDist = 'node_modules/@brftech/filex/dist';
const explorerCss = read(`${explorerDist}/style.css`);

function load(name, imports = {}) {
  const { outputText } = ts.transpileModule(read(`src/${name}.ts`), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const module = { exports: {} };
  new Function('module', 'exports', 'require', outputText)(module, module.exports, id => {
    if (id in imports) return imports[id];
    throw new Error(`unexpected import ${id}`);
  });
  return module.exports;
}

/** The explorer's tokens, as its stylesheet declares them: light on :root, dark on :root.dark. */
function explorerTokens(selector) {
  const blocks = [...explorerCss.matchAll(/([^{}]*)\{([^{}]*)\}/g)]
    .filter(([, sel]) => sel.split(',').map(s => s.trim()).includes(selector));
  assert.ok(blocks.some(([, , body]) => body.includes('--fe-bg:')), `no token block for ${selector}`);
  return Object.fromEntries(blocks.flatMap(([, , body]) => [...body.matchAll(/(--fe-[\w-]+):\s*([^;}]+)/g)])
    .map(([, name, value]) => [name, value.trim()]));
}

const hex = value => {
  const v = value.toLowerCase();
  return v.length === 4 ? `#${[...v.slice(1)].map(c => c + c).join('')}` : v;
};
function mix(a, b, share) {
  const parts = c => [1, 3, 5].map(i => parseInt(hex(c).slice(i, i + 2), 16));
  const [x, y] = [parts(a), parts(b)];
  return `#${x.map((v, i) => Math.round(v * share + y[i] * (1 - share)).toString(16).padStart(2, '0')).join('')}`;
}
const colors = path => Object.fromEntries(
  [...read(path).matchAll(/<color name="(\w+)">(#[0-9A-Fa-f]{6})<\/color>/g)].map(([, name, value]) => [name, value.toLowerCase()]),
);

test('the shell paints only with the explorer\'s tokens', () => {
  const css = read('src/style.css').replace(/\/\*[\s\S]*?\*\//g, '');
  // One literal is allowed: the explorer's own dialog backdrop, the same in every theme.
  const rest = css.replace('rgba(17, 24, 39, .55)', '');
  assert.doesNotMatch(rest, /#[0-9a-f]{3,8}\b/i);
  assert.doesNotMatch(rest, /\b(?:rgba?|hsla?|oklch|lab|lch)\(/i);
  assert.doesNotMatch(rest, /:\s*(?:white|black|gray|grey|red|blue|green|orange)\b/i);
  // Every token the shell reads is one the explorer declares.
  const light = explorerTokens(':root');
  const own = new Set(['--fe-overlay-top', '--fe-overlay-bottom']);
  for (const [, name] of css.matchAll(/var\((--fe-[\w-]+)/g)) {
    assert.ok(own.has(name) || name in light || explorerCss.includes(`${name}:`), `${name} is not an explorer token`);
  }
  // The explorer's stylesheet is what defines them, before the shell's.
  const html = read('index.html');
  assert.ok(html.indexOf('href="/explorer/style.css"') > -1 && html.indexOf('href="/explorer/style.css"') < html.indexOf('src="/src/main.ts"'));
});

test('Android\'s own screens use the explorer\'s token values, light and dark', () => {
  const pairs = {
    splash_background: '--fe-bg-elev', fx_bar: '--fe-bg-elev', fx_page: '--fe-bg', fx_border: '--fe-border',
    fx_text: '--fe-text', fx_text_muted: '--fe-text-muted', fx_primary: '--fe-primary', fx_danger: '--fe-danger',
  };
  for (const [path, selector] of [['android/app/src/main/res/values/colors.xml', ':root'], ['android/app/src/main/res/values-night/colors.xml', ':root.dark']]) {
    const tokens = { ...explorerTokens(':root'), ...explorerTokens(selector) };
    const native = colors(path);
    for (const [name, token] of Object.entries(pairs)) assert.equal(native[name], hex(tokens[token]), `${path} ${name} = ${token}`);
    // The "not encrypted" ink: --fe-warning into --fe-text, as .insecure mixes it.
    assert.equal(native.fx_warning_ink, mix(tokens['--fe-warning'], tokens['--fe-text'], 0.55), `${path} fx_warning_ink`);
  }
  assert.match(read('android/app/src/main/res/values/styles.xml'), /<item name="colorAccent">@color\/fx_primary<\/item>/);
});

test('the shell\'s class names are its own: none is one the explorer uses', () => {
  const css = read('src/style.css').replace(/\/\*[\s\S]*?\*\//g, '');
  const mine = new Set([...css.matchAll(/\.([a-z][\w-]*)/gi)].map(([, name]) => name).filter(name => !/^\d/.test(name)));
  const theirs = new Set();
  for (const [, name] of explorerCss.matchAll(/\.([a-z][\w-]*)/gi)) theirs.add(name);
  for (const file of readdirSync(new URL(`../${explorerDist}`, import.meta.url)).filter(f => f.endsWith('.js'))) {
    const js = read(`${explorerDist}/${file}`);
    for (const [, list] of js.matchAll(/class(?:Name)?(?::\s*|=)"([^"]+)"/g)) for (const name of list.split(/\s+/)) theirs.add(name);
  }
  const shared = [...mine].filter(name => theirs.has(name) && name !== 'dark');
  assert.deepEqual(shared, []);
});

test('the shell is light or dark as the explorer resolves it', () => {
  const theme = load('theme', { './native': { hasNative: () => false, FilexNative: {} } });
  assert.equal(theme.isDark('dark', false), true);
  assert.equal(theme.isDark('light', true), false);
  assert.equal(theme.isDark('auto', true), true);
  assert.equal(theme.isDark(null, false), false);
  const classes = names => ({ contains: name => names.includes(name) });
  assert.equal(theme.explorerMode(classes(['fe', 'fe--theme-dark'])), true);
  assert.equal(theme.explorerMode(classes(['fe', 'fe--theme-light'])), false);
  assert.equal(theme.explorerMode(classes(['fe'])), null);
  assert.equal(theme.hexOf('rgb(247, 248, 251)'), '#f7f8fb');
  assert.equal(theme.hexOf('rgba(0, 0, 0, 0)'), null);
  assert.equal(theme.hexOf('transparent'), null);
  // index.html settles it before the first frame, from the same key.
  assert.match(read('index.html'), /localStorage\.getItem\('filex\.thememode'\)/);
});

test('the page shows the launcher\'s mark, from the one drawing', () => {
  const svg = read('src/mark.svg');
  const { MARK_SVG } = load('icons', { './mark.svg?raw': { default: svg, __esModule: true } });
  for (const [, d] of svg.matchAll(/ d="([^"]+)"/g)) assert.ok(MARK_SVG.includes(d));
  assert.match(MARK_SVG, /^<svg [^>]*class="mark" viewBox="76 76 360 360"/);
  assert.match(MARK_SVG, /class="tile"[^>]*fill="var\(--fe-primary, #2f6ceb\)"/);
  // The images of the launcher and the start screens: scripts/make-icons.py --check, in CI.
  assert.match(read('scripts/make-icons.py'), /'src\/mark\.svg'/);
  assert.match(read('.github/workflows/android.yml'), /make-icons\.py --check/);
});

test('a lock that is not opened is said in words, and a locked account can still leave the phone', () => {
  const strings = read('src/strings.ts');
  for (const key of ['lockTurnedAway', 'lockRefused', 'removeWithoutUnlock', 'removeAnyway', 'lockNotSaved', 'signedOutTitle', 'unreachableTitle', 'retry', 'emptyPinsHint', 'or']) {
    assert.equal((strings.match(new RegExp(`\\b${key}: `, 'g')) ?? []).length, 2, key);
  }
  assert.match(strings, /removeAnyway: 'Yine de kaldır'/);
  assert.match(strings, /lockTurnedAway: 'Kilit açılmadı; hiçbir şey değişmedi\.'/);
  const main = read('src/main.ts');
  // The native error codes, never the system's English message, decide the words.
  assert.match(main, /function lockWords[\s\S]*?code === 'cancelled'\) return s\.lockTurnedAway/);
  assert.match(main, /async function signOutSaved[\s\S]*?catch \(err\) \{[\s\S]*?ask\(s\.removeWithoutUnlock, s\.removeAnyway, 'danger'\)\) return signOut\(account, null, 'invalidated'\)/);
  const plugin = read('android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java');
  assert.match(plugin, /turnedAway \? "cancelled" : "unavailable"|turnedAway\?"cancelled":"unavailable"/);
  assert.doesNotMatch(read('android/app/src/main/res/values-tr/strings.xml'), /doğrulayın/);
});

test('every control is at least 44px and the bars leave the system strips free', () => {
  const css = read('src/style.css');
  assert.match(css, /--touch: 44px/);
  for (const [, value] of css.matchAll(/min-height: (\d+)px/g)) assert.ok(Number(value) >= 44, `min-height ${value}px`);
  for (const where of ['#appbar', '#offline-sheet header', '#shell:not([hidden])']) {
    const rule = css.slice(css.indexOf(`${where} {`));
    assert.match(rule.slice(0, rule.indexOf('}')), /env\(safe-area-inset-top\)/, where);
  }
  assert.match(css, /--fe-overlay-top: env\(safe-area-inset-top, 0px\)/);
});
