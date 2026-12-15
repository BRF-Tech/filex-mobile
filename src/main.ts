/** Connect to the isolated site first. Pairing and the local explorer are the backup path. */
import { openLive } from './live';
import { App } from '@capacitor/app';
import { FilexNative, hasNative } from './native';
import { Capacitor } from '@capacitor/core';
import { mountOfflineTools, supportsPins } from './offline';
import { forgetAccount, listAccounts, loadAccount, readToken, saveAccount, selectAccount, type Account } from './account';
import { initShare } from './share';
import {
  beginSignIn,
  closeBrowser,
  openBrowser,
  exchangeCode,
  loadPending,
  parseAuthLink,
  savePending,
  type PendingSignIn,
} from './signin';
import { normalizeServerUrl, serverUrl } from './server-url';
import { checkServer, MINIMUM_SERVER, type ServerCheck } from './server-version';
import { s } from './strings';
import './style.css';

type FilexExplorerElement = HTMLElement & { config?: Record<string, unknown> };
type ExplorerModule = {
  loadLocales?: (opts: { base: string; timeoutMs?: number }) => Promise<unknown>;
};

const $ = <T extends HTMLElement = HTMLElement>(sel: string) => document.querySelector(sel) as T;
let exchanging = false;

let pending: PendingSignIn | null = loadPending();
let explorerLoaded: Promise<ExplorerModule> | null = null;

function show(view: 'connect' | 'waiting' | 'explorer' | 'signedout' | 'loading'): void {
  for (const id of ['connect', 'waiting', 'signedout', 'loading']) $(`#${id}`).hidden = id !== view;
  $('#shell').hidden = view === 'explorer';
  $('#workspace').hidden = view !== 'explorer';
  if (view === 'connect') renderAccounts();
}

function sayError(where: string, err: unknown): void {
  const el = $(`#${where} [data-error]`);
  el.textContent = err ? `${s.failed}: ${String((err as Error)?.message ?? err)}` : '';
}

/**
 * Why the app will not pair with or open this server, or null. An unreachable
 * server refuses pairing (the browser could not sign in either) but not a
 * saved account, whose offline files stay usable.
 */
function refusal(check: ServerCheck, pairing: boolean): string | null {
  switch (check.kind) {
    case 'old': return s.serverTooOld(check.release, MINIMUM_SERVER);
    case 'unknown': return s.serverUnknown(MINIMUM_SERVER);
    case 'unreachable': return pairing ? s.serverUnreachable : null;
    default: return null;
  }
}

function refuse(text: string): void {
  show('connect');
  $<HTMLDetailsElement>('#fallback').open = true;
  $('#connect [data-error]').textContent = text;
}

function fillStrings(): void {
  document.querySelectorAll<HTMLElement>('[data-s]').forEach((el) => {
    const v = (s as unknown as Record<string, unknown>)[el.dataset.s as string];
    if (typeof v === 'string') el.textContent = v;
  });
  $<HTMLInputElement>('#server').placeholder = s.serverPlaceholder;
  $('#biometric-choice').hidden = !hasNative();
  $('#live').hidden = $('#live-hint').hidden = !hasNative();
  $<HTMLDetailsElement>('#fallback').open = !hasNative();
  document.documentElement.lang = navigator.language.toLowerCase().startsWith('tr') ? 'tr' : 'en';
}

// Only the bundled module may execute in the Capacitor bridge context.
// Remote UI needs a separate native surface with its own short-lived session.
function loadExplorer(): Promise<ExplorerModule> {
  const url = new URL('./explorer/filex.js', document.baseURI).toString();
  return explorerLoaded ??= import(/* @vite-ignore */ url);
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
    signal: AbortSignal.timeout(15000),
    headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
  });
  if (!res.ok) return res;
  const body = (await res.json()) as { storages?: string[] };
  return (body.storages ?? []).map((name) => ({ name }));
}

