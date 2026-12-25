import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import ts from 'typescript';
import { everyText, ownWords, source } from '../scripts/i18n-source.mjs';

const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');

function load(name, imports = {}, globals = {}) {
  const { outputText } = ts.transpileModule(read(`src/${name}.ts`), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const exports = {};
  const deps = { require: id => imports[id] ?? assert.fail(`Unexpected import: ${id}`), ...globals };
  new Function('exports', ...Object.keys(deps), outputText)(exports, ...Object.values(deps));
  return exports;
}

const shelf = () => {
  const kept = new Map();
  return { getItem: key => kept.get(key) ?? null, setItem: (key, value) => kept.set(key, value), removeItem: key => kept.delete(key) };
};
const strings = (...languages) => load('strings', { './own-texts': load('own-texts') }, { navigator: { language: languages[0], languages } });
const pack = load('pack-texts', { './own-words': load('own-words'), './strings': strings('en') });
const locale = (localStorage = shelf()) => load('locale', { './own-texts': load('own-texts'), './server-url': load('server-url'), './pack-texts': pack }, { localStorage });

const DE = { code: 'de', rtl: false };
const base = 'https://files.example.org/team';

/** A server with these answers; `null` is one that does not answer. */
function server(answers) {
  const asked = [];
  const request = async (url, init) => {
    const path = url.slice(base.length);
    asked.push({ path, key: init.headers.Authorization ?? '' });
    if (answers[path] === null) throw new TypeError('Failed to fetch');
    return answers[path] === undefined ? new Response('', { status: 404 }) : new Response(JSON.stringify(answers[path]));
  };
  return { asked, request };
}
const german = (locale, more = {}) => server({
  '/api/auth/me': { user: { locale } },
  '/api/public/branding': { ui_locales: [{ code: 'de', rtl: false }, { code: 'ar', rtl: true }] },
  '/api/files/capabilities': { default_locale: 'tr' },
  '/api/public/ui-locales/de': { strings: { 'drive.new': 'Neu', 'mobile.offline': 'Offline-Dateien', 'mobile.title': ' ' } },
  '/api/public/ui-locales/ar': { strings: { 'mobile.offline': 'ملفات بلا اتصال' } },
  ...more,
});

test('the account\'s language, else the phone\'s, else the server\'s default, else English', () => {
  const { chooseLocale } = locale();
  const at = (chosen, phone, packs = [], fallback = '') => chooseLocale(chosen, phone, { packs, fallback });
  assert.equal(at(['de'], ['tr-TR'], [DE]), 'de');
  assert.equal(at([''], ['de-AT', 'en-US'], [DE], 'tr'), 'de');
  assert.equal(at([''], ['tr-TR'], [DE], 'de'), 'tr');
  assert.equal(at([''], ['ja-JP'], [DE], 'de'), 'de');
  assert.equal(at([''], ['ja-JP'], [DE], 'nl'), 'en');
  assert.equal(at([''], []), 'en');
  // The account's language has no pack here any more.
  assert.equal(at(['de'], ['tr-TR']), 'tr');
  // A region: its own pack, its language's, the only one of that language.
  const br = { code: 'pt-br', rtl: false };
  assert.equal(at(['pt-BR'], [], [br, { code: 'pt', rtl: false }]), 'pt-br');
  assert.equal(at(['pt'], [], [br]), 'pt-br');
  // Picked just now, before the account knows; an old pick only where the account has none.
  assert.equal(at(['de', 'tr'], [], [DE]), 'de');
  assert.equal(at([undefined, '', 'de'], ['en'], [DE]), 'de');
});

test('an account without a language on a German phone gets the server\'s German, the app\'s own texts with it', async () => {
  const { readLanguage } = locale();
  const { asked, request } = german(null);
  assert.deepEqual(await readLanguage(base, 'key', ['de-DE'], {}, request), { ...DE, own: 'de', strings: { 'mobile.offline': 'Offline-Dateien' } });
  // The account's key goes to the account's own answer only.
  assert.deepEqual(asked.filter(one => one.key).map(one => one.path), ['/api/auth/me']);
  assert.equal((await readLanguage(base, 'key', ['en'], {}, german('ar').request)).rtl, true);
  assert.deepEqual(await readLanguage(base, 'key', ['de'], {}, german('tr').request), { code: 'tr', own: 'tr', rtl: false, strings: {} });
});

test('a server that did not answer changes nothing, one older than packs has none', async () => {
  const { readLanguage } = locale();
  for (const path of ['/api/auth/me', '/api/public/branding', '/api/public/ui-locales/de']) {
    assert.equal(await readLanguage(base, 'key', ['de'], {}, german('de', { [path]: null }).request), null, path);
  }
  const old = server({ '/api/auth/me': { user: {} } });
  assert.equal((await readLanguage(base, 'key', ['de', 'tr'], {}, old.request)).code, 'tr');
});

test('each account keeps its own language, and takes it along when it goes', () => {
  const place = shelf();
  const { keepLanguage, keptLanguage } = locale(place);
  const german = { ...DE, strings: { 'mobile.offline': 'Offline-Dateien' } };
  const arabic = { code: 'ar', rtl: true, strings: { 'mobile.offline': 'ملفات بلا اتصال' } };
  assert.equal(keptLanguage('a'), null);
  keepLanguage('a', german);
  keepLanguage('b', arabic);
  assert.deepEqual(locale(place).keptLanguage('a'), german);
  assert.deepEqual(locale(place).keptLanguage('b'), arabic);
  keepLanguage('a', null);
  assert.equal(keptLanguage('a'), null);
  assert.deepEqual(keptLanguage('b'), arabic);
  for (const bad of ['{"code":', '{"code":"d e"}', '7']) {
    place.setItem('filex.mobile.language|a', bad);
    assert.equal(keptLanguage('a'), null, bad);
  }
});

test('a phone without room for the texts goes on, and does not keep older ones instead', () => {
  const place = shelf();
  const { keepLanguage, keptLanguage } = locale(place);
  keepLanguage('a', { ...DE, strings: {} });
  place.setItem = () => { throw new DOMException('full', 'QuotaExceededError'); };
  keepLanguage('a', { code: 'ar', rtl: true, strings: {} });
  assert.equal(keptLanguage('a'), null);
});

test('the shell asks for the language of the account it opens, and drops it with the account', () => {
  const main = read('src/main.ts');
  const body = name => main.match(new RegExp(`function ${name}\\([^]*?\\n\\}`))?.[0] ?? assert.fail(name);
  assert.match(body('openExplorer'), /speakFor\(account\)/);
  assert.match(body('openSaved'), /speakFor\(account\)/);
  assert.match(body('startSignIn'), /leaveLanguage\(server\)/);
  assert.match(body('askToConnect'), /leaveLanguage\(link\.server\)/);
  assert.match(body('signOut'), /forgetAccount[^]*speakFor\(null\)[^]*keepLanguage\(keyOf\(account\), null\)/);
  // An answer that comes late is not used.
  for (const name of ['openLanguage', 'followPick']) assert.match(body(name), /turn = \+\+languageTurn[^]*await readLanguage[^]*turn !== languageTurn[^]*adopt/, name);
});

const taken = strings => pack.packTexts(strings);

test('a text without the names of the English one is not taken; "one file" may leave out the number', () => {
  assert.deepEqual(taken({
    'mobile.pinned': 'Alles gespeichert', 'mobile.uploading': 'Datei {of}', 'mobile.uploading_few': 'Datei {n}',
    'mobile.uploaded_one': 'Eine Datei hochgeladen', 'mobile.uploaded_few': 'Einige Dateien', 'mobile.uploaded': '{n} Dateien',
    'mobile.title_one': 'Verbinden', 'mobile.nothing': 'Nichts',
  }), { 'mobile.uploaded_one': 'Eine Datei hochgeladen', 'mobile.uploaded': '{n} Dateien' });
});

test('a text far longer than the English one is not taken, nor a pack far larger than the app', () => {
  const { en } = strings('en');
  const most = en.offline.length * 4 + 100;
  assert.deepEqual(Object.keys(taken({ 'mobile.offline': 'x'.repeat(most) })), ['mobile.offline']);
  assert.deepEqual(taken({ 'mobile.offline': 'x'.repeat(most + 1), 'mobile.ios.later': 'x'.repeat(1201) }), {});
  const many = Object.fromEntries(Array.from({ length: 200 }, (_, i) => [`mobile.android.k${i}`, 'x'.repeat(1000)]));
  assert.deepEqual(taken(many), {});
});

test('no pack says what a person agrees to', () => {
  const own = [...ownWords()];
  assert.ok(own.length > 40);
  assert.deepEqual(taken(Object.fromEntries(own.flatMap(key => [[key, 'OK'], [`${key}_one`, 'OK']]))), {});
  const catalogue = source();
  for (const key of own) assert.equal(key in catalogue.en || `${key}_one` in catalogue.en, false, key);
  // The buttons and texts of the questions, as the code asks them.
  const calls = ['main', 'offline'].flatMap(file => [...read(`src/${file}.ts`).matchAll(/\bask\((.*)/g)].map(m => m[1])).filter(call => call.includes('s.'));
  assert.ok(calls.length >= 9);
  for (const call of calls) {
    for (const [, key] of call.matchAll(/\bs\.(\w+)/g)) assert.ok(own.includes(`mobile.${key}`) || LEAVING.includes(key), `ask(${key}): put it in src/own-words.ts`);
  }
});
// Leaving the file view: nothing is agreed to.
const LEAVING = ['confirmSwitch', 'continueAnyway'];

test('the way to a question is in the pack\'s words, its answers are the app\'s own', () => {
  const words = strings('en');
  const strs = { 'mobile.menuSignOut': 'Abmelden', 'mobile.cancelStep': 'Abbrechen', 'mobile.signOut': 'Weiter', 'mobile.cancel': 'Ja' };
  words.speak({ ...DE, strings: pack.packTexts(strs) });
  assert.deepEqual([words.s.menuSignOut, words.s.cancelStep, words.s.signOut, words.s.cancel], ['Abmelden', 'Abbrechen', 'Abmelden', 'Abbrechen']);
  const key = id => read('index.html').match(new RegExp(`id="${id}"[^>]*>?[^>]*data-s="(\\w+)"`))?.[1];
  assert.deepEqual(['workspace-signout', 'scan-cancel', 'cancel'].map(key), ['menuSignOut', 'cancelStep', 'cancelStep']);
  // Under a question, and the button that removes the account at once.
  assert.deepEqual(['ask-no', 'consent-no', 'signout'].map(key), ['cancel', 'cancel', 'signOut']);
  const main = read('src/main.ts');
  assert.equal([...main.matchAll(/ask\(s\.confirmSignOut, s\.signOut, 'danger'\)/g)].length, 2);
  assert.doesNotMatch(main, /ask\([^)]*(menuSignOut|cancelStep)/);
});

test('the app has every text of its own in each language it has them in, with the same names', () => {
  const { OWN_LANGUAGES, ownTexts } = load('own-texts');
  const own = ownWords();
  const { en } = everyText();
  const keys = Object.keys(en).filter(key => own.has(key.replace(/_one$/, ''))).map(key => key.slice('mobile.'.length)).sort();
  const names = text => [...text.matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort();
  assert.deepEqual([...OWN_LANGUAGES], ['de', 'es', 'fr']);
  for (const code of OWN_LANGUAGES) {
    const texts = ownTexts(code);
    assert.deepEqual(Object.keys(texts).sort(), keys, code);
    for (const [key, text] of Object.entries(texts)) {
      assert.deepEqual(names(text), names(en[`mobile.${key}`]), `${code} ${key}`);
      assert.doesNotMatch(text, /[\u2013\u2014]/, `${code} ${key}`);
      if (!['android.live_insecure', 'ios.live_insecure'].includes(key)) assert.notEqual(text, en[`mobile.${key}`], `${code} ${key}`);
      // The native sides hold them to the same limit as a pack's.
      assert.ok(text.length <= en[`mobile.${key}`].length * 4 + 100, `${code} ${key}`);
    }
  }
  assert.equal(ownTexts('de-AT').signOut, 'Abmelden');
  for (const none of ['en', 'tr', 'ar', '', 'constructor']) assert.deepEqual({ ...ownTexts(none) }, {}, none);
});

test('a question is in the language of the account, else in the phone\'s, whatever the rest is in', () => {
  const words = strings('fr-FR', 'en-US');
  assert.equal(words.s.title, 'Connect to your filex');
  assert.equal(words.s.consentYes, 'Se connecter');
  assert.equal(words.ownNow()['android.unlock'], 'Déverrouiller filex');
  words.speak({ code: 'de-at', rtl: false, strings: {} });
  assert.equal(words.s.signOut, 'Abmelden');
  assert.equal(words.s.filesLeft(1), '1 Datei ist nur auf diesem Telefon und noch nicht auf dem Server. Sie wird übertragen, wenn Sie sich bei diesem Konto wieder anmelden, und an kein anderes Konto.');
  words.speak({ code: 'ar', rtl: true, strings: {} });
  assert.equal(words.s.signOut, 'Sign out');
  words.speak({ code: 'tr', rtl: false, strings: {} });
  assert.equal(words.s.signOut, 'Çıkış yap');
  assert.equal(strings('en-US', 'de-DE').s.signOut, 'Sign out');
  // The server has no German pack: the rest is English, and the reader is told which is which.
  words.speak({ code: 'en', own: 'de', rtl: false, strings: {} });
  assert.deepEqual([words.s.title, words.s.signOut, words.spokenCode(), words.ownLang()], ['Connect to your filex', 'Abmelden', 'en', 'de']);
  words.speak({ code: 'pl', own: 'tr', rtl: false, strings: {} });
  assert.deepEqual([words.s.signOut, words.ownLang()], ['Sign out', 'en']);
  words.speak({ code: 'tr', own: 'tr', rtl: false, strings: {} });
  assert.deepEqual([words.s.signOut, words.ownLang()], ['Çıkış yap', 'tr']);
  assert.equal(strings('ja-JP').s.signOut, 'Sign out');
  assert.match(read('src/main.ts'), /function adopt\([^]*?Object\.entries\(ownNow\(\)\)[^]*?setLanguage/);
});

test('without a pack of it on the server, a language the app has its questions in is still kept for them', async () => {
  const none = account => server({ '/api/auth/me': { user: { locale: account } }, '/api/public/branding': { ui_locales: [] }, '/api/files/capabilities': {} });
  const { readLanguage, keepLanguage, keptLanguage } = locale();
  const read1 = async (account, ...phone) => { const { code, own } = await readLanguage(base, 'key', phone, {}, none(account).request); return [code, own]; };
  assert.deepEqual(await read1('', 'de-DE', 'en-US'), ['en', 'de']);
  assert.deepEqual(await read1('fr', 'de-DE'), ['en', 'fr']);
  assert.deepEqual(await read1('en', 'de-DE'), ['en', 'en']);
  assert.deepEqual(await read1('', 'ja-JP'), ['en', 'en']);
  keepLanguage('a', { code: 'en', own: 'de', rtl: false, strings: {} });
  assert.equal(keptLanguage('a').own, 'de');
});

test('a new text that asks, warns or deletes is decided on: a pack\'s, or the app\'s own', () => {
  // Looked at, and a pack may say them: they report, or only leave a page.
  const reports = ['menuSignOut', 'confirmSwitch', 'unlockFailed', 'lockTurnedAway', 'lockRefused', 'lockNotSaved', 'setFilesLocked', 'connectUnsure', 'unavailable', 'serverUnreachable',
    'connectOld', 'connectUsed', 'connectExpired', 'connectRefused', 'connectMoved', 'connectSlow', 'connectBusy', 'connectUnreachable',
    'signedOutDone', 'signedOutTitle', 'signedOut', 'revokeUnsupported', 'revokeFailed', 'revokeSkipped', 'folderKeyLeft', 'backupKeyLeft', 'unpin', 'folderLocalGone', 'saveRefused',
    'setBackupHint', 'setBackupHintIos',
    'android.live_confirm', 'android.live_confirm_refresh', 'android.sync_deletes_title', 'android.sync_deletes_text', 'ios.live_confirm'].map(key => `mobile.${key}`);
  const own = ownWords();
  for (const [key, text] of Object.entries(everyText().en)) {
    const base = key.replace(/_one$/, '');
    if (!/\?|sign(ed|ing)? out|delete|remove|not encrypted|only if/i.test(text) && !/confirm|consent|connect[A-Z]|insecure|lock(?!al)|delete|remove|drop/i.test(base)) continue;
    assert.ok(own.has(base) || reports.includes(base), `${key} ("${text}"): a question or a warning a person acts on goes into src/own-words.ts; anything else into this test's list`);
  }
});

test('a language code that is none is left out, the others stay', async () => {
  const { readLanguage } = locale();
  const odd = german('', { '/api/public/branding': { ui_locales: [{ code: 'x y' }, { code: '' }, null, { code: 'de_DE_!' }, { code: 'DE' }] } });
  assert.equal((await readLanguage(base, 'key', ['de'], {}, odd.request)).code, 'de');
  assert.equal(pack.languageTag('pt_BR'), 'pt-br');
});

test('a name that reads the other way stays in one piece', () => {
  const words = strings('en');
  assert.equal(words.s.pinned('a.txt'), 'Saved a.txt for offline use');
  assert.equal(words.s.pinned('\u05d0.txt'), 'Saved \u2068\u05d0.txt\u2069 for offline use');
  // It cannot turn the text around it, nor end its piece early.
  assert.equal(words.s.pinned('a\u202etxt.\u2069exe'), 'Saved \u2068atxt.exe\u2069 for offline use');
  words.speak({ code: 'ar', rtl: true, strings: { 'mobile.pinned': 'حُفظ {name}', 'mobile.uploaded': 'رُفع {n}' } });
  assert.equal(words.s.pinned('a.txt'), 'حُفظ \u2068a.txt\u2069');
  assert.equal(words.s.uploaded(3), 'رُفع 3');
});

test('the app speaks a pack, and English where the pack has no text', () => {
  const words = strings('tr-TR');
  assert.equal(words.s.offline, 'Çevrimdışı dosyalar');
  words.speak({ ...DE, strings: {
    'mobile.offline': 'Offline-Dateien',
    'mobile.uploaded': '{n} Dateien hochgeladen', 'mobile.uploaded_one': '{n} Datei hochgeladen',
    'mobile.serverTooOld': 'Mindestens {minimum}, hier {release}',
  } });
  assert.equal(words.spokenCode(), 'de');
  assert.equal(words.s.offline, 'Offline-Dateien');
  assert.equal(words.s.uploaded(1), '1 Datei hochgeladen');
  assert.equal(words.s.uploaded(0), '0 Dateien hochgeladen');
  assert.equal(words.s.serverTooOld('0.1.0', '0.54.0'), 'Mindestens 0.54.0, hier 0.1.0');
  assert.equal(words.s.signOut, 'Abmelden');
  assert.equal(words.s.shareTitle(1), '1 file to upload');
  assert.equal(words.s.shareTitle(2), '2 files to upload');
  // A pack may word a built-in language its own way.
  words.speak({ code: 'tr', rtl: false, strings: { 'mobile.offline': 'Telefondaki dosyalar' } });
  assert.equal(words.s.offline, 'Telefondaki dosyalar');
  assert.equal(words.s.signOut, 'Çıkış yap');
  words.speak(null);
  assert.equal(words.s.offline, 'Çevrimdışı dosyalar');
});

test('every plural form of a language is used, whatever number the text is about', () => {
  const words = strings('en');
  words.speak({ code: 'pl', rtl: false, strings: {
    'mobile.uploading_one': 'plik {n} z {of}', 'mobile.uploading_few': 'pliki {n} z {of}', 'mobile.uploading_many': 'plików {n} z {of}',
  } });
  assert.equal(words.s.uploading(1, 1), 'plik 1 z 1');
  assert.equal(words.s.uploading(1, 3), 'pliki 1 z 3');
  assert.equal(words.s.uploading(1, 5), 'plików 1 z 5');
});

test('a name in a text is written as it is', () => {
  const { s } = strings('en');
  assert.match(s.pinned('{name} $& {n}'), /\{name\} \$& \{n\}/);
});

test('without a language, the first of the phone\'s that the app has', () => {
  assert.equal(strings('de-DE', 'tr-TR').spokenCode(), 'tr');
  assert.equal(strings('de-DE').spokenCode(), 'en');
});

test('English and Turkish name the same things, and both native sides know the call', () => {
  const { en, tr } = strings('en');
  const names = text => [...text.matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort();
  for (const [key, text] of Object.entries(tr)) if (!key.endsWith('_one')) assert.deepEqual(names(text), names(en[key]), key);
  for (const call of ['setLanguage', 'phoneLanguages']) {
    assert.match(read('android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java'), new RegExp(`@PluginMethod\\s+public void ${call}\\(`));
    assert.match(read('ios/App/App/FilexNativePlugin.swift'), new RegExp(`@objc func ${call}\\(`));
  }
});

test('a native answer that is lost is asked for again, and none at all does not hold the screen', async () => {
  const { askedAgain } = locale();
  const never = new Promise(() => {});
  let asked = 0;
  assert.equal(await askedAgain(() => (++asked === 1 ? never : Promise.resolve('de')), '', 4, 5), 'de');
  assert.equal(asked, 2);
  // Late, but it comes: the first answer counts.
  assert.equal(await askedAgain(() => new Promise(resolve => setTimeout(resolve, 12, 'late')), '', 4, 5), 'late');
  assert.equal(await askedAgain(() => never, 'none', 3, 5), 'none');
  assert.equal(await askedAgain(() => Promise.reject(new Error('no')), 'none', 3, 5), 'none');
});

test('no page text follows the phone past the account: one place reads the phone\'s languages', () => {
  for (const file of ['main', 'offline', 'settings', 'share', 'local-network', 'locale']) {
    assert.doesNotMatch(read(`src/${file}.ts`), /navigator\.language/, file);
  }
});

test('the native side says nothing in the phone\'s own language past Words', () => {
  const root = 'android/app/src/main/java/sh/brf/filex/';
  const files = readdirSync(new URL(`../${root}`, import.meta.url), { recursive: true }).filter(name => /\.(kt|java)$/.test(name) && name !== 'Words.kt');
  assert.ok(files.length > 20);
  for (const file of files) {
    const code = read(root + file.replaceAll('\\', '/'));
    // The app's name is the same everywhere; android.R is the system's own word.
    const left = [...code.matchAll(/\bget(?:Quantity)?(?:String|Text)\(\s*(?:(?:when|if)\b[^]{0,200}?)?((?<!android\.)\bR\.(?:string|plurals)\.\w+)/g)]
      .map(m => m[1]).filter(name => name !== 'R.string.app_name');
    assert.deepEqual(left, [], `${file}: Words.text(context, ...)`);
  }
});

test('the catalogue has every text of the three sides, in both languages', () => {
  const { en, tr, notes } = source();
  for (const key of ['mobile.offline', 'mobile.uploading_one', 'mobile.android.upload_done_text_one', 'mobile.ios.backup_title']) assert.ok(en[key], key);
  assert.equal(en['mobile.android.sync_progress_text'], '{done} of {total} · {sent} of {size}');
  assert.equal(tr['mobile.android.sync_conflict_text'].includes('\\'), false);
  // Read by Android from the manifest, in the phone's language.
  assert.equal('mobile.android.share_label' in en, false);
  assert.equal(en['mobile.android.files_opening'], 'Opening {name}');
  const names = text => [...text.matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort();
  for (const key of Object.keys(en)) {
    if (!key.endsWith('_one')) assert.ok(tr[key], `${key} has no Turkish`);
    if (tr[key]) assert.deepEqual(names(tr[key]), names(en[key]), key);
    assert.ok(Buffer.byteLength(key) <= 128 && Buffer.byteLength(en[key]) <= 4096, key);
  }
  for (const key of Object.keys(notes)) assert.ok(en[key], key);
  // The names in Android's texts are the ones the calls fill in.
  const kotlin = ['sync/SyncNotifier.kt', 'transfer/BackgroundNotifier.kt', 'transfer/UploadCenter.kt', 'sync/ServerFiles.kt'].map(file => read(`android/app/src/main/java/sh/brf/filex/${file}`)).join('');
  for (const [key, text] of Object.entries(en)) {
    if (key.startsWith('mobile.android.')) for (const name of names(text)) assert.ok(name === 'n' || kotlin.includes(`"${name}" to`), `${key}: {${name}}`);
  }
  for (const code of ['de', 'ar']) {
    for (const key of Object.keys(JSON.parse(read(`tests/fixtures/mobile-${code}.json`))).filter(key => key.startsWith('mobile.'))) {
      const plain = key.replace(/_(zero|one|two|few|many)$/, '');
      assert.ok(en[key] ?? en[plain] ?? ownWords().has(plain), `${code}: ${key}`);
    }
  }
});
