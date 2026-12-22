// The store texts (docs/store/listing) fit the stores' limits, in characters as the stores count them.
import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';

const root = new URL('../docs/store/listing/', import.meta.url);
const limits = {
  android: { 'title.txt': 30, 'short_description.txt': 80, 'full_description.txt': 4000 },
  ios: { 'name.txt': 30, 'subtitle.txt': 30, 'keywords.txt': 100, 'promotional_text.txt': 170, 'description.txt': 4000 },
};

for (const [store, files] of Object.entries(limits)) {
  for (const locale of readdirSync(new URL(`${store}/`, root))) {
    test(`${store} ${locale} listing fits`, (t) => {
      assert.deepEqual(readdirSync(new URL(`${store}/${locale}/`, root)).sort(), Object.keys(files).sort());
      for (const [name, limit] of Object.entries(files)) {
        const text = readFileSync(new URL(`${store}/${locale}/${name}`, root), 'utf8').trim();
        t.diagnostic(`${name}: ${text.length}/${limit}`);
        assert.ok(text.length > 0 && text.length <= limit, `${name}: ${text.length} of ${limit}`);
      }
    });
  }
}
