import { test, after } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'vite';

const vite = await createServer({ configFile: false, optimizeDeps: { noDiscovery: true }, server: { middlewareMode: true, hmr: false }, appType: 'custom' });
const { destination, destinationOf, findNotification } = await vite.ssrLoadModule('/src/notification.ts');
after(() => vite.close());

test('a notification leads where the explorer\'s own bell leads', () => {
  assert.deepEqual(destination({ kind: 'file', storage: 'Files', path: '/Docs/a.txt' }), { kind: 'folder', storage: 'Files', folder: 'Docs', select: 'Files://Docs/a.txt' });
  assert.deepEqual(destination({ kind: 'file', storage: 'Files', path: 'a.txt' }), { kind: 'folder', storage: 'Files', folder: '', select: 'Files://a.txt' });
  assert.deepEqual(destination({ kind: 'dir', storage: 'Files', path: 'Docs/' }), { kind: 'folder', storage: 'Files', folder: 'Docs' });
  assert.deepEqual(destination({ kind: 'trash' }), { kind: 'trash' });
  assert.deepEqual(destination({ kind: 'share', id: 'tok' }), { kind: 'share', token: 'tok' });
  assert.deepEqual(destination({ kind: 'app', open: { plugin: 'sign', view: 'inbox' } }), { kind: 'app', plugin: 'sign', view: 'inbox' });
  assert.deepEqual(
    destination({ kind: 'file', storage: 'Files', path: 'c.pdf', open: { plugin: 'sign', action: 'sign' } }),
    { kind: 'folder', storage: 'Files', folder: '', select: 'Files://c.pdf', open: { plugin: 'sign', action: 'sign' } },
  );
  for (const nowhere of [null, undefined, {}, { kind: 'none' }, { kind: 'file', path: 'a' }, { kind: 'app', open: { plugin: 'x' } }, { kind: 'share' }]) {
    assert.deepEqual(destination(nowhere), { kind: 'none' });
  }
  assert.deepEqual(destinationOf('Files://Docs/a.txt'), { kind: 'folder', storage: 'Files', folder: 'Docs', select: 'Files://Docs/a.txt' });
  assert.deepEqual(destinationOf(''), { kind: 'none' });
});

test('the tapped notification is found on its own server and marked read', async (t) => {
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([init?.method ?? 'GET', String(url), init?.headers?.Authorization]);
    return Response.json({ items: [{ id: 6 }, { id: 7, target: { kind: 'dir', storage: 'Files', path: 'Docs' } }] });
  });
  assert.deepEqual(await findNotification('https://files.example.org/team', 'fx', 7), { kind: 'folder', storage: 'Files', folder: 'Docs' });
  assert.deepEqual(calls, [
    ['GET', 'https://files.example.org/team/api/notifications?limit=100', 'Bearer fx'],
    ['POST', 'https://files.example.org/team/api/notifications/7/read', 'Bearer fx'],
  ]);
  assert.deepEqual(await findNotification('https://files.example.org', 'fx', 99), { kind: 'none' });
});
