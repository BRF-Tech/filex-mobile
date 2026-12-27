/** Connect to the isolated site first. Pairing and the local explorer are the backup path. */
import { openLive } from './live';
import { App } from '@capacitor/app';
import { Capacitor } from '@capacitor/core';
import { FilexNative, hasNative, type OpenedNotification, type UploadState } from './native';
import { mountSettings } from './settings';
import { destinationOf, findNotification } from './notification';
import { icon, iconButton, placeIcons } from './icons';
import { mountOfflineTools, supportsFolders, supportsPins, leftBehind, shortEmail, uploadWords, waitingWords, type OfflineTools } from './offline';
import { forgetAccount, keyOf, listAccounts, loadAccount, readToken, saveAccount, selectAccount, type Account } from './account';
import { askedAgain, keepLanguage, keptLanguage, readLanguage } from './locale';
import { revokeToken } from './revoke';
import { baseName, installSavePicker } from './save';
import { initShare, sayShareAgain } from './share';
import {
  beginSignIn,
  closeBrowser,
  openBrowser,
  exchangeCode,
  loadPending,
  parseAuthLink,
  s256,
  savePending,
  type PendingSignIn,
} from './signin';
import { claim, collect, confirmOrEnd, ConnectError, leave, parseConnectLink, shownEmail, type Claimed, type ConnectLink } from './qr-connect';
import { CameraError, scan } from './qr-scan';
import { storagePath } from './folder-path';
import { startUploadWith } from './host-upload';
import { keyEnded, oneAtATime, watchRefusals } from './key-check';
import { askedBefore, askToReach, mayReach } from './local-network';
import { isPlainHttp, serverLabel, serverUrl } from './server-url';
import { checkServer, MINIMUM_SERVER, reachServer, type ServerCheck } from './server-version';
import { OWN_WORDS } from './own-words';
import { ownLang, ownNow, phoneLanguages, s, speak, spokenCode, type Language } from './strings';
import { adoptExplorerTheme, followSystemTheme, syncBars } from './theme';
import './style.css';

/** `<filex-explorer>` and the methods a host calls on it (filex 0.70 and later). */
export type FilexExplorerElement = HTMLElement & {
  config?: Record<string, unknown>;
  /** Closes the explorer's dialog, menu or drawer in front; false when nothing was open. */
  closeTopLayer?: () => boolean;
  canGoUp?: () => boolean;
  goUp?: () => Promise<boolean>;
  uploadFiles?: (files: File[], path?: string) => Promise<boolean>;
  /** Goes to a notification's place (src/notification.ts); false when it leads nowhere here. */
  revealNotification?: (dest: unknown) => Promise<boolean>;
  /** Reads the folder on screen again. */
  reload?: () => Promise<unknown>;
};
type ExplorerModule = {
  loadLocales?: (opts: { base: string; timeoutMs?: number }) => Promise<unknown>;
};

const $ = <T extends HTMLElement = HTMLElement>(sel: string) => document.querySelector(sel) as T;
let exchanging = false;

let pending: PendingSignIn | null = loadPending();
let explorerLoaded: Promise<ExplorerModule> | null = null;
/** The folder on screen, as "storage://path" (src/folder-path.ts); '' on the list of storages. */
let folder = '';
interface Workspace {
  account: Account;
  token: string;
  tools: OfflineTools;
  /** What the explorer and the tools read the key from, at each request. */
  key: { kind: 'bearer'; token: string };
}
/** The account the file view is open on, with its key; null outside the file view. */
let current: Workspace | null = null;
/**
 * A file view whose key the server ended while it was open. It waits behind
 * the other screens, with an unsaved text say, and goes on when the same
 * account signs in again.
 */
let paused: Workspace | null = null;
/** The saved account the lock screen opens when no file view is behind it (after a restart). */
let lockedFor: Account | null = null;

type View = 'connect' | 'scan' | 'consent' | 'waiting' | 'explorer' | 'signedout' | 'loading' | 'locked';
let view: View = 'loading';

function show(next: View): void {
  // What the last screen had in hand goes with it: a field's focus or a
  // selected address would keep the keyboard or the system's copy bar over
  // the next screen.
  if (next !== view) {
    if (document.activeElement instanceof HTMLElement && document.activeElement !== document.body) document.activeElement.blur();
    window.getSelection()?.removeAllRanges();
  }
  view = next;
  if (next !== 'scan') scanning?.abort();
  for (const id of ['connect', 'scan', 'consent', 'waiting', 'signedout', 'loading', 'locked']) $(`#${id}`).hidden = id !== next;
  $('#shell').hidden = next === 'explorer';
  $('#shell').dataset.view = next;
  // Locked keeps the file view (and its transfers) alive behind the lock screen.
  $('#workspace').hidden = next !== 'explorer';
  if (next !== 'explorer') {
    closeMenu();
    $('#offline-sheet').hidden = true;
    settings.close();
  }
  if (next === 'connect') renderAccounts();
  syncBars();
}

/** Under the address field: a typed http:// address says what it means before anything is sent. */
function updateInsecureNote(): void {
  $('#insecure-note').hidden = !isPlainHttp($<HTMLInputElement>('#server').value);
}

/** A new address: the last address's error no longer applies to it. */
function addressChanged(): void {
  updateInsecureNote();
  sayError('connect', null);
}

/** "Connection not encrypted", for an http account's line. */
function insecureMark(): HTMLElement {
  const mark = document.createElement('span');
  mark.className = 'insecure';
  mark.textContent = s.insecure;
  mark.lang = ownLang();
  return mark;
}

