import { Capacitor } from '@capacitor/core';
import { keyOf, type Account } from './account';
import { icon, iconButton, type IconName } from './icons';
import { FilexNative, hasNative, type FolderPin, type Unsent, type UploadState, type WaitingSave } from './native';
import { s, spokenCode } from './strings';

export const supportsPins = () => hasNative() && Capacitor.isNativePlatform();
/** Kept folders: android/…/sync, ios/App/Files. */
export const supportsFolders = supportsPins;

interface FileSelection { path: string; basename: string; type: string }

/** Vue wraps the emitted argument list around the selection array. */
function single(detail: unknown): FileSelection | null {
  const items = Array.isArray(detail) ? detail[0] : null;
  if (!Array.isArray(items) || items.length !== 1) return null;
  const item = items[0];
  return typeof item?.path === 'string' && item.path && typeof item.basename === 'string' && item.basename ? item : null;
}

export function singleFile(detail: unknown): FileSelection | null {
  const item = single(detail);
  return item?.type === 'file' ? item : null;
}

/** One folder selected (the explorer's `dir`). */
export function singleFolder(detail: unknown): FileSelection | null {
  const item = single(detail);
  return item?.type === 'dir' ? item : null;
}

/** When a folder last synced, as the person reads it: the time today, else the date. */
export function syncedWhen(at: number, now: number, locale?: string): string {
  const then = new Date(at);
  const sameDay = new Date(now).toDateString() === then.toDateString();
  return sameDay
    ? then.toLocaleTimeString(locale, { hour: '2-digit', minute: '2-digit' })
    : then.toLocaleDateString(locale, { day: 'numeric', month: 'short' });
}

/** The line under a kept folder's name: what it waits for, or how it went. */
export function folderLine(folder: FolderPin, now: number, locale?: string): string {
  if (folder.heldDeletes > 0) return s.folderHeldDeletes(folder.heldDeletes);
  if (!folder.hasKey || folder.status === 'auth_required') return s.folderKeyGone;
  switch (folder.status) {
    case 'holding': return s.folderHeldUploads(folder.heldUploads);
    case 'syncing': return s.folderSyncing;
    case 'queued': return folder.lastSync ? s.folderQueued : s.folderNever;
    case 'error': return folder.detail === 'local-network' ? s.folderLocalNetwork : s.folderError;
    case 'remote_missing': return s.folderGone;
    case 'local_missing': return s.folderLocalGone;
    default: return folder.lastSync ? s.folderSynced(syncedWhen(folder.lastSync, now, locale)) : s.folderNever;
  }
}

/** Files other apps saved that are only on this phone; none where the system keeps them itself (iOS), null when the phone could not say. */
export async function waitingSaves(account: string): Promise<WaitingSave[] | null> {
  if (!hasNative()) return [];
  return FilexNative.waitingSaves({ account }).then(({ saves }) => saves, () => null);
}

/** What is said of the account's files that are not on the server; null when there are none. */
export async function waitingWords(account: string): Promise<string | null> {
  if (!hasNative()) return null;
  const [saves, changes] = await Promise.all([
    waitingSaves(account),
    FilexNative.unsentChanges({ account }).catch((): Unsent => ({ unknown: true })),
  ]);
  return leftWords((saves?.length ?? 0) + (changes.uploads ?? 0) + (changes.queued ?? 0), !saves || !!changes.unknown);
}

/** `b…@example.org`: who it is, for the person it belongs to. */
export function shortEmail(email: string): string {
  const at = email.lastIndexOf('@');
  return `${[...email][0] ?? ''}…${at > 0 ? email.slice(at) : ''}`;
}

/** Signed-out accounts with files here that are not on the server, and what is said of them. */
export async function leftBehind(signedIn: readonly string[]): Promise<{ account: string; text: string }[]> {
  if (!supportsFolders()) return [];
  const { accounts } = await FilexNative.leftBehind().catch(() => ({ accounts: [] as string[] }));
  const each = await Promise.all(accounts.filter((account) => !signedIn.includes(account)).map(async (account) => (
    { account, text: await waitingWords(account) }
  )));
  return each.filter((one): one is { account: string; text: string } => one.text !== null);
}

/** ⚠ `unknown` is not none: it is said as well, unless files that wait are named already. null: nothing waits. */
export function leftWords(files: number, unknown: boolean): string | null {
  return files > 0 ? s.filesLeft(files) : unknown ? s.filesLeftUnknown : null;
}

