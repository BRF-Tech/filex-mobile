// Copies the published explorer (@brftech/filex dist) into public/explorer/,
// byte for byte, the way the desktop app does (filex desktop/scripts/sync-web.mjs).
//
// ⚠ Not bundled through Vite on purpose. The package is already a finished
// build: re-bundling it makes it a different artifact from the one the web
// app, the desktop app and the embeds run, and Rollup trips over the
// package's optional runtime import of `monaco-editor` (marked
// @vite-ignore; the explorer falls back without it).
import { copyFile, cp, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const pkgDir = path.join(root, 'node_modules', '@brftech', 'filex');
const src = path.join(pkgDir, 'dist');
const dest = path.join(root, 'public', 'explorer');

try {
  const s = await stat(path.join(src, 'filex.js'));
  if (!s.isFile()) throw new Error('not a file');
} catch {
  console.error(`[copy-explorer] ${src}/filex.js missing - run npm install first`);
  process.exit(1);
}

const { version } = JSON.parse(await readFile(path.join(pkgDir, 'package.json'), 'utf8'));
await rm(dest, { recursive: true, force: true });
// Source maps are ~35 MB of debug data nobody reads inside a phone app.
await cp(src, dest, { recursive: true, filter: (f) => !f.endsWith('.map') });

// The pdf.js worker. The explorer fetches it from a public CDN unless its host
// has a copy, and the app talks to nobody but the filex server (PRIVACY.md).
// pdf.js refuses a worker of any version but its own, so a bump of the
// explorer that changes it stops the build here, not at somebody's PDF.
const chunks = [];
for (const name of await readdir(dest)) {
  if (/^pdf-.*\.js$/.test(name)) chunks.push({ name, text: await readFile(path.join(dest, name), 'utf8') });
}
const pdf = chunks.filter((c) => /as GlobalWorkerOptions\b/.test(c.text));
if (pdf.length !== 1) throw new Error(`[copy-explorer] expected the explorer's one pdf.js chunk, found ${pdf.length}`);
const pdfjsDir = path.join(root, 'node_modules', 'pdfjs-dist');
const { version: worker } = JSON.parse(await readFile(path.join(pdfjsDir, 'package.json'), 'utf8'));
if (!pdf[0].text.includes(`"${worker}"`)) {
  throw new Error(`[copy-explorer] the explorer's pdf.js is not ${worker}: install the pdfjs-dist version it was built with`);
}
await copyFile(path.join(pdfjsDir, 'legacy', 'build', 'pdf.worker.min.mjs'), path.join(dest, 'pdf.worker.min.mjs'));
// Named to pdf.js itself, not only in the explorer's config (pdfWorkerUrl):
// 0.73.2 does not hand the config's address to the PDF page of an app's own
// screen (signing), which would still go to the CDN.
await writeFile(path.join(dest, 'pdf-worker.js'), `import { GlobalWorkerOptions } from './${pdf[0].name}';
export const pdfWorkerUrl = new URL('./pdf.worker.min.mjs', import.meta.url).href;
GlobalWorkerOptions.workerSrc = pdfWorkerUrl;
`);
console.log(`[copy-explorer] @brftech/filex ${version}, pdf.js worker ${worker}: ${src} -> ${dest}`);
