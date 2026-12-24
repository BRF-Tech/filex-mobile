import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import ts from 'typescript';

// Android 17's local network permission: when the page asks (src/local-network.ts).
const read = path => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');

/** The gate on a phone where the person answers `allows` to Android. */
function phone({ needed, allows = true, native = true }) {
  const calls = [];
  const store = new Map();
  const { outputText } = ts.transpileModule(read('src/local-network.ts'), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  });
  const imports = {
    './native': {
      hasNative: () => native,
      FilexNative: {
        localNetwork: async ({ serverUrl, ask }) => {
          calls.push(`${ask ? 'ask' : 'look'} ${serverUrl}`);
          if (ask && allows) needed = false;
          return { allowed: !needed };
        },
      },
    },
    './server-url': { serverCandidates: input => { if (!input) throw new Error('no address'); return [`https://${input}`]; }, serverLabel: url => ({ text: url.replace('https://', '') }) },
    './strings': { s: { localNetworkWhy: server => `why ${server}`, localNetworkGoOn: 'go on' } },
  };
  const module = { exports: {} };
  new Function('module', 'exports', 'require', 'localStorage', outputText)(module, module.exports, id => imports[id], {
    getItem: key => store.get(key) ?? null, setItem: (key, value) => store.set(key, value),
  });
  return { ...module.exports, calls };
}

test('a server on the internet is never followed by a question', async () => {
  const { askToReach, askedBefore, calls } = phone({ needed: false });
  assert.equal(await askToReach('files.example.org', () => assert.fail('asked')), true);
  assert.deepEqual(calls, ['look https://files.example.org']);
  assert.equal(askedBefore(), false);
});

test('the reason comes before Android\'s question', async () => {
  const { askToReach, calls } = phone({ needed: true });
  const said = [];
  assert.equal(await askToReach('nas.home', async text => { said.push(text); assert.equal(calls.length, 1); return true; }), true);
  assert.deepEqual(said, ['why nas.home']);
  assert.deepEqual(calls, ['look https://nas.home', 'ask https://nas.home']);
});

test('a refusal is false, in the app\'s dialog and in Android\'s, and it is remembered', async () => {
  const no = phone({ needed: true });
  assert.equal(await no.askToReach('nas.home', async () => false), false);
  assert.deepEqual(no.calls, ['look https://nas.home']);
  assert.equal(no.askedBefore(), true);
  assert.equal(await phone({ needed: true, allows: false }).askToReach('nas.home', async () => true), false);
});

test('no native call, no address: the connection itself says what is wrong', async () => {
  assert.equal(await phone({ needed: true, native: false }).mayReach('nas.home'), true);
  assert.equal(await phone({ needed: true }).mayReach(''), true);
});

test('both languages name Android\'s permission, and both sides know the calls and the reason', () => {
  const strings = read('src/strings.ts');
  for (const key of ['localNetworkWhy', 'localNetworkGoOn', 'localNetworkRefused', 'localNetworkSettings', 'folderLocalNetwork', 'backupLocalNetwork']) {
    assert.equal((strings.match(new RegExp(`\\b${key}: `, 'g')) ?? []).length, 2, key);
  }
  const java = read('android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java');
  for (const call of ['localNetwork', 'openAppSettings']) assert.match(java, new RegExp(`@PluginMethod\\s+public void ${call}\\(`));
  assert.match(read('android/app/src/main/java/sh/brf/filex/LocalNetwork.kt'), /REASON = "local-network"/);
  assert.match(read('src/offline.ts'), /folder\.detail === 'local-network'/);
  assert.match(read('android/app/src/main/AndroidManifest.xml'), /android\.permission\.ACCESS_LOCAL_NETWORK/);
});