/** How the background uploads ended. What waits for a key is not lost, and not said to be. */
export function uploadWords({ done, refused = 0 }: UploadState, failed: number): string {
  const parts = [refused > 0 ? s.uploadsWaitForKey(refused) : '', failed > 0 ? s.uploadsFailed(failed) : ''];
  return parts.filter(Boolean).join(' ') || s.uploaded(done);
}

/** The question before changes that are not on the server go. */
export function pendingWords({ uploads = 0, deletes = 0 }: Unsent): string {
  return uploads + deletes > 0 ? s.folderPending(uploads + deletes) : s.folderPendingUnknown;
}

/** The line under a file that waits. */
export function saveLine(save: WaitingSave): string {
  if (save.refused) return s.saveRefused;
  return save.unfinished ? s.saveUnfinished : s.saveWaiting;
}

/** What the person can do about a kept folder now, besides Sync now and Remove. */
export function folderChoices(folder: FolderPin): ('delete' | 'restore' | 'upload' | 'resume')[] {
  if (folder.heldDeletes > 0) return ['delete', 'restore'];
  if (!folder.hasKey || folder.status === 'auth_required') return ['resume'];
  if (folder.status === 'holding' && folder.heldUploads > 0) return ['upload'];
  return [];
}

/** A folder call's refusal in the app's words. */
export function folderError(err: unknown): string {
  const code = (err as { code?: unknown } | null)?.code;
  if (code === 'forbidden') return s.folderForbidden;
  if (code === 'unreachable') return s.folderUnreachable;
  if (code === 'refused') return s.signedOut;
  // iOS asks before a locked account's folder goes to the Files app; "no" is not a failure.
  if (code === 'cancelled') return '';
  return s.folderFailed;
}

/**
 * Where the offline tools draw: the list in the offline sheet, the bar under
 * the file view (one file selected), and the status line.
 */
export interface OfflineUi {
  list: HTMLElement;
  actions: HTMLElement;
  showSheet: () => void;
  notify: (text: string, linger?: boolean) => void;
  /** A question with two answers (src/main.ts ask). */
  ask: (text: string, yes: string, tone?: 'primary' | 'danger') => Promise<boolean>;
}

export interface OfflineTools {
  /** Opens the sheet with this account's offline files. */
  showPins: () => Promise<void>;
  /** Fetches a file and opens it in another app. */
  view: (path: string, name: string) => Promise<void>;
  /** Fetches a file and hands it to Android's share sheet. */
  send: (path: string, name: string) => Promise<void>;
}

/** Runs the button's work once at a time; a failure is said in the status line. */
function wireButton(button: HTMLButtonElement, work: () => Promise<void>, ui: OfflineUi, words: (err: unknown) => string = () => s.fileFailed): HTMLButtonElement {
  button.onclick = async () => {
    button.disabled = true;
    try {
      await work();
    } catch (err) {
      if (button.isConnected) ui.notify(words(err), true);
    } finally {
      button.disabled = false;
    }
  };
  return button;
}

/** A small text button under a kept folder (Delete on server, Bring back, ...). */
function choiceButton(label: string, tone?: 'primary' | 'secondary'): HTMLButtonElement {
  const button = document.createElement('button');
  button.type = 'button';
  if (tone) button.className = tone;
  button.textContent = label;
  return button;
}

/** A button of the bar under the file view: icon over a short label. */
function barButton(glyph: IconName, label: string): HTMLButtonElement {
  const button = document.createElement('button');
  button.type = 'button';
  const text = document.createElement('span');
  text.textContent = label;
  button.append(icon(glyph), text);
  return button;
}

async function open(fileId: string): Promise<void> {
  const { shown } = await FilexNative.openFile({ fileId });
  if (!shown) throw new Error('no viewer');
}

async function shareCopy(fileId: string): Promise<void> {
  const { shown } = await FilexNative.shareFile({ fileId });
  if (!shown) throw new Error('no share sheet');
}

/** The folder a server path is in, as the person reads it (`Files://Docs/a.pdf` → `Files › Docs`). */
export function folderOf(path: string): string {
  const m = path.match(/^([^/:]*):\/\/(.*)$/);
  const parts = (m ? m[2] : path).split('/').filter(Boolean);
  parts.pop();
  return [m?.[1], ...parts].filter(Boolean).join(' › ');
}

