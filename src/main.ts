/**
 * The shell: a connect screen, the browser sign-in's waiting screen, and then
 * the shared `<filex-explorer>` filling the phone - the same element the web
 * app, the desktop app and every embed show.
 */
import { App } from '@capacitor/app';
import { Browser } from '@capacitor/browser';
import { forgetAccount, loadAccount, readToken, saveAccount, type Account } from './account';
import { initShare } from './share';
import {
  beginSignIn,
  exchangeCode,
  loadPending,
  openBrowser,
  parseAuthLink,
  savePending,
  type PendingSignIn,
} from './signin';
import { serverUrl } from './server-url';
import { s } from './strings';
import './style.css';

type FilexExplorerElement = HTMLElement & { config?: Record<string, unknown> };
type ExplorerModule = {
  loadLocales?: (opts: { base: string; timeoutMs?: number }) => Promise<unknown>;
};

const $ = <T extends HTMLElement = HTMLElement>(sel: string) => document.querySelector(sel) as T;
const EXPLORER_SOURCE_KEY = 'filex.mobile.explorerSource';

let pending: PendingSignIn | null = loadPending();
let explorerLoaded: Promise<unknown> | null = null;

function show(view: 'connect' | 'waiting' | 'explorer' | 'signedout'): void {
  for (const id of ['connect', 'waiting', 'signedout']) $(`#${id}`).hidden = id !== view;
  $('#shell').hidden = view === 'explorer';
  $('#fx').hidden = view !== 'explorer';
}

function sayError(where: string, err: unknown): void {
  const el = $(`#${where} [data-error]`);
  el.textContent = err ? `${s.failed}: ${String((err as Error)?.message ?? err)}` : '';
}

function fillStrings(): void {
  document.querySelectorAll<HTMLElement>('[data-s]').forEach((el) => {
    const v = (s as unknown as Record<string, unknown>)[el.dataset.s as string];
    if (typeof v === 'string') el.textContent = v;
  });
  $<HTMLInputElement>('#server').placeholder = s.serverPlaceholder;
  $<HTMLInputElement>('#server-ui').checked = localStorage.getItem(EXPLORER_SOURCE_KEY) === 'server';
}

/**
 * Loads `<filex-explorer>`. Default: the copy shipped inside this app (the
 * published @brftech/filex, copied unchanged into public/explorer/ by
 * scripts/copy-explorer.mjs). The experiment loads the one the connected
 * server serves at /embed/filex.js instead, which always matches that
 * server's version (docs/PLAN.md → "Which explorer the app runs").
 */
function loadExplorer(server: string): Promise<ExplorerModule> {
  if (explorerLoaded) return explorerLoaded as Promise<ExplorerModule>;
  const fromServer = localStorage.getItem(EXPLORER_SOURCE_KEY) === 'server';
  const url = fromServer
    ? serverUrl(server, '/embed/filex.js').toString()
    : new URL('./explorer/filex.js', document.baseURI).toString();
  explorerLoaded = import(/* @vite-ignore */ url);
  return explorerLoaded as Promise<ExplorerModule>;
}

/**
 * The storages this account sees, as the desktop app asks for them
 * (desktop/src/main.ts `remote:storages`). ⚠ The explorer does not find them
 * itself: without `storages` it opens an adapter called "brf", which a fresh
 * server does not have, and shows an empty folder (measured 2026-12-09). The
 * web app, the desktop app and this one each carry this step; it belongs in
 * the explorer (docs/PLAN.md → "Shared code to move into filex").
 */
async function listStorages(account: Account, token: string): Promise<Response | { name: string }[]> {
  const url = serverUrl(account.serverUrl, '/api/files/manager');
  url.searchParams.set('action', 'index');
  const res = await fetch(url.toString(), {
    headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
  });
  if (!res.ok) return res;
  const body = (await res.json()) as { storages?: string[] };
  return (body.storages ?? []).map((name) => ({ name }));
}

