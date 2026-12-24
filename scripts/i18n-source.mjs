#!/usr/bin/env node
// Every text of the app a language pack can translate, for filex's own
// catalogue (`web/src/locales/mobile.json` there, which a pack is written against):
//
//   node scripts/i18n-source.mjs > ../filex/web/src/locales/mobile.json
//
//   mobile.<key>           the page's, src/strings.ts
//   mobile.android.<name>  Android's own, res/values/strings.xml
//   mobile.ios.<key>       iOS's own, the AppGroup.say calls
//
// Without the texts no pack may change (src/own-words.ts).
//
// {en, tr, notes}: `{name}` is filled in, `<key>_one` is a plural form, and a
// note is for the translator. Run it again after a text changes.
import { readFileSync, readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const root = new URL('../', import.meta.url);
const read = (path) => readFileSync(new URL(path, root), 'utf8');
/** The value of a quoted literal, as its own language reads it (all of them write escapes as JSON does). */
const unquote = (text) => JSON.parse(`"${text.replace(/\\'/g, "'").replace(/\\u\{([0-9a-f]+)\}/gi, (_, hex) => String.fromCodePoint(parseInt(hex, 16)))}"`);

function page(out) {
  const [, en, tr] = read('src/strings.ts').split(/^export const (?:en|tr)\b.*= \{$/m);
  for (const [lang, text] of [['en', en], ['tr', tr]]) {
    let note = '';
    for (const line of text.slice(0, text.search(/^\}/m)).split('\n')) {
      const said = line.match(/^ {2}\/\/ i18n: (.+)$/);
      const entry = line.match(/^ {2}(\w+): '((?:[^'\\]|\\.)*)',$/);
      if (said) note = said[1];
      else if (entry) {
        const key = `mobile.${entry[1]}`;
        out[lang][key] = unquote(entry[2].replace(/"/g, '\\"'));
        if (note) out.notes[key] = note;
        note = '';
      } else if (line.trim()) throw new Error(`src/strings.ts: cannot read "${line}"`);
    }
  }
}

function android(out) {
  // What Android reads from the manifest itself stays in the phone's language.
  const manifest = read('android/app/src/main/AndroidManifest.xml');
  const plain = (xml) => xml.replace(/<xliff:g id="(\w+)">[^<]*<\/xliff:g>/g, '{$1}').trim()
    .replace(/^"|"$/g, '').replace(/\\(['"])/g, '$1')
    .replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');
  for (const [lang, folder] of [['en', 'values'], ['tr', 'values-tr']]) {
    const xml = read(`android/app/src/main/res/${folder}/strings.xml`);
    for (const [, name, rest, text] of xml.matchAll(/<string name="(\w+)"([^>]*)>([\s\S]*?)<\/string>/g)) {
      if (rest.includes('translatable="false"') || name === 'app_name' || manifest.includes(`@string/${name}"`)) continue;
      out[lang][`mobile.android.${name}`] = plain(text);
    }
    for (const [, name, items] of xml.matchAll(/<plurals name="(\w+)">([\s\S]*?)<\/plurals>/g)) {
      for (const [, form, text] of items.matchAll(/<item quantity="(\w+)">([\s\S]*?)<\/item>/g)) {
        out[lang][`mobile.android.${name}${form === 'other' ? '' : `_${form}`}`] = plain(text);
      }
    }
  }
}

function ios(out) {
  for (const folder of ['App', 'Files', 'Notify', 'PhotoBackup', 'Share', 'Shared']) {
    for (const file of readdirSync(new URL(`ios/App/${folder}/`, root)).filter((name) => name.endsWith('.swift')).sort()) {
      const swift = read(`ios/App/${folder}/${file}`);
      const calls = [...swift.matchAll(/AppGroup\.say\(\s*"(\w+)",\s*"((?:[^"\\]|\\.)*)",\s*"((?:[^"\\]|\\.)*)"/g)];
      if (calls.length !== [...swift.matchAll(/AppGroup\.say\(/g)].length) throw new Error(`${file}: an AppGroup.say without its key and both texts`);
      for (const [, name, en, tr] of calls) {
        const key = `mobile.ios.${name}`;
        if (key in out.en && (out.en[key] !== unquote(en) || out.tr[key] !== unquote(tr))) throw new Error(`${file}: ${name} is another text elsewhere`);
        out.en[key] = unquote(en);
        out.tr[key] = unquote(tr);
      }
    }
  }
}

/** The keys no pack may change, as "mobile.<key>". */
export function ownWords() {
  return new Set([...read('src/own-words.ts').split('new Set([')[1].matchAll(/'([\w.]+)'/g)].map((m) => `mobile.${m[1]}`));
}

/** Every text of the three sides, the ones no pack may change among them. */
export function everyText() {
  const out = { en: {}, tr: {}, notes: {} };
  page(out);
  android(out);
  ios(out);
  for (const [key, text] of [...Object.entries(out.en), ...Object.entries(out.tr)]) {
    if (/%(\d+\$)?[sd@]/.test(text)) throw new Error(`${key}: "${text}" has a value without a name (<xliff:g id="...">)`);
  }
  return out;
}

export function source() {
  const out = everyText();
  const own = ownWords();
  for (const key of own) if (!(key in out.en)) throw new Error(`src/own-words.ts: there is no ${key}`);
  for (const table of Object.values(out)) {
    for (const key of Object.keys(table)) if (own.has(key.replace(/_one$/, ''))) delete table[key];
  }
  return out;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) console.log(JSON.stringify(source(), null, 2));