function setAppBar(account: Account | null): void {
  $('#appbar-email').textContent = account?.email ?? '';
  const line = $('#appbar-server');
  line.replaceChildren();
  if (!account) return;
  const label = serverLabel(account.serverUrl);
  // The mark goes first: a long address is cut at its end, never the warning.
  // It says http by itself, and there is little room beside it.
  if (label.insecure) line.append(insecureMark());
  line.append(label.text.replace(/^http:\/\//i, ''));
}

function openMenu(): void {
  $('#app-menu').hidden = false;
  $('#menu-button').setAttribute('aria-expanded', 'true');
  $('#app-menu').querySelector<HTMLElement>('[role="menuitem"]:not([hidden])')?.focus();
}

function closeMenu(): void {
  $('#app-menu').hidden = true;
  $('#menu-button').setAttribute('aria-expanded', 'false');
}

/**
 * A question with two answers, in the app's language and look (the
 * WebView's own confirm() shows English buttons on a Turkish phone). Back
 * answers no.
 */
let answer: ((yes: boolean | 'other') => void) | null = null;
/** `lang`: of the text and its yes; the app's own words, unless it is a pack's. */
async function ask(text: string, yes: string, tone: 'primary' | 'danger' = 'primary', lang = ownLang()): Promise<boolean> {
  return (await askOr(text, yes, null, tone, lang)) === true;
}

/** The same with a second way to say yes, which deletes (`other`). */
function askOr(text: string, yes: string, other: string | null, tone: 'primary' | 'danger' = 'primary', lang = ownLang()): Promise<boolean | 'other'> {
  answer?.(false);
  $('#ask-other').hidden = other === null;
  $('#ask-other').textContent = other ?? '';
  $('#ask-other').lang = lang;
  $('#ask-text').textContent = text;
  $('#ask-text').lang = $('#ask-yes').lang = lang;
  $('#ask-yes').textContent = yes;
  $('#ask-yes').className = tone;
  $('#ask').hidden = false;
  $('#ask-no').focus();
  return new Promise((resolve) => {
    answer = (value) => {
      answer = null;
      $('#ask').hidden = true;
      resolve(value);
    };
  });
}

/** Backup, sync and notifications (src/settings.ts), over the file view as the offline files are. */
const settings = mountSettings({
  account: () => (current ? keyOf(current.account) : null),
  folder: () => folder,
  ask,
});

/** The offline files over the file view; Back or the close button leaves it. */
function showSheet(): void {
  closeMenu();
  $('#offline-sheet').hidden = false;
  $('#offline-close').focus();
}

/** A sentence for the Connect screen that is not an error (a finished sign-out). */
function note(text: string): void {
  const el = $('#connect-note');
  el.textContent = text;
  el.hidden = !text;
}

function errorCode(err: unknown): string | undefined {
  const c = (err as { code?: unknown } | null)?.code;
  return typeof c === 'string' ? c : undefined;
}

/**
 * The saved sign-in cannot be used: the server refused its key (`refused`),
 * or the phone's biometrics or screen lock changed and Android voided the
 * key that sealed it (`invalidated`; the server still accepts the key).
 */
let signedOutWhy: 'refused' | 'invalidated' = 'refused';

function signedOut(why: 'refused' | 'invalidated'): void {
  signedOutWhy = why;
  if (current && why === 'refused' && explorerElement()) {
    paused = current;
    current = null;
    // A question about the file view is over with it.
    answer?.(false);
  } else if (current) closeWorkspace();
  $('#signedout-reason').textContent = why === 'refused' ? s.signedOut : s.biometricChanged;
  const account = loadAccount();
  $('#signedout-account').replaceChildren(...(account ? accountLine(account) : []));
  show('signedout');
}

/**
 * After a request failed, and when the app is back in front: is the key still
 * good? Only the server's own "no" leads to "Signed out" (src/key-check.ts).
 */
const askAboutKey = oneAtATime(async () => {
  const mine = current;
  if (!mine || view !== 'explorer') return;
  if (!(await keyEnded(mine.account.serverUrl, mine.token))) return;
  // Locked or left meanwhile: the unlock asks again.
  if (current === mine && view === 'explorer') signedOut('refused');
});

/** The file view that waited goes on, where it was, with the new key. */
function goOn(left: Workspace, account: Account, token: string): void {
  paused = null;
  left.key.token = token;
  current = { ...left, account, token };
  setAppBar(account);
  show('explorer');
  void explorerElement()?.reload?.();
  if (supportsPins()) void settings.name();
  void followNotification();
}

/** Leaves the file view: the explorer and its key are dropped. */
function closeWorkspace(): void {
  current = null;
  paused = null;
  adoptExplorerTheme(null);
  $('#fx').replaceChildren();
  $('#offline-list').replaceChildren();
  $('#file-actions').replaceChildren();
  $('#file-actions').hidden = true;
  $('#offline-sheet').hidden = true;
  settings.close();
  closeMenu();
  setAppBar(null);
  $('#memory-note').hidden = true;
  transfer('');
}

/**
 * Sign out of an account on this phone: its key is revoked on the server when
 * the server can (filex 0.70 and later), then forgotten here with its offline
 * files. `token` is null when the server already refused it. ⚠ What only this
 * phone has, saved by another app, changed in a kept folder or waiting to go
 * up, stays for the same account, and the Connect screen says so. The person
 * is told first, and can have it deleted: the phone may not be theirs.
 */
async function signOut(account: Account, token: string | null, why: 'refused' | 'invalidated' = 'refused'): Promise<void> {
  const back = view === 'loading' ? 'connect' : view;
  loading(s.loading, account.serverUrl); // Looking for what is not sent can take some seconds.
  let keep = true;
  const waits = await waitingWords(keyOf(account));
  if (waits) {
    show(back);
    const said = await askOr(waits, s.signOut, s.leftDelete);
    if (!said) return;
    keep = said !== 'other';
    loading(s.loading, account.serverUrl);
  }
  // The kept folders' own keys first: the account's key can still revoke them on an older server.
  const folders = hasNative()
    ? await FilexNative.forgetFolders({ account: keyOf(account), token: token ?? undefined, keep }).catch(() => null)
    : { revoked: 0, left: 0 };
  const outcome = token ? await revokeToken(account.serverUrl, token) : why === 'refused' ? 'revoked' : 'skipped';
  await forgetAccount(account);
  // Its server's words go with it.
  if (speaking === keyOf(account)) speakFor(null);
  keepLanguage(keyOf(account), null);
  if ([current, paused].some((one) => one && keyOf(one.account) === keyOf(account))) closeWorkspace();
  sayError('connect', null);
  show('connect');
  const said = {
    revoked: s.signedOutDone, unsupported: s.revokeUnsupported, failed: s.revokeFailed, skipped: s.revokeSkipped,
  }[outcome];
  // Not told is not "nothing is left", and what the person wanted deleted may not be.
  const unsure = keep ? s.filesLeftUnknown : s.filesNotDeleted;
  note([said, folders && folders.left > 0 ? s.keysLeft : '', folders ? '' : unsure].filter(Boolean).join(' '));
}

/**
 * The saved account's key, behind the lock when it has one. `invalidated`
 * (the phone's biometrics changed) lands on the signed-out screen; a
 * cancelled prompt throws.
 */
async function unlockToken(account: Account): Promise<string | null | 'invalidated'> {
  try {
    return await readToken(account);
  } catch (err) {
    if (errorCode(err) === 'invalidated') return 'invalidated';
    throw err;
  }
}

function sayError(where: string, err: unknown): void {
  const el = $(`#${where} [data-error]`);
  el.textContent = !err ? '' : lockWords(err) ?? `${s.failed}: ${String((err as Error)?.message ?? err)}`;
  if (err) el.scrollIntoView({ block: 'nearest' });
}

/**
 * An account's lock that was not opened, in the app's words: turned away
 * (nothing changed), or refused by the system, in the system's own words
 * (they are in the phone's language). Null for any other error.
 */
function lockWords(err: unknown): string | null {
  const code = errorCode(err);
  if (code === 'cancelled') return s.lockTurnedAway;
  if (code === 'unavailable') {
    const why = String((err as Error)?.message ?? '').trim();
    return why ? s.lockRefused(why) : s.unlockFailed;
  }
  return null;
}

/** The loading screen: what it waits for, and on which server when there is one. */
function loading(text: string, server?: string): void {
  $('#loading-text').textContent = text;
  $('#loading-server').textContent = server ? serverLabel(server).text : '';
  show('loading');
}

/** "email · server", and the mark when the account's connection is not encrypted. */
function accountLine(account: Account): (Node | string)[] {
  const label = serverLabel(account.serverUrl);
  return [`${account.email} · ${label.text}`, ...(label.insecure ? [' ', insecureMark()] : [])];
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
  const el = $('#connect [data-error]');
  el.textContent = text;
  el.scrollIntoView({ block: 'nearest' });
}

/** To the app's page in Android's settings, where a refused permission is given. */
function settingsButton(): HTMLButtonElement {
  const button = document.createElement('button');
  button.type = 'button';
  button.id = 'local-network-settings';
  button.className = 'secondary';
  button.textContent = s.localNetworkSettings;
  button.onclick = () => void FilexNative.openAppSettings().catch(() => undefined);
  return button;
}

/**
 * Before the first connection to an address a person gave: a server on the
 * local network takes Android 17's permission (src/local-network.ts). False:
 * not allowed, and Connect says so.
 */
async function mayConnect(server: string): Promise<boolean> {
  if (await askToReach(server, ask)) return true;
  refuse(s.localNetworkRefused);
  $('#connect [data-error]').append(settingsButton());
  return false;
}

function fillStrings(): void {
  document.querySelectorAll<HTMLElement>('[data-s]').forEach((el) => {
    const v = (s as unknown as Record<string, unknown>)[el.dataset.s as string];
    if (typeof v === 'string') el.textContent = v;
    if (OWN_WORDS.has(el.dataset.s as string)) el.lang = ownLang();
  });
  $<HTMLInputElement>('#server').placeholder = s.serverPlaceholder;
  $('#biometric-choice').hidden = !hasNative();
  $('#scan-open').hidden = !navigator.mediaDevices?.getUserMedia;
  $('#live').hidden = $('#live-hint').hidden = $('#or').hidden = !hasNative();
  $('#menu-offline').hidden = !supportsPins();
  $('#menu-upload').hidden = !supportsFolders();
  $('#menu-settings').hidden = !supportsPins();
  $('#settings-close').setAttribute('aria-label', s.close);
  $('#menu-button').setAttribute('aria-label', s.menu);
  $('#offline-close').setAttribute('aria-label', s.close);
  placeIcons();
  document.documentElement.lang = spokenCode();
  // Every word there is the app's own.
  $('#consent').lang = ownLang();
}

/** The app speaks this language from now on, its notifications too; null is the phone's own language. */
function adopt(language: Language | null): void {
  speak(language);
  document.documentElement.dir = language?.rtl ? 'rtl' : 'ltr';
  fillStrings();
  setAppBar(current?.account ?? null);
  sayShareAgain();
  if (!hasNative()) return;
  if (current) void settings.name();
  const side = `${Capacitor.getPlatform()}.`;
  const all = [...Object.entries(language?.strings ?? {}).map(([key, text]) => [key.slice('mobile.'.length), text]), ...Object.entries(ownNow())];
  const strings = Object.fromEntries(all.filter(([key]) => key.startsWith(side)).map(([key, text]) => [key.slice(side.length), text]));
  void FilexNative.setLanguage({ code: language?.code ?? '', strings }).catch(() => undefined);
}

/** Whose language the app speaks: an account's key, or '' for the phone's. */
let speaking = '';
/** Counts the changes: an answer that comes after a newer one is not used. */
let languageTurn = 0;

/** From now on this account's language, as it was the last time; nobody's is the phone's. */
function speakFor(account: Account | null): void {
  const key = account ? keyOf(account) : '';
  if (key === speaking) return;
  speaking = key;
  languageTurn++;
  adopt(account ? keptLanguage(key) : null);
}

/** A server that is only being connected to: another one's words have no say there. */
function leaveLanguage(server: string): void {
  if (!speaking.startsWith(`${server}|`)) speakFor(null);
}

/** Where the explorer keeps a language picked in its own menu: for every account on this phone, above the account's own. */
const PICKED = 'filex.embed.locale';
let forgetting = false;

/**
 * The language of an account that is being opened. The explorer writes a pick
 * to the account as well, so the account's own language is the newer word: a
 * pick that says otherwise (another account's, or one changed elsewhere since)
 * is dropped, and counts only for an account that holds no language.
 */
async function openLanguage(account: Account, token: string): Promise<void> {
  const turn = ++languageTurn;
  const before = localStorage.getItem(PICKED) ?? '';
  const language = await readLanguage(account.serverUrl, token, phoneLanguages(), { before });
  if (!language || turn !== languageTurn) return;
  adopt(language);
  keepLanguage(keyOf(account), language);
  if (before && before !== language.code) {
    localStorage.removeItem(PICKED);
    forgetting = true;
    window.dispatchEvent(new CustomEvent('filex:embed-locale', { detail: '' }));
    forgetting = false;
  }
}

/** A language was picked in the file view's menu: the app around it follows. */
async function followPick(code: string): Promise<void> {
  if (forgetting || !current) return;
  const { account, token } = current;
  const turn = ++languageTurn;
  const language = await readLanguage(account.serverUrl, token, phoneLanguages(), { now: code });
  if (!language || turn !== languageTurn || current?.account !== account) return;
  adopt(language);
  keepLanguage(keyOf(account), language);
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
  speakFor(account);
  // A saved server on the local network, not allowed: asked once, then only when the person tries again.
  if (!(askedBefore() ? await mayReach(account.serverUrl) : await askToReach(account.serverUrl, ask))) {
    return openUnreachable(account, token, true);
  }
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
  const left = paused && keyOf(paused.account) === keyOf(account) ? paused : null;
  if (left && !('value' in listed && listed.value instanceof Response)) return goOn(left, account, token);
  let storages: Response | { name: string }[];
  try {
    if ('error' in listed) throw listed.error;
    storages = listed.value;
  } catch (err) {
    if (supportsPins()) {
      openUnreachable(account, token);
      return;
    }
    show('connect');
    sayError('connect', err);
    return;
  }
  if (storages instanceof Response) {
    if (storages.status === 401 || storages.status === 403) {
      signedOut('refused');
      return;
    }
    show('connect');
    sayError('connect', new Error(`${account.serverUrl}: HTTP ${storages.status}`));
    return;
  }
  const [mod] = await Promise.all([loadExplorer(), openLanguage(account, token)]);
  // Server-side language packs, with a limit, as the desktop app does.
  await mod.loadLocales?.({ base: account.serverUrl, timeoutMs: 10000 }).catch(() => undefined);
  const slot = $('#fx');
  paused = null;
  slot.replaceChildren();
  const key: Workspace['key'] = { kind: 'bearer', token };
  const el = document.createElement('filex-explorer') as FilexExplorerElement;
  el.style.cssText = 'display:block;height:100%';
  // ⚠ config BEFORE the element is attached: attaching mounts it and the
  // first listing goes out with whatever config is there (webcomponent README).
  // The same choices as the desktop app (desktop/ui/app.html mountExplorer).
  el.config = {
    apiBase: account.serverUrl,
    auth: key,
    storages,
    multiStorageRoot: storages.length > 1,
    initialPath: storages.length === 1 ? `${storages[0].name}://` : undefined,
    pathPersist: 'none',
    trashVisible: true,
    theme: 'auto',
    // Through config, not the locale attribute: the config wins over it.
    locale: spokenCode(),
    // The explorer asks the host first for both, and never for a file in an
    // encrypted folder, which it alone can decrypt. Share sends the file with
    // Android's share sheet (the link stays the explorer's own choice).
    // Download needs the key in a header, which a new window does not carry.
    shareFile: (file: { path: string; name?: string }) => {
      if (!supportsPins()) return false;
      void tools.send(file.path, file.name || baseName(file.path)).catch(() => transfer(s.fileFailed, true));
      return true;
    },
    downloadFile: (file: { path: string; name?: string }) => {
      if (!supportsPins()) return false;
      void saveFromServer(file.path, file.name || baseName(file.path));
      return true;
    },
    // Upload, with the phone's own picker and in the background (src/host-upload.ts).
    startUpload: startUploadWith(supportsFolders, pickUploads),
  };
  const tools = mountOfflineTools(offlineUi(), account, key, el);
  // The first folder is not announced, only each change.
  const names = storages.map((storage) => storage.name);
  folder = storages.length === 1 ? `${storages[0].name}://` : '';
  el.addEventListener('navigate', (ev) => {
    const detail = (ev as CustomEvent<unknown>).detail;
    const said = (Array.isArray(detail) ? detail[0] : detail) as { path?: string } | undefined;
    if (typeof said?.path === 'string') folder = storagePath(said.path, names);
  });
  // What failed without a 401 too: an upload is not a fetch of the page.
  el.addEventListener('error', () => {
    if (current?.key === key) void askAboutKey();
  });
  // A PDF the explorer's own viewer cannot draw (damaged, or behind a
  // password) is offered in a new tab, which carries no key. The phone's own
  // PDF app gets it instead.
  el.addEventListener('click', (ev) => {
    const link = (ev.target as Element).closest?.<HTMLAnchorElement>('.fe-preview__fallback a[target="_blank"]');
    if (!link || !supportsPins() || !link.href.startsWith(serverUrl(account.serverUrl, '/api/files/').toString())) return;
    const path = new URL(link.href).searchParams.get('path');
    if (!path) return;
    ev.preventDefault();
    ev.stopPropagation();
    void tools.view(path, baseName(path)).catch(() => transfer(s.fileFailed, true));
  }, true);
  slot.append(el);
  current = { account, token, tools, key };
  adoptExplorerTheme(el);
  setAppBar(account);
  show('explorer');
  if (supportsPins()) void settings.name();
  void followNotification();
}

/** A tapped notification that has not been followed yet: its account may have to be opened first. */
let tapped: OpenedNotification | null = null;

/**
 * Goes to the tapped notification's file, in its own account. A locked
 * account asks for its lock first; another account's file view is left only
 * when the person says so.
 */
async function followNotification(): Promise<void> {
  const to = tapped;
  // Loading and signing in come back here when the file view opens.
  if (!to || exchanging || view === 'loading' || view === 'waiting') return;
  if (current && keyOf(current.account) === to.accountId) {
    if (view !== 'explorer') return;
    tapped = null;
    const { account, token } = current;
    const fx = explorerElement();
    const dest = to.path ? destinationOf(to.path)
      : to.id ? await findNotification(account.serverUrl, token, to.id).catch(() => null) : null;
    if (!fx || !dest || dest.kind === 'none' || current?.account !== account) return;
    closeMenu();
    $('#offline-sheet').hidden = true;
    settings.close();
    await fx.revealNotification?.(dest);
    return;
  }
  const account = listAccounts().find((one) => keyOf(one) === to.accountId);
  if (!account) {
    tapped = null;
    return;
  }
  if (current) {
    if (!(await ask(s.confirmSwitch, s.continueAnyway, 'primary', spokenCode()))) {
      tapped = null;
      return;
    }
    closeWorkspace();
  }
  await openSaved(account);
}

/** The file view without the server; `localNetwork`: Android keeps the app from it. */
function openUnreachable(account: Account, token: string, localNetwork = false): void {
  setAppBar(account);
  const key: Workspace['key'] = { kind: 'bearer', token };
  const tools = mountOfflineTools(offlineUi(), account, key);
  paused = null;
  $('#fx').replaceChildren(unreachableState(account, token, tools, localNetwork));
  current = { account, token, tools, key };
  adoptExplorerTheme(null);
  show('explorer');
  if (!localNetwork) void tools.showPins();
}

/** The file view when the server cannot be reached: say so, offer the offline files and another try. */
function unreachableState(account: Account, token: string, tools: OfflineTools, localNetwork: boolean): HTMLElement {
  const box = document.createElement('div');
  box.className = 'empty-state unreachable';
  const title = document.createElement('p');
  title.className = 'empty-title';
  title.textContent = s.unreachableTitle;
  const body = document.createElement('p');
  body.textContent = localNetwork ? s.localNetworkRefused : s.unreachable;
  const actions = document.createElement('div');
  actions.className = 'empty-actions';
  const retry = document.createElement('button');
  retry.type = 'button';
  retry.className = 'primary';
  retry.append(icon('refresh'), s.retry);
  if (localNetwork) retry.id = 'local-network-retry';
  retry.onclick = async () => {
    if (localNetwork && !(await askToReach(account.serverUrl, ask))) return;
    loading(s.loading, account.serverUrl);
    void openExplorer(account, token).catch((err: unknown) => {
      show('connect');
      sayError('connect', err);
    });
  };
  const offline = document.createElement('button');
  offline.type = 'button';
  offline.append(icon('pin'), s.offline);
  offline.onclick = () => void tools.showPins();
  actions.append(...(localNetwork ? [settingsButton()] : []), retry, offline);
  box.append(icon('cloudOff'), title, body, actions);
  return box;
}

function offlineUi() {
  return { list: $('#offline-list'), actions: $('#file-actions'), showSheet, notify: transfer, ask };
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
  loading(s.signingIn, p.serverUrl);
  try {
    const { token, email } = await exchangeCode(p, state, code);
    pending = null;
    savePending(null);
    await closeAuth().catch(() => undefined);
    await addAccount({ serverUrl: p.serverUrl, email, biometric: p.biometric }, token);
  } catch (err) {
    if (errorCode(err) === 'none-enrolled') return refuse(s.noBiometrics);
    if (lockWords(err)) return refuse(s.lockNotSaved);
    // A refused code spends the attempt on the server; the waiting screen
    // stays, with "open the browser again" for a new one (desktop issue #36).
    show(pending ? 'waiting' : 'connect');
    sayError(pending ? 'waiting' : 'connect', err);
  } finally {
    exchanging = false;
  }
}

/** A new account's key, kept; then its files. Both ways in end here. */
async function addAccount(account: Account, token: string): Promise<void> {
  const home = await saveAccount(account, token).catch(async (err: unknown) => {
    // The lock could not be set up (no screen lock now, or its prompt was
    // turned away): the new key goes back to the server rather than stay
    // valid with nothing holding it.
    await revokeToken(account.serverUrl, token).catch(() => undefined);
    throw err;
  });
  $('#memory-note').hidden = home !== 'memory';
  await openExplorer(account, token);
}

/* ── connecting from a QR code (src/qr-connect.ts) ───────────────────── */

let scanning: AbortController | null = null;
/** What the question on the screen is about, and the wait for the browser's Allow. */
let asked: { about: Claimed; waiting?: AbortController } | null = null;

async function openScanner(): Promise<void> {
  scanning?.abort();
  const mine = (scanning = new AbortController());
  sayError('scan', null);
  $('#scan-note').hidden = $('#scan-again').hidden = true;
  show('scan');
  const read: ConnectLink[] = [];
  try {
    await scan($<HTMLVideoElement>('#scan-video'), (text) => {
      const link = parseConnectLink(text);
      if (link) read.push(link);
      else {
        $('#scan-note span').textContent = s.scanOther;
        $('#scan-note').hidden = false;
      }
      return !!link;
    }, mine.signal);
  } catch (err) {
    if (mine.signal.aborted) return;
    $('#scan [data-error]').textContent = err instanceof CameraError && err.kind === 'denied' ? s.scanDenied : s.scanNoCamera;
    $('#scan-again').hidden = false;
    return;
  }
  if (read[0] && !mine.signal.aborted) await askToConnect(read[0]);
}

function connectWords(err: unknown, server: string): string {
  switch (err instanceof ConnectError ? err.kind : 'failed') {
    case 'old': return s.connectOld;
    case 'used': return s.connectUsed;
    case 'expired': return s.connectExpired;
    case 'refused': return s.connectRefused;
    case 'busy': return s.connectBusy;
    case 'moved': return s.connectMoved(serverLabel(server).text);
    case 'slow': return s.connectSlow(serverLabel(server).text);
    case 'unsure': return s.connectUnsure;
    case 'unreachable': return s.connectUnreachable(serverLabel(server).text);
    default: return `${s.failed}: ${String((err as Error)?.message ?? err)}`;
  }
}

/** The scanned code's server, account and number, and the person's yes or no. */
async function askToConnect(link: ConnectLink): Promise<void> {
  leaveLanguage(link.server);
  loading(s.loading, link.server);
  // Before the ticket is spent: without the permission the phone could not go on.
  if (!(await mayConnect(link.server))) {
    // Nor is the link spent: once allowed, the app opened with it asks again.
    localStorage.removeItem(LINK_KEY);
    return;
  }
  const client = hasNative() ? (await FilexNative.deviceLabel().catch(() => ({ label: '' }))).label : '';
  let about: Claimed;
  try {
    about = await claim(link, client);
  } catch (err) {
    return refuse(connectWords(err, link.server));
  }
  asked = { about };
  const label = serverLabel(about.server);
  // The heading is the address the code led to. The server's own name for
  // itself stands under it as that: it can say anything.
  $('#consent-title').textContent = s.consentTitle(new URL(about.server).host);
  $('#consent-server').textContent = label.text;
  $('#consent-email').textContent = shownEmail(about.email) || s.consentNoAccount;
  $('#consent-name bdi').textContent = about.instance;
  $('#consent-name').hidden = !about.instance;
  const here = listAccounts();
  const another = here.length > 0 && !here.some((a) => a.serverUrl === about.server && a.email === about.email);
  $('#consent-other span').textContent = another ? s.consentOther(here.length > 1 ? `${here[0].email}, +${here.length - 1}` : here[0].email) : '';
  $('#consent-other').hidden = !another;
  $('#consent-insecure').hidden = !label.insecure;
  $('#consent-body').textContent = s.consentBody;
  $('#consent-check').textContent = '';
  $('#consent-biometric-choice').hidden = !hasNative();
  $<HTMLInputElement>('#consent-biometric').checked = false;
  $('#consent-yes').hidden = false;
  sayError('consent', null);
  show('consent');
}

async function connectAsked(): Promise<void> {
  const mine = asked;
  if (!mine || mine.waiting) return;
  const { about } = mine;
  const biometric = $<HTMLInputElement>('#consent-biometric').checked;
  mine.waiting = new AbortController();
  sayError('consent', null);
  if (biometric && hasNative()) {
    const { status } = await FilexNative.biometricStatus().catch(() => ({ status: 'unknown' as const }));
    if (status === 'none-enrolled' || status === 'unavailable') {
      mine.waiting = undefined;
      $('#consent [data-error]').textContent = s.noBiometrics;
      return;
    }
    if (asked !== mine) return;
  }
  // The number appears once the person said yes here: it is what the browser
  // asks for, and lets this phone in.
  $('#consent-body').textContent = `${s.consentCheck} ${s.consentWaiting}`;
  $('#consent-check').textContent = about.check;
  $('#consent-yes').hidden = $('#consent-biometric-choice').hidden = true;
  // Answered: the number is what matters now, on a small screen too.
  $('#consent-name').hidden = $('#consent-other').hidden = true;
  try {
    const { token, email } = await collect(about, mine.waiting.signal);
    // Turned back in the moment it came: unconfirmed, it is no key.
    if (asked !== mine) return;
    await confirmOrEnd(about, () => revokeToken(about.server, token));
    if (asked !== mine) {
      // Turned back while it was confirmed: it is not kept anywhere.
      if ((await revokeToken(about.server, token).catch(() => 'failed')) !== 'revoked') sayUnsure();
      return;
    }
    asked = null;
    loading(s.signingIn, about.server);
    await addAccount({ serverUrl: about.server, email, biometric }, token);
  } catch (err) {
    if (mine.waiting.signal.aborted) {
      if (err instanceof ConnectError && err.kind === 'unsure') sayUnsure();
      return;
    }
    if (asked !== mine && asked) return;
    asked = null;
    if (errorCode(err) === 'none-enrolled') return refuse(s.noBiometrics);
    if (lockWords(err)) return refuse(s.lockNotSaved);
    refuse(connectWords(err, about.server));
  }
}

/** After Cancel: a key may be left on the server. Said on Connect, where Cancel led, and not over anything opened since. */
function sayUnsure(): void {
  if (!$('#connect').hidden) refuse(s.connectUnsure);
}

/** Cancel, on the question or during the wait: the browser is told. */
function turnBack(): void {
  const was = asked;
  asked = null;
  was?.waiting?.abort();
  if (was) void leave(was.about);
  show('connect');
}

/**
 * A code opened from outside: the phone's own camera app, or any page with
 * such a link. Asked first, before this phone says a word to that server.
 */
async function connectFromLink(link: ConnectLink): Promise<void> {
  if (exchanging || asked) return;
  if (!(await ask(s.connectFromLink(serverLabel(link.server).text), s.continueLink))) return;
  if (current) closeWorkspace();
  lockedFor = null;
  await askToConnect(link);
}

function renderAccounts(): void {
  const list = $('#accounts');
  list.replaceChildren();
  const accounts = listAccounts();
  $('#saved').hidden = accounts.length === 0;
  for (const account of accounts) {
    const row = document.createElement('div');
    row.className = 'account';
    const open = document.createElement('button');
    open.type = 'button';
    open.className = 'account-open';
    const avatar = document.createElement('span');
    avatar.className = 'avatar';
    avatar.textContent = (account.email.trim()[0] ?? '?').toLocaleUpperCase();
    const lines = document.createElement('span');
    lines.className = 'lines';
    const email = document.createElement('span');
    email.className = 'email';
    email.textContent = account.email;
    const server = document.createElement('span');
    server.className = 'server';
    const label = serverLabel(account.serverUrl);
    server.textContent = label.text;
    if (account.biometric) {
      const locked = icon('lock');
      locked.setAttribute('width', '14');
      locked.setAttribute('height', '14');
      server.prepend(locked, ' ');
    }
    lines.append(email, server);
    if (label.insecure) lines.append(insecureMark());
    open.append(avatar, lines);
    open.onclick = () => void openSaved(account);
    const out = iconButton('signOut', `${s.menuSignOut}: ${account.email}`);
    out.onclick = () => void signOutSaved(account);
    row.append(open, out);
    list.append(row);
  }
  void renderLeft();
}

let leftTurn = 0;

/** Under the saved accounts: what signed-out ones still have here, and the way to delete it. */
async function renderLeft(): Promise<void> {
  const turn = ++leftTurn;
  const found = await leftBehind(listAccounts().map(keyOf));
  if (turn !== leftTurn) return;
  const card = $('#left');
  card.hidden = found.length === 0;
  card.replaceChildren(...found.map(({ account, text }) => {
    const row = document.createElement('div');
    row.className = 'left';
    const cut = account.lastIndexOf('|');
    // The phone can be in other hands by now: enough for its owner to know it by.
    const email = shortEmail(account.slice(cut + 1));
    const who = document.createElement('p');
    who.className = 'left-who';
    who.textContent = `${email} · ${serverLabel(account.slice(0, cut)).text}`;
    const what = document.createElement('p');
    what.textContent = text;
    what.lang = ownLang();
    const drop = document.createElement('button');
    drop.type = 'button';
    drop.className = 'secondary';
    drop.textContent = s.saveDrop;
    drop.lang = ownLang();
    drop.onclick = async () => {
      if (!(await ask(s.leftDeleteConfirm(email), s.saveDrop, 'danger'))) return;
      drop.disabled = true;
      await FilexNative.forgetFolders({ account }).catch(() => undefined);
      await renderLeft();
    };
    row.append(who, what, drop);
    return row;
  }));
}

/**
 * Sign-out from the saved list. A locked account is unlocked first, for its
 * key to be revoked on the server; when the lock is not opened (turned away,
 * or refused by the system) the account can still leave this phone, and the
 * question says its key stays valid on the server.
 */
async function signOutSaved(account: Account): Promise<void> {
  if (!(await ask(s.confirmSignOut, s.signOut, 'danger'))) return;
  note('');
  sayError('connect', null);
  let token: string | null | 'invalidated';
  try {
    token = await unlockToken(account);
  } catch (err) {
    show('connect');
    if (await ask(s.removeWithoutUnlock, s.removeAnyway, 'danger')) return signOut(account, null, 'invalidated');
    if (errorCode(err) === 'cancelled') note(s.lockTurnedAway);
    else sayError('connect', err);
    return;
  }
  await signOut(account, token === 'invalidated' ? null : token, token === 'invalidated' ? 'invalidated' : 'refused');
}

/**
 * Opens a saved account: its lock first when it has one. A cancelled lock
 * leaves the lock screen, with Unlock and another account.
 */
async function openSaved(account: Account): Promise<void> {
  selectAccount(account);
  speakFor(account);
  loading(s.loading, account.serverUrl);
  let token: string | null | 'invalidated';
  try {
    token = await unlockToken(account);
  } catch {
    return lock(account);
  }
  if (token === 'invalidated') return signedOut('invalidated');
  if (!token) return signedOut('refused');
  try {
    await openExplorer(account, token);
  } catch (err) {
    show('connect');
    sayError('connect', err);
  }
}

function closeAuth(): Promise<void> {
  return hasNative() ? FilexNative.closeAuth() : closeBrowser();
}

async function startSignIn(server: string, biometric = false): Promise<void> {
  leaveLanguage(server);
  loading(s.loading, server);
  note('');
  sayError('waiting', null);
  $<HTMLInputElement>('#code').value = '';
  if (!(await mayConnect(server))) return;
  try {
    // Before the browser opens: a server below the floor is told plainly,
    // not after the person has signed in; so is a lock the phone cannot give.
    // A bare local address answers over https or http; sign in where it answered.
    const { server: address, check } = await reachServer(server);
    const refused = refusal(check, true);
    if (refused) {
      pending = null;
      savePending(null);
      return refuse(refused);
    }
    if (biometric && hasNative()) {
      const { status } = await FilexNative.biometricStatus().catch(() => ({ status: 'unknown' as const }));
      if (status === 'none-enrolled' || status === 'unavailable') {
        pending = null;
        savePending(null);
        return refuse(s.noBiometrics);
      }
    }
    const client = hasNative() ? (await FilexNative.deviceLabel().catch(() => ({ label: '' }))).label : undefined;
    // The native hand-off on both platforms: ASWebAuthenticationSession on iOS,
    // a Custom Tab started from the app's own activity on Android.
    const request = await beginSignIn(address, biometric, hasNative()
      ? (url) => FilexNative.openAuth({ url }) : openBrowser, client);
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
  window.addEventListener('filex:embed-locale', (ev) => void followPick(String((ev as CustomEvent).detail ?? '')));
  watchRefusals(window, () => current?.account.serverUrl ?? null, () => void askAboutKey());
  $('#menu-button').addEventListener('click', () => ($('#app-menu').hidden ? openMenu() : closeMenu()));
  // Escape closes the menu or the sheet and goes no further, so the file
  // view keeps its selection.
  for (const [id, close] of [['app-menu', closeMenu], ['settings-sheet', settings.close], ['offline-sheet', () => { $('#offline-sheet').hidden = true; }]] as const) {
    $(`#${id}`).addEventListener('keydown', (ev) => {
      if (ev.key !== 'Escape') return;
      ev.stopPropagation();
      close();
      $('#menu-button').focus();
    });
  }
  document.addEventListener('pointerdown', (ev) => {
    const target = ev.target as Node;
    if (!$('#app-menu').hidden && !$('#app-menu').contains(target) && !$('#menu-button').contains(target)) closeMenu();
  });
  $('#offline-close').addEventListener('click', () => { $('#offline-sheet').hidden = true; });
  $('#menu-upload').addEventListener('click', () => void pickUploads(folder));
  $('#menu-settings').addEventListener('click', () => {
    closeMenu();
    void settings.open();
  });
  $('#settings-close').addEventListener('click', settings.close);
  $('#menu-offline').addEventListener('click', () => void current?.tools.showPins());
  $('#ask-no').addEventListener('click', () => answer?.(false));
  $('#ask-yes').addEventListener('click', () => answer?.(true));
  $('#ask-other').addEventListener('click', () => answer?.('other'));
  $('#ask').addEventListener('keydown', (ev) => {
    if (ev.key !== 'Escape') return;
    ev.stopPropagation();
    answer?.(false);
  });
  $('#switch-account').addEventListener('click', async () => {
    closeMenu();
    if (!(await ask(s.confirmSwitch, s.continueAnyway, 'primary', spokenCode()))) return;
    closeWorkspace();
    note('');
    sayError('connect', null);
    show('connect');
  });
  $('#workspace-signout').addEventListener('click', async () => {
    closeMenu();
    if (!current || !(await ask(s.confirmSignOut, s.signOut, 'danger'))) return;
    await signOut(current.account, current.token);
  });
  $('#unlock').addEventListener('click', () => void unlock());
  $('#locked-other').addEventListener('click', () => {
    closeWorkspace();
    lockedFor = null;
    sayError('locked', null);
    show('connect');
  });
  $('#scan-open').addEventListener('click', () => {
    sayError('connect', null);
    void openScanner();
  });
  $('#scan-again').addEventListener('click', () => void openScanner());
  $('#scan-cancel').addEventListener('click', () => show('connect'));
  $('#consent-yes').addEventListener('click', () => void connectAsked());
  $('#consent-no').addEventListener('click', turnBack);
  $('#server').addEventListener('input', addressChanged);
  $('#privacy').addEventListener('click', () => void openBrowser(PRIVACY_URL).catch(() => undefined));
  $<HTMLFormElement>('#connect-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    sayError('connect', null);
    const server = $<HTMLInputElement>('#server').value;
    if (!hasNative() || ev.submitter === $('#pair')) {
      return startSignIn(server, $<HTMLInputElement>('#biometric').checked);
    }
    loading(s.loading, server);
    if (!(await mayConnect(server))) return;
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
    if (!a) return show('connect');
    // Refused: the server holds no valid key. Invalidated: it does, and says where.
    await signOut(a, null, signedOutWhy);
  });

  // filex://auth?state=…&code=… - the browser handing the code back.
  void App.addListener('appUrlOpen', ({ url }) => {
    const link = parseAuthLink(url);
    if (link) return void finish(link.state, link.code);
    const code = parseConnectLink(url);
    // The address the app was started with comes here too; boot() reads that one.
    if (code && booted) void connectFromLink(code);
  });
  if (hasNative()) {
    void FilexNative.addListener('notificationOpened', (opened) => {
      tapped = opened;
      void followNotification();
    });
  }
  void App.addListener('backButton', () => void back());
  void App.addListener('appStateChange', ({ isActive }) => {
    if (!isActive) {
      leftAt = Date.now();
      // The camera is not left on behind another app.
      if (view === 'scan' && $<HTMLVideoElement>('#scan-video').srcObject) show('connect');
      return;
    }
    const away = leftAt ? Date.now() - leftAt : 0;
    leftAt = 0;
    // Back from the phone's settings, say, with the local network allowed: the list says what holds now.
    if (view === 'explorer' && !$('#offline-sheet').hidden) void current?.tools.showPins();
    if (view === 'explorer' && current?.account.biometric && away >= RELOCK_AFTER_MS) lock(current.account);
    else void askAboutKey(true);
  });
}

/** Both stores ask for the policy inside the app too: the same page their listings name (docs/store/privacy-page.md). */
const PRIVACY_URL = 'https://docs.filex.sh/MOBILE-PRIVACY';

/** A locked account asks again after the app has been away this long. */
const RELOCK_AFTER_MS = 5 * 60 * 1000;
let leftAt = 0;

/**
 * The lock screen: over the open file view (its transfers go on behind it),
 * or, after a restart, in front of the saved account it opens.
 */
function lock(account: Account): void {
  lockedFor = account;
  // Its kept folders leave the Files app until the lock opens again.
  if (hasNative()) void FilexNative.lockAccount({ account: keyOf(account) }).catch(() => undefined);
  $('#locked-account').replaceChildren(...accountLine(account));
  sayError('locked', null);
  show('locked');
}

async function unlock(): Promise<void> {
  const account = current?.account ?? lockedFor;
  if (!account) return show('connect');
  sayError('locked', null);
  let token: string | null | 'invalidated';
  try {
    token = await unlockToken(account);
  } catch {
    $('#locked [data-error]').textContent = s.unlockFailed;
    return;
  }
  if (token === 'invalidated') return signedOut('invalidated');
  if (!token) return signedOut('refused');
  lockedFor = null;
  if (current) {
    show('explorer');
    void askAboutKey(true);
    return followNotification();
  }
  return openSaved(account);
}

/** The mounted explorer; null outside the file view and while the server is unreachable. */
function explorerElement(): FilexExplorerElement | null {
  return document.querySelector<FilexExplorerElement>('#fx filex-explorer');
}

/** Closes the shell's own menu or sheet over the file view; false when none is open. */
function closeShellLayer(): boolean {
  if (!$('#app-menu').hidden) {
    closeMenu();
    return true;
  }
  if (!$('#offline-sheet').hidden) {
    $('#offline-sheet').hidden = true;
    return true;
  }
  if (!$('#settings-sheet').hidden) {
    settings.close();
    return true;
  }
  return false;
}

/**
 * Android's Back: closes what is open over the file view (the shell's own
 * layers, then the explorer's), then goes up a folder, then leaves the app
 * (to the background, as Android does for its own apps).
 */
async function back(): Promise<void> {
  if (answer) return answer(false);
  switch (view) {
    case 'waiting': return $('#cancel').click();
    case 'signedout': return show('connect');
    case 'scan': return show('connect');
    case 'consent': return turnBack();
    case 'loading': return;
    case 'explorer': {
      if (closeShellLayer()) return;
      const fx = explorerElement();
      // The keyboard takes the first Back itself, so a field still focused
      // here has no keyboard left: in a dialog the same press closes the
      // dialog, elsewhere it only leaves the field.
      const focused = document.activeElement;
      const field = focused instanceof HTMLInputElement || focused instanceof HTMLTextAreaElement;
      if (field) focused.blur();
      if (fx?.closeTopLayer?.() || field) return;
      if (fx?.canGoUp?.()) {
        await fx.goUp?.();
        return;
      }
      return App.minimizeApp();
    }
    default: return App.minimizeApp();
  }
}

let transferTimer: ReturnType<typeof setTimeout> | undefined;
function transfer(text: string, linger = false): void {
  const el = $('#transfer');
  clearTimeout(transferTimer);
  el.textContent = text;
  el.hidden = !text;
  if (linger) transferTimer = setTimeout(() => { el.hidden = true; }, 5000);
}

/** A file from the explorer's Download, through the system's save dialog. */
async function saveFromServer(path: string, name: string): Promise<void> {
  const here = current;
  if (!here) return;
  transfer(s.downloading(name));
  try {
    const { saved } = await FilexNative.saveFromServer({
      account: keyOf(here.account), serverUrl: here.account.serverUrl, token: here.token, path, name,
    });
    transfer(saved ? s.saved(name) : '', true);
  } catch {
    transfer(s.fileFailed, true);
    void askAboutKey();
  }
}

/** "Share to filex" and "Upload in the background": the phone sends the files itself, also with the app closed. */
async function uploadInBackground(files: string[]): Promise<boolean> {
  const here = current;
  if (!here || !explorerElement() || !supportsFolders()) return false;
  try {
    const { started } = await FilexNative.uploadInBackground({ accountId: keyOf(here.account), path: folder, files });
    return started > 0;
  } catch {
    return false;
  }
}

/** Picked, and could not be read: said with how the others ended. */
let unreadable = 0;

/** The phone's picker, and what is picked goes to `into` in the background. The code it was refused with, which the person has been told. */
async function pickUploads(into: string): Promise<string | null> {
  closeMenu();
  const here = current;
  if (!here) return null;
  try {
    const { started, skipped = 0 } = await FilexNative.pickUploads({ accountId: keyOf(here.account), path: into });
    if (started) unreadable += skipped;
    else if (skipped) transfer(s.uploadsFailed(skipped), true);
    return null;
  } catch (err) {
    const code = errorCode(err);
    transfer(code === 'encrypted' ? s.uploadEncrypted : code === 'place' ? s.uploadNoFolder
      : code === 'forbidden' ? s.uploadForbidden : code === 'unreachable' ? s.folderUnreachable : s.fileFailed, true);
    if (code === 'refused') void askAboutKey();
    return code ?? 'failed';
  }
}

/** What the phone's own uploads are at, in the status line; the folder on screen is read again when they end. */
function uploadNews(state: UploadState): void {
  if (state.active) return transfer(s.uploading(Math.min(state.done + state.failed + 1, state.total), state.total));
  const failed = state.failed + unreadable;
  unreadable = 0;
  if (!state.total) return transfer('');
  transfer(uploadWords(state, failed), true);
  void explorerElement()?.reload?.();
}

/**
 * The languages the phone is set to, for this page and the file view in it.
 * Android's WebView adds English to its list, which would then stand before
 * the server's default on a phone in a language nobody here has.
 */
async function readPhoneLanguages(): Promise<void> {
  if (!hasNative()) return;
  const languages = await askedAgain(async () => (await FilexNative.phoneLanguages()).languages, []);
  if (!languages.length) return;
  Object.defineProperty(navigator, 'languages', { configurable: true, get: () => languages });
}

/** False until the app decided what to open first. */
let booted = false;

/** A launch address stays the launch address when the page loads again: each ticket is asked about once. Its digest is kept, not the ticket. */
const LINK_KEY = 'filex.mobile.lastConnectLink';
async function usedLink(ticket: string): Promise<boolean> {
  const digest = await s256(ticket);
  if (localStorage.getItem(LINK_KEY) === digest) return true;
  localStorage.setItem(LINK_KEY, digest);
  return false;
}

async function boot(): Promise<void> {
  await readPhoneLanguages();
  adopt(null);
  if (!pending) speakFor(loadAccount());
  followSystemTheme();
  show('loading');
  installSavePicker();
  wire();
  if (supportsFolders()) void FilexNative.addListener('uploadState', uploadNews);
  void initShare(explorerElement, transfer, uploadInBackground);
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
  // The live site's renderer stopped and the app started over (Android): say why.
  if (hasNative()) {
    const notice = await FilexNative.takeLiveNotice().catch(() => ({ stopped: false }));
    if (notice.stopped) return refuse(s.liveStopped);
  }
  // Opened by a code the phone's own camera read.
  const code = parseConnectLink((await App.getLaunchUrl().catch(() => undefined))?.url ?? '');
  booted = true;
  if (code && !(await usedLink(code.ticket))) {
    show('connect');
    return connectFromLink(code);
  }
  // The account last used opens again, behind its lock when it has one; the
  // menu's "Switch or add account" leads to the others and to Connect.
  const account = loadAccount();
  if (account && hasNative()) return openSaved(account);
  if (account) $<HTMLInputElement>('#server').value = account.serverUrl;
  updateInsecureNote();
  show('connect');
}

void boot().finally(() => { booted = true; }).catch((err) => {
  show('connect');
  sayError('connect', err);
});