async function openExplorer(account: Account, token: string): Promise<void> {
  // The server's release and the token are checked first, side by side: a
  // server below the floor is refused, a revoked token lands on "signed
  // out", not on a file list that cannot load.
  const [check, listed] = await Promise.all([
    checkServer(account.serverUrl),
    listStorages(account, token).then(
      (value) => ({ value }),
      (error: unknown) => ({ error }),
    ),
  ]);
  const refused = refusal(check, false);
  if (refused) return refuse(refused);
  let storages: Response | { name: string }[];
  try {
    if ('error' in listed) throw listed.error;
    storages = listed.value;
  } catch (err) {
    if (supportsPins()) {
      $('#switch-account').textContent = `${s.switchAccount} · ${account.email} · ${account.serverUrl}`;
      $('#fx').textContent = s.unreachable;
      mountOfflineTools($('#offline-tools'), account, token);
      show('explorer');
      return;
    }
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
  const mod = await loadExplorer();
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
  mountOfflineTools($('#offline-tools'), account, token, el);
  slot.append(el);
  $('#switch-account').textContent = `${s.switchAccount} · ${account.email} · ${account.serverUrl}`;
  show('explorer');
}

async function finish(state: string, code: string): Promise<void> {
  const p = loadPending();
  if (exchanging) return;
  if (!p) {
    if (pending) sayError('waiting', s.expired);
    return;
  }
  if (p.state !== state) return;
  pending = p;
  exchanging = true;
  show('loading');
  $('#loading').textContent = s.signingIn;
  try {
    const { token, email } = await exchangeCode(p, state, code);
    pending = null;
    savePending(null);
    await closeAuth().catch(() => undefined);
    const account: Account = { serverUrl: p.serverUrl, email, biometric: p.biometric };
    const home = await saveAccount(account, token);
    $('#memory-note').hidden = home !== 'memory';
    await openExplorer(account, token);
  } catch (err) {
    // A refused code spends the attempt on the server; the waiting screen
    // stays, with "open the browser again" for a new one (desktop issue #36).
    show(pending ? 'waiting' : 'connect');
    sayError(pending ? 'waiting' : 'connect', err);
  } finally {
    exchanging = false;
    $('#loading').textContent = s.loading;
  }
}

function renderAccounts(): void {
  const list = $('#accounts');
  list.replaceChildren();
  for (const account of listAccounts()) {
    const row = document.createElement('div');
    row.className = 'row';
    const open = document.createElement('button');
    open.type = 'button';
    open.textContent = `${account.email} · ${account.serverUrl}`;
    open.onclick = async () => {
      selectAccount(account);
      show('loading');
      try {
        const token = await readToken(account);
        if (!token) return show('signedout');
        await openExplorer(account, token);
      } catch (err) {
        show('connect');
        sayError('connect', err);
      }
    };
    const forget = document.createElement('button');
    forget.type = 'button';
    forget.textContent = s.forget;
    forget.onclick = async () => {
      if (!confirm(s.confirmForget)) return;
      await forgetAccount(account);
      renderAccounts();
    };
    row.append(open, forget);
    list.append(row);
  }
}

function closeAuth(): Promise<void> {
  return Capacitor.getPlatform() === 'ios' ? FilexNative.closeAuth() : closeBrowser();
}

async function startSignIn(server: string, biometric = false): Promise<void> {
  show('loading');
  sayError('waiting', null);
  $<HTMLInputElement>('#code').value = '';
  try {
    // Before the browser opens: a server below the floor is told plainly,
    // not after the person has signed in.
    const refused = refusal(await checkServer(normalizeServerUrl(server)), true);
    if (refused) {
      pending = null;
      savePending(null);
      return refuse(refused);
    }
    const request = await beginSignIn(server, biometric, Capacitor.getPlatform() === 'ios'
      ? (url) => FilexNative.openAuth({ url }) : openBrowser);
    // On iOS Browser.open may finish after the URL callback.
    if (exchanging || loadPending()?.state !== request.state) return;
    pending = request;
    $('#waiting-server').textContent = pending.serverUrl;
    show('waiting');
  } catch (err) {
    pending = null;
    savePending(null);
    show('connect');
    sayError('connect', err);
  }
}

function wire(): void {
  $('#switch-account').addEventListener('click', () => {
    if (!confirm(s.confirmSwitch)) return;
    $('#fx').replaceChildren();
    $('#offline-tools').replaceChildren();
    $('#switch-account').textContent = s.switchAccount;
    $('#memory-note').hidden = true;
    sayError('connect', null);
    show('connect');
  });
  $<HTMLFormElement>('#connect-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    sayError('connect', null);
    const server = $<HTMLInputElement>('#server').value;
    if (!hasNative() || ev.submitter === $('#pair')) {
      return startSignIn(server, $<HTMLInputElement>('#biometric').checked);
    }
    show('loading');
    const result = await openLive(server, options => FilexNative.openExplorer(options)).catch(() => 'unavailable' as const);
    show('connect');
    if (result !== 'shown') refuse(result === 'stopped' ? s.liveStopped : s.unavailable);
  });
  $('#code-form').addEventListener('submit', (ev) => {
    ev.preventDefault();
    const code = $<HTMLInputElement>('#code').value.trim();
    if (code && pending) void finish(pending.state, code);
  });
  $('#open-again').addEventListener('click', async () => {
    const server = pending?.serverUrl;
    if (!server) return show('connect');
    await startSignIn(server, pending?.biometric);
  });
  $('#cancel').addEventListener('click', () => {
    pending = null;
    savePending(null);
    void closeAuth().catch(() => undefined);
    show('connect');
  });
  $('#signin-again').addEventListener('click', async () => {
    const a = loadAccount();
    if (!a) return show('connect');
    await startSignIn(a.serverUrl, a.biometric);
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
  show('loading');
  wire();
  void initShare(() => $('#fx'));
  // An OS restart during sign-in must not restore the previously selected
  // account instead of completing the new account's pending request.
  if (pending) {
    const launch = await App.getLaunchUrl().catch(() => undefined);
    if (exchanging || !pending) return;
    const link = launch && parseAuthLink(launch.url);
    if (link && link.state === pending.state) return finish(link.state, link.code);
    $('#waiting-server').textContent = pending.serverUrl;
    show('waiting');
    return;
  }
  const account = loadAccount();
  // Do not unlock a saved fallback account just to visit its website.
  if (account) $<HTMLInputElement>('#server').value = account.serverUrl;
  show('connect');
  // The live site's renderer stopped and the app started over (Android): say why.
  if (hasNative()) {
    const notice = await FilexNative.takeLiveNotice().catch(() => ({ stopped: false }));
    if (notice.stopped) refuse(s.liveStopped);
  }
}

void boot().catch((err) => {
  show('connect');
  sayError('connect', err);
});
