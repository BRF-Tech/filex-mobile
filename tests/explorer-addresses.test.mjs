import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';

const at = (path) => new URL(`../${path}`, import.meta.url);
const files = readdirSync(at('node_modules/@brftech/filex/dist')).filter((f) => /\.(js|css)$/.test(f))
  .map((name) => ({ name, text: readFileSync(at(`node_modules/@brftech/filex/dist/${name}`), 'utf8') }));

test('the explorer brings what its previews load', () => {
  // The parts it names beside itself (new URL('./…', import.meta.url)): pdf.js's worker, the decoders of a 3D model.
  const named = new Set(files.flatMap((f) => [...f.text.matchAll(/new URL\("\.\/([^"]+)", import\.meta\.url\)/g)].map((m) => m[1])));
  const there = new Set(readdirSync(at('node_modules/@brftech/filex/dist')));
  assert.deepEqual([...named].filter((n) => !there.has(n)), []);
  for (const part of [/^pdfWorker-.*\.js$/, /^dracoDecoder-.*\.wasm$/, /^basisTranscoder-.*\.wasm$/, /^lottieLoader-.*\.js$/]) {
    assert.ok([...named].some((n) => part.test(n)), `no ${part}`);
  }
});

test('the explorer names no public CDN', () => {
  const cdn = /https?:\/\/[a-z0-9.-]*(?:jsdelivr|unpkg|cdnjs|cloudflare|googleapis|gstatic|esm\.sh|skypack|bootstrapcdn|cdn\.)[^"'`\s)]*/g;
  assert.deepEqual([...new Set(files.flatMap((f) => f.text.match(cdn) ?? []))], []);
});
