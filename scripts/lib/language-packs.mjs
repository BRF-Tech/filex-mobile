// Language packs for the device tests: the published German one, pinned, with
// the app's own keys (mobile.*) the test adds, and a small Arabic one made
// here for a right-to-left language. Arabic is a test fixture only.
import { readFileSync } from 'node:fs';

const GERMAN = 'https://raw.githubusercontent.com/BRF-Tech/filex-lang-de/639a761bc1b28879bc4ad4430dfb4f9f1cecefa6/';
const fixture = (code) => JSON.parse(readFileSync(new URL(`../../tests/fixtures/mobile-${code}.json`, import.meta.url), 'utf8'));

async function published(path) {
  const res = await fetch(GERMAN + path, { signal: AbortSignal.timeout(60000) });
  if (!res.ok) throw new Error(`${path}: HTTP ${res.status}`);
  return res.json();
}

/** The published German pack (plus the app's keys, unless `plain`), and the English texts it translates. */
export async function germanPack({ plain = false } = {}) {
  const [manifest, english] = await Promise.all([published('filex-app.json'), published('catalogue/filex-catalogue-en.json')]);
  if (!plain) Object.assign(manifest.ui_locales.de, fixture('de'));
  return { manifest, english };
}

export function arabicPack() {
  return {
    manifest_version: 1,
    name: 'lang-ar-test',
    version: '1.0.0',
    label: { en: 'Arabic (test)' },
    description: { en: 'A few Arabic texts for the device tests.' },
    languages: ['en'],
    permissions: [],
    ui_locales: { ar: fixture('ar') },
  };
}

export async function installPack(root, cookie, manifest) {
  const form = new FormData();
  form.append('manifest', new Blob([JSON.stringify(manifest)], { type: 'application/json' }), 'filex-app.json');
  const res = await fetch(`${root}/api/admin/app-plugins`, { method: 'POST', headers: { Cookie: cookie }, body: form });
  const text = await res.text();
  if (!res.ok) throw new Error(`install ${manifest.name}: HTTP ${res.status} ${text.slice(0, 300)}`);
}
