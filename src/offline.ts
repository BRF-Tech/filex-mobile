import { Capacitor } from '@capacitor/core';
import { keyOf, type Account } from './account';
import { icon, iconButton, type IconName } from './icons';
import { FilexNative, hasNative } from './native';
import { s } from './strings';

export const supportsPins = () => hasNative() && Capacitor.isNativePlatform();

interface FileSelection { path: string; basename: string; type: string }

/** Vue wraps the emitted argument list around the selection array. */
export function singleFile(detail: unknown): FileSelection | null {
  const items = Array.isArray(detail) ? detail[0] : null;
  if (!Array.isArray(items) || items.length !== 1) return null;
  const item = items[0];
  return item?.type === 'file' && typeof item.path === 'string' && item.path &&
    typeof item.basename === 'string' && item.basename ? item : null;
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
}

export interface OfflineTools {
  /** Opens the sheet with this account's offline files. */
  showPins: () => Promise<void>;
  /** Fetches a file and hands it to Android's share sheet. */
  send: (path: string, name: string) => Promise<void>;
}

/** Runs the button's work once at a time; a failure is said in the status line. */
function wireButton(button: HTMLButtonElement, work: () => Promise<void>, ui: OfflineUi): HTMLButtonElement {
  button.onclick = async () => {
    button.disabled = true;
    try {
      await work();
    } catch {
      if (button.isConnected) ui.notify(s.fileFailed, true);
    } finally {
      button.disabled = false;
    }
  };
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

/** Called only after local unlock, even when the server is unreachable. */
export function mountOfflineTools(ui: OfflineUi, account: Account, token: string, explorer?: HTMLElement): OfflineTools {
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
      const { fileId } = await FilexNative.download({ account: id, serverUrl: account.serverUrl, token, path, name, pin });
      return fileId;
    } finally {
      ui.notify('');
    }
  };
  const refresh = async () => {
    const { files } = await FilexNative.listPins({ account: id });
    if (!live()) return;
    ui.list.replaceChildren();
    if (!files.length) ui.list.append(emptyPins());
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
    send: async (path, name) => {
      const fileId = await fetchFile(path, name, false);
      if (live()) await shareCopy(fileId);
    },
  };
  if (!supportsPins()) return tools;
  explorer?.addEventListener('selection-change', (event) => {
    ui.actions.replaceChildren();
    const file = singleFile((event as CustomEvent).detail);
    ui.actions.hidden = !file;
    if (!file) return;
    const { path, basename: name } = file;
    // Download is the explorer's own (src/save.ts gives it the save dialog).
    ui.actions.append(
      wireButton(barButton('open', s.openIn), async () => {
        const fileId = await fetchFile(path, name, false);
        if (live()) await open(fileId);
      }, ui),
      wireButton(barButton('share', s.share), () => tools.send(path, name), ui),
      wireButton(barButton('pin', s.pin), async () => {
        await fetchFile(path, name, true);
        if (live()) ui.notify(s.pinned(name), true);
      }, ui),
    );
  });
  return tools;
}
