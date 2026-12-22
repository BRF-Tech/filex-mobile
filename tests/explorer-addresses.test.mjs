import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';

const at = (path) => new URL(`../${path}`, import.meta.url);
const files = readdirSync(at('node_modules/@brftech/filex/dist')).filter((f) => /\.(js|css)$/.test(f))
  .map((name) => ({ name, text: readFileSync(at(`node_modules/@brftech/filex/dist/${name}`), 'utf8') }));

test('the app ships the pdf.js worker of the version the explorer carries', () => {
  const { version } = JSON.parse(readFileSync(at('node_modules/pdfjs-dist/package.json'), 'utf8'));
  const pdf = files.filter((f) => /^pdf-/.test(f.name) && /as GlobalWorkerOptions\b/.test(f.text));
  assert.equal(pdf.length, 1);
  assert.ok(pdf[0].text.includes(`"${version}"`), `the explorer's pdf.js is not ${version}`);
});

test('the explorer names no public CDN but the one the app replaces', () => {
  const cdn = /https?:\/\/[a-z0-9.-]*(?:jsdelivr|unpkg|cdnjs|cloudflare|googleapis|gstatic|esm\.sh|skypack|bootstrapcdn|cdn\.)[^"'`\s)]*/g;
  const found = [...new Set(files.flatMap((f) => f.text.match(cdn) ?? []))];
  assert.deepEqual(found.map((u) => u.replace(/\$\{\w+\}/, 'V')), ['https://cdn.jsdelivr.net/npm/pdfjs-dist@V/legacy/build/pdf.worker.min.mjs']);
});