/** The offline list with nothing in it: what it is for, or what went wrong. */
function emptyPins(failed?: string): HTMLElement {
  const box = document.createElement('div');
  box.className = 'empty-state';
  const title = document.createElement('p');
  title.className = 'empty-title';
  title.textContent = failed ?? s.emptyPins;
  box.append(icon(failed ? 'warning' : 'pin'), title);
  if (!failed) {
    const hint = document.createElement('p');
    hint.textContent = s.emptyPinsHint;
    box.append(hint);
  }
  return box;
}

/** Called only after local unlock, even when the server is unreachable. `key` is read at each use: a new sign-in changes it. */
export function mountOfflineTools(ui: OfflineUi, account: Account, key: { token: string }, explorer?: HTMLElement): OfflineTools {
  const id = keyOf(account);
  ui.list.replaceChildren();
  ui.actions.replaceChildren();
  ui.actions.hidden = true;
  const live = () => ui.list.isConnected && ui.actions.isConnected;
  // Each action fetches the file natively with the account's key (a page
  // cannot hand a file to another app), then hands the copy on.
  const fetchFile = async (path: string, name: string, pin: boolean) => {
    ui.notify(s.downloading(name));
    try {
      const { fileId } = await FilexNative.download({ account: id, serverUrl: account.serverUrl, token: key.token, path, name, pin });
      return fileId;
    } finally {
      ui.notify('');
    }
  };
  const folderRow = (folder: FolderPin): HTMLElement => {
    const row = document.createElement('div');
    row.className = 'pin folder';
    const main = document.createElement('div');
    main.className = 'pin-row';
    const name = document.createElement('button');
    name.type = 'button';
    name.className = 'pin-open';
    const lines = document.createElement('span');
    lines.className = 'lines';
    const title = document.createElement('span');
    title.className = 'pin-name';
    title.textContent = folder.name;
    const where = document.createElement('span');
    where.className = 'pin-where';
    where.textContent = folderLine(folder, Date.now(), spokenCode());
    lines.append(title, where);
    name.append(icon('folder'), lines);
    name.title = s.folderSyncNow;
    const sync = iconButton('refresh', `${s.folderSyncNow}: ${folder.name}`);
    const remove = iconButton('remove', `${s.folderRemove}: ${folder.name}`);
    const syncNow = async () => {
      await FilexNative.syncFolders({ account: id, pinId: folder.pinId });
      await refresh();
    };
    main.append(
      wireButton(name, syncNow, ui),
      wireButton(sync, syncNow, ui),
      wireButton(remove, async () => {
        if (!(await ui.ask(s.folderRemoveConfirm(folder.name), s.folderRemove, 'danger'))) return;
        const base = { account: id, serverUrl: account.serverUrl, token: key.token, pinId: folder.pinId };
        let result = await FilexNative.releaseFolder(base);
        if (!result.removed) {
          if (!(await ui.ask(pendingWords(result), s.removeAnyway, 'danger'))) return;
          result = await FilexNative.releaseFolder({ ...base, discard: true });
        }
        if (result.removed && result.revoked && result.revoked !== 'revoked') ui.notify(s.folderKeyLeft, true);
        await refresh();
      }, ui),
    );
    row.append(main);
    const choices = folderChoices(folder);
    if (choices.length) {
      const decide = document.createElement('div');
      decide.className = 'pin-choices';
      for (const choice of choices) {
        const label = { delete: s.folderDeleteThere, restore: s.folderBringBack, upload: s.folderUpload, resume: s.folderResume }[choice];
        decide.append(wireButton(choiceButton(label, choice === 'delete' ? undefined : 'secondary'), async () => {
          if (choice === 'resume') {
            await FilexNative.resumeFolder({ account: id, serverUrl: account.serverUrl, token: key.token, pinId: folder.pinId });
          } else {
            await FilexNative.settleFolder({ account: id, pinId: folder.pinId, action: choice });
          }
          await refresh();
        }, ui, folderError));
      }
      row.append(decide);
    }
    return row;
  };
  const saveRow = (save: WaitingSave): HTMLElement => {
    const row = document.createElement('div');
    row.className = 'pin save';
    const main = document.createElement('div');
    main.className = 'pin-row pin-save';
    const lines = document.createElement('span');
    lines.className = 'lines';
    const title = document.createElement('span');
    title.className = 'pin-name';
    title.textContent = save.name;
    const where = document.createElement('span');
    where.className = 'pin-where';
    where.textContent = folderOf(save.path);
    const state = document.createElement('span');
    state.className = 'save-state';
    state.textContent = saveLine(save);
    lines.append(title, where, state);
    main.append(icon('file'), lines);
    const decide = document.createElement('div');
    decide.className = 'pin-choices';
    const base = { account: id, serverUrl: account.serverUrl, id: save.id };
    decide.append(
      wireButton(choiceButton(s.retry, 'secondary'), async () => {
        await FilexNative.retrySaves();
        ui.notify(s.saveRetrying, true);
      }, ui),
      wireButton(choiceButton(s.saveCopy, 'secondary'), async () => {
        const { saved } = await FilexNative.exportSave({ ...base, name: save.name });
        if (saved) ui.notify(s.saveCopied, true);
      }, ui),
      wireButton(choiceButton(s.saveDrop), async () => {
        if (!(await ui.ask(s.saveDropConfirm(save.name), s.saveDrop, 'danger'))) return;
        await FilexNative.dropSave(base);
        await refresh();
      }, ui),
    );
    row.append(main, decide);
    return row;
  };
  const refresh = async (): Promise<void> => {
    const [{ files }, { folders }, saves] = await Promise.all([
      FilexNative.listPins({ account: id }),
      supportsFolders()
        ? FilexNative.folderPins({ account: id }).catch(() => ({ folders: [] as FolderPin[] }))
        : { folders: [] as FolderPin[] },
      waitingSaves(id).then((all) => all ?? []),
    ]);
    if (!live()) return;
    ui.list.replaceChildren();
    if (!files.length && !folders.length && !saves.length) ui.list.append(emptyPins());
    // Only here, and nowhere else yet: first.
    for (const save of saves) ui.list.append(saveRow(save));
    for (const folder of folders) ui.list.append(folderRow(folder));
    for (const file of files) {
      const row = document.createElement('div');
      row.className = 'pin';
      const name = document.createElement('button');
      name.type = 'button';
      name.className = 'pin-open';
      // The file's name, and the folder it came from under it.
      const lines = document.createElement('span');
      lines.className = 'lines';
      const title = document.createElement('span');
      title.className = 'pin-name';
      title.textContent = file.name;
      const where = document.createElement('span');
      where.className = 'pin-where';
      where.textContent = folderOf(file.path);
      lines.append(title, where);
      name.append(icon('file'), lines);
      const remove = iconButton('remove', `${s.unpin}: ${file.name}`);
      row.append(
        wireButton(name, () => open(file.fileId), ui),
        wireButton(remove, async () => {
          await FilexNative.removePin({ account: id, fileId: file.fileId });
          await refresh();
        }, ui),
      );
      ui.list.append(row);
    }
  };
  const tools: OfflineTools = {
    showPins: async () => {
      ui.showSheet();
      await refresh().catch(() => { ui.list.replaceChildren(emptyPins(s.fileFailed)); });
    },
    view: async (path, name) => {
      const fileId = await fetchFile(path, name, false);
      if (live()) await open(fileId);
    },
    send: async (path, name) => {
      const fileId = await fetchFile(path, name, false);
      if (live()) await shareCopy(fileId);
    },
  };
  if (!supportsPins()) return tools;
  explorer?.addEventListener('selection-change', (event) => {
    ui.actions.replaceChildren();
    const detail = (event as CustomEvent).detail;
    const folder = supportsFolders() ? singleFolder(detail) : null;
    if (folder) {
      ui.actions.hidden = false;
      ui.actions.append(wireButton(barButton('pin', s.keepFolder), async () => {
        // Android 13 and later ask once, here: the sync's progress and problems are notifications.
        await FilexNative.notificationPermission().catch(() => undefined);
        const kept = await FilexNative.keepFolder({ account: id, serverUrl: account.serverUrl, token: key.token, path: folder.path });
        if (!live()) return;
        const parent = kept.parent ? kept.parent.replace(/^.*?:\/\//, '').split('/').filter(Boolean).pop() || kept.parent : '';
        ui.notify(kept.outcome === 'covered' ? s.folderCovered(parent) : kept.outcome === 'already' ? s.folderAlready(folder.basename) : s.folderKept(folder.basename), true);
      }, ui, folderError));
      return;
    }
    const file = singleFile(detail);
    ui.actions.hidden = !file;
    if (!file) return;
    const { path, basename: name } = file;
    // Download and Share are the explorer's own; it asks the host for both (main.ts).
    ui.actions.append(
      wireButton(barButton('open', s.openIn), async () => {
        const fileId = await fetchFile(path, name, false);
        if (live()) await open(fileId);
      }, ui),
      wireButton(barButton('pin', s.pin), async () => {
        await fetchFile(path, name, true);
        if (live()) ui.notify(s.pinned(name), true);
      }, ui),
    );
  });
  return tools;
}
