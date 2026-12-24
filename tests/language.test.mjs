import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';
import { source } from '../scripts/i18n-source.mjs';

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
const locale = (localStorage = shelf()) => load('locale', { './server-url': load('server-url') }, { localStorage });
const strings = (...languages) => load('strings', {}, { navigator: { language: languages[0], languages } });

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
  assert.deepEqual(await readLanguage(base, 'key', ['de-DE'], {}, request), { ...DE, strings: { 'mobile.offline': 'Offline-Dateien' } });
  // The account's key goes to the account's own answer only.
  assert.deepEqual(asked.filter(one => one.key).map(one => one.path), ['/api/auth/me']);
  assert.equal((await readLanguage(base, 'key', ['en'], {}, german('ar').request)).rtl, true);
  assert.deepEqual(await readLanguage(base, 'key', ['de'], {}, german('tr').request), { code: 'tr', rtl: false, strings: {} });
});

test('a server that did not answer changes nothing, one older than packs has none', async () => {
  const { readLanguage } = locale();
  for (const path of ['/api/auth/me', '/api/public/branding', '/api/public/ui-locales/de']) {
    assert.equal(await readLanguage(base, 'key', ['de'], {}, german('de', { [path]: null }).request), null, path);
  }
  const old = server({ '/api/auth/me': { user: {} } });
  assert.equal((await readLanguage(base, 'key', ['de', 'tr'], {}, old.request)).code, 'tr');
});

test('the last language is kept, and only that', () => {
  const place = shelf();
  const { keepLanguage, keptLanguage } = locale(place);
  assert.equal(keptLanguage(), null);
  keepLanguage({ ...DE, strings: { 'mobile.offline': 'Offline-Dateien' } });
  assert.deepEqual(locale(place).keptLanguage(), { ...DE, strings: { 'mobile.offline': 'Offline-Dateien' } });
  keepLanguage(null);
  assert.equal(keptLanguage(), null);
  place.setItem('filex.mobile.language', '{"code":');
  assert.equal(keptLanguage(), null);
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
  assert.equal(words.s.signOut, 'Sign out');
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
  for (const [key, text] of Object.entries(tr)) assert.deepEqual(names(text), names(en[key]), key);
  for (const call of ['setLanguage', 'phoneLanguages']) {
    assert.match(read('android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java'), new RegExp(`@PluginMethod\\s+public void ${call}\\(`));
    assert.match(read('ios/App/App/FilexNativePlugin.swift'), new RegExp(`@objc func ${call}\\(`));
  }
});

test('no page text follows the phone past the account: one place reads the phone\'s languages', () => {
  for (const file of ['main', 'offline', 'settings', 'share', 'local-network', 'locale']) {
    assert.doesNotMatch(read(`src/${file}.ts`), /navigator\.language/, file);
  }
});

test('the native side says nothing in the phone\'s own language past Words', () => {
  const root = 'android/app/src/main/java/sh/brf/filex/';
  for (const file of ['FilexNativePlugin.java', 'LiveSite.java', 'LocalNetwork.kt', 'backup/BackupWork.kt', 'push/PushCenter.kt',
    'sync/SyncNotifier.kt', 'transfer/BackgroundNotifier.kt', 'transfer/UploadCenter.kt']) {
    const left = [...read(root + file).matchAll(/get(?:Quantity)?String\((R\.\w+\.\w+)/g)].map(m => m[1]).filter(name => name !== 'R.string.app_name');
    assert.deepEqual(left, [], file);
  }
});

test('the catalogue has every text of the three sides, in both languages', () => {
  const { en, tr, notes } = source();
  for (const key of ['mobile.offline', 'mobile.uploading_one', 'mobile.android.upload_done_text_one', 'mobile.ios.backup_title']) assert.ok(en[key], key);
  assert.equal(en['mobile.android.sync_progress_text'], '{done} of {total} · {sent} of {size}');
  assert.equal(tr['mobile.android.sync_conflict_text'].includes('\\'), false);
  // Read by Android from the manifest, in the phone's language.
  assert.equal('mobile.android.share_label' in en, false);
  const names = text => [...text.matchAll(/\{(\w+)\}/g)].map(m => m[1]).sort();
  for (const key of Object.keys(en)) {
    if (!key.endsWith('_one')) assert.ok(tr[key], `${key} has no Turkish`);
    if (tr[key]) assert.deepEqual(names(tr[key]), names(en[key]), key);
    assert.ok(Buffer.byteLength(key) <= 128 && Buffer.byteLength(en[key]) <= 4096, key);
  }
  for (const key of Object.keys(notes)) assert.ok(en[key], key);
  // The names in Android's texts are the ones the calls fill in.
  const kotlin = ['sync/SyncNotifier.kt', 'transfer/BackgroundNotifier.kt', 'transfer/UploadCenter.kt'].map(file => read(`android/app/src/main/java/sh/brf/filex/${file}`)).join('');
  for (const [key, text] of Object.entries(en)) {
    if (key.startsWith('mobile.android.')) for (const name of names(text)) assert.ok(name === 'n' || kotlin.includes(`"${name}" to`), `${key}: {${name}}`);
  }
  for (const code of ['de', 'ar']) {
    for (const key of Object.keys(JSON.parse(read(`tests/fixtures/mobile-${code}.json`))).filter(key => key.startsWith('mobile.'))) {
      assert.ok(en[key] ?? en[key.replace(/_(zero|one|two|few|many)$/, '')], `${code}: ${key}`);
    }
  }
});
