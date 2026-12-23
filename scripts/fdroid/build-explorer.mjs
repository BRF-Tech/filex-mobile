#!/usr/bin/env node
// Builds the explorer from filex's public source instead of taking the built
// files from npm (scripts/copy-explorer.mjs), for F-Droid, and compares both.
//
//   node scripts/fdroid/build-explorer.mjs --source DIR [--out DIR] [--compare DIR]
//
//   --source DIR   a checkout of https://github.com/BRF-Tech/filex at the tag
//                  v<version of @brftech/filex in package.json>. It writes
//                  node_modules and dist into it
//   --out DIR      where it goes, replaced (default node_modules/@brftech/filex/dist,
//                  in place of npm's files: `npm run build` then does the rest)
//   --compare DIR  the npm package's dist: exit 1 unless every file is the same
//
// The build is the one filex's release runs: pnpm at the version its
// package.json names, its lockfile, its own build scripts.
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { cpSync, existsSync, readdirSync, readFileSync, rmSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const { values: args } = parseArgs({ options: { source: { type: 'string' }, out: { type: 'string' }, compare: { type: 'string' } } });
const fail = (message) => { console.error(`[build-explorer] ${message}`); process.exit(1); };
if (!args.source) fail('usage: build-explorer.mjs --source DIR [--out DIR] [--compare DIR]');

const source = path.resolve(args.source);
const out = path.resolve(args.out ?? path.join(root, 'node_modules/@brftech/filex/dist'));
if (args.compare && path.resolve(args.compare) === out) fail('--compare needs another --out: it would compare the build with itself');
const json = (...p) => JSON.parse(readFileSync(path.join(...p), 'utf8'));

const wanted = json(root, 'package.json').dependencies['@brftech/filex'];
const found = json(source, 'packages/webcomponent/package.json').version;
if (found !== wanted) fail(`${source} is filex ${found}, package.json pins ${wanted}: check out v${wanted}`);

const pnpm = json(source, 'package.json').packageManager;
const run = (...a) => {
  console.log(`[build-explorer] ${pnpm} ${a.join(' ')}`);
  const { status } = spawnSync('npx', ['--yes', pnpm, ...a], { cwd: source, stdio: 'inherit', env: { ...process.env, CI: '1' } });
  if (status !== 0) fail(`${a[0]} failed`);
};
// `...` takes the packages it is built from as well (core, app-ui).
run('install', '--frozen-lockfile', '--filter', '@brftech/filex...');
run('--filter', '@brftech/filex...', 'build');

// No source maps, as in copy-explorer.mjs.
const files = (dir) => readdirSync(dir, { recursive: true, withFileTypes: true })
  .filter((f) => f.isFile() && !f.name.endsWith('.map'))
  .map((f) => path.relative(dir, path.join(f.parentPath, f.name)).replaceAll('\\', '/')).sort();
const sha = (dir, file) => createHash('sha256').update(readFileSync(path.join(dir, file))).digest('hex');

const dist = path.join(source, 'packages/webcomponent/dist');
if (!existsSync(path.join(dist, 'filex.js'))) fail(`${dist}/filex.js missing after the build`);
rmSync(out, { recursive: true, force: true });
cpSync(dist, out, { recursive: true, filter: (f) => !f.endsWith('.map') });
const built = files(out);
console.log(`[build-explorer] filex ${found}: ${built.length} files -> ${out}`);

if (args.compare) {
  const npm = path.resolve(args.compare);
  const published = files(npm);
  const all = [...new Set([...built, ...published])].sort();
  const differ = all.filter((f) => !built.includes(f) || !published.includes(f) || sha(out, f) !== sha(npm, f));
  for (const f of differ) {
    console.log(`  ${!built.includes(f) ? 'only on npm' : !published.includes(f) ? 'only in the build' : 'differs'}: ${f}`);
  }
  console.log(`[build-explorer] compared with ${npm}: ${all.length - differ.length} of ${all.length} files identical`);
  if (differ.length) process.exit(1);
}
