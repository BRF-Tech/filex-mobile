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
function loadExplorer(server: string): Promise<unknown> {
  if (explorerLoaded) return explorerLoaded;
  const fromServer = localStorage.getItem(EXPLORER_SOURCE_KEY) === 'server';
  const url = fromServer
    ? serverUrl(server, '/embed/filex.js').toString()
    : new URL('./explorer/filex.js', document.baseURI).toString();
  explorerLoaded = import(/* @vite-ignore */ url);
  return explorerLoaded;
}

async function openExplorer(account: Account, token: string): Promise<void> {
  // The token is checked first so a revoked one lands on "signed out", not
  // on a file list that cannot load.
  const me = await fetch(serverUrl(account.serverUrl, '/api/auth/me').toString(), {
    headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
  }).catch(() => null);
  if (me && (me.status === 401 || me.status === 403)) {
    show('signedout');
    return;
  }
  const el = $<FilexExplorerElement>('#fx');
  // ⚠ config BEFORE the element is registered: registering mounts it and the
  // first listing goes out with whatever config is there (webcomponent README).
  el.config = {
    apiBase: account.serverUrl,
    auth: { kind: 'bearer', token },
    theme: 'auto',
  };
  show('explorer');
  await loadExplorer(account.serverUrl);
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
