// Copies the published explorer (@brftech/filex dist) into public/explorer/,
// byte for byte, the way the desktop app does (filex desktop/scripts/sync-web.mjs).
//
// ⚠ Not bundled through Vite on purpose. The package is already a finished
// build: re-bundling it makes it a different artifact from the one the web
// app, the desktop app and the embeds run, and Rollup trips over the
// package's optional runtime import of `monaco-editor` (marked
// @vite-ignore; the explorer falls back without it).
import { cp, readFile, rm, stat } from 'node:fs/promises';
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

console.log(`[copy-explorer] @brftech/filex ${version}: ${src} -> ${dest}`);