async function openExplorer(account: Account, token: string): Promise<void> {
  // The token is checked first so a revoked one lands on "signed out", not
  // on a file list that cannot load.
  let storages: Response | { name: string }[];
  try {
    storages = await listStorages(account, token);
  } catch (err) {
    show('connect');
    sayError('connect', err);
    return;
  }
  if (storages instanceof Response) {
    if (storages.status === 401 || storages.status === 403) {
      show('signedout');
      return;
    }
    show('connect');
    sayError('connect', new Error(`${account.serverUrl}: HTTP ${storages.status}`));
    return;
  }
  const mod = await loadExplorer(account.serverUrl);
  // Server-side language packs, with a limit, as the desktop app does.
  await mod.loadLocales?.({ base: account.serverUrl, timeoutMs: 10000 }).catch(() => undefined);
  const slot = $('#fx');
  slot.replaceChildren();
  const el = document.createElement('filex-explorer') as FilexExplorerElement;
  el.style.cssText = 'display:block;height:100%';
  // ⚠ config BEFORE the element is attached: attaching mounts it and the
  // first listing goes out with whatever config is there (webcomponent README).
  // The same choices as the desktop app (desktop/ui/app.html mountExplorer).
  el.config = {
    apiBase: account.serverUrl,
    auth: { kind: 'bearer', token },
    storages,
    multiStorageRoot: storages.length > 1,
    initialPath: storages.length === 1 ? `${storages[0].name}://` : undefined,
    pathPersist: 'none',
    trashVisible: true,
    theme: 'auto',
  };
  slot.append(el);
  show('explorer');
}

async function finish(state: string, code: string): Promise<void> {
  const p = pending ?? loadPending();
  if (!p) return;
  $('#waiting [data-busy]').textContent = s.signingIn;
  try {
    const { token, email } = await exchangeCode(p, state, code);
    pending = null;
    savePending(null);
    await Browser.close().catch(() => undefined);
    const account: Account = { serverUrl: p.serverUrl, email };
    const home = await saveAccount(account, token);
    $('#memory-note').hidden = home !== 'memory';
    await openExplorer(account, token);
  } catch (err) {
    // A refused code spends the attempt on the server; the waiting screen
    // stays, with "open the browser again" for a new one (desktop issue #36).
    sayError('waiting', err);
  } finally {
    $('#waiting [data-busy]').textContent = '';
  }
}

function wire(): void {
  $('#connect-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    sayError('connect', null);
    localStorage.setItem(EXPLORER_SOURCE_KEY, $<HTMLInputElement>('#server-ui').checked ? 'server' : 'bundled');
    try {
      pending = await beginSignIn($<HTMLInputElement>('#server').value);
      $('#waiting-server').textContent = pending.serverUrl;
      show('waiting');
    } catch (err) {
      sayError('connect', err);
    }
  });
  $('#code-form').addEventListener('submit', (ev) => {
    ev.preventDefault();
    const code = $<HTMLInputElement>('#code').value.trim();
    if (code && pending) void finish(pending.state, code);
  });
  $('#open-again').addEventListener('click', async () => {
    const server = pending?.serverUrl;
    if (!server) return show('connect');
    sayError('waiting', null);
    pending = await beginSignIn(server);
  });
  $('#cancel').addEventListener('click', () => {
    pending = null;
    savePending(null);
    show('connect');
  });
  $('#signin-again').addEventListener('click', async () => {
    const a = loadAccount();
    if (!a) return show('connect');
    pending = await beginSignIn(a.serverUrl);
    $('#waiting-server').textContent = pending.serverUrl;
    show('waiting');
  });
  $('#signout').addEventListener('click', async () => {
    const a = loadAccount();
    if (a) await forgetAccount(a);
    show('connect');
  });

  // filex://auth?state=…&code=… - the browser handing the code back.
  void App.addListener('appUrlOpen', ({ url }) => {
    const link = parseAuthLink(url);
    if (link) void finish(link.state, link.code);
  });
}

async function boot(): Promise<void> {
  fillStrings();
  wire();
  void initShare(() => $('#fx'));
  const account = loadAccount();
  const token = account ? await readToken(account) : null;
  if (account && token) return openExplorer(account, token);
  if (pending) {
    $('#waiting-server').textContent = pending.serverUrl;
    show('waiting');
    return;
  }
  show('connect');
}

void boot();
// For the PoC's measurements over chrome://inspect.
(window as unknown as { filexMobile: unknown }).filexMobile = { openBrowser };
