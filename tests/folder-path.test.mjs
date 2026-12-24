// The folder on screen, as the backup and the uploads need it (src/folder-path.ts).
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
const exports = {};
new Function('exports', ts.transpileModule(read('src/folder-path.ts'), {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
}).outputText)(exports);
const { storagePath } = exports;

test('the explorer\'s own form becomes the server\'s', () => {
  assert.equal(storagePath('Files', ['Files']), 'Files://');
  assert.equal(storagePath('Files/Photos', ['Files']), 'Files://Photos');
  assert.equal(storagePath('Work/Trips/2026', ['Files', 'Work']), 'Work://Trips/2026');
});

test('a path that has its storage is left alone, one without gets the only storage', () => {
  assert.equal(storagePath('Files://Photos/2026', ['Files']), 'Files://Photos/2026');
  assert.equal(storagePath('Photos/2026', ['Files']), 'Files://Photos/2026');
});

test('the list of storages is no folder', () => {
  assert.equal(storagePath('', ['Files', 'Work']), '');
  assert.equal(storagePath('Recent', ['Files', 'Work']), '');
});

test('the app keeps the folder in that form', () => {
  assert.match(read('src/main.ts'), /folder = storagePath\(said\.path, /);
});
