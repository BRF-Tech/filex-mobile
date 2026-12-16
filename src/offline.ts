import { Capacitor } from '@capacitor/core';
import { keyOf, type Account } from './account';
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

function action(label: string, run: () => Promise<void>): HTMLButtonElement {
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = label;
  button.onclick = async () => {
    button.disabled = true;
    try {
      await run();
    } catch {
      if (button.isConnected) alert(s.fileFailed);
    } finally {
      button.disabled = false;
    }
  };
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

/** Called only after local unlock, even when the server is unreachable. */
export function mountOfflineTools(host: HTMLElement, account: Account, token: string, explorer?: HTMLElement): void {
  host.replaceChildren();
  if (!supportsPins()) return;
  const id = keyOf(account);
  const panel = document.createElement('section');
  const selection = document.createElement('div');
  selection.className = 'row';
  const list = document.createElement('div');
  const refresh = async () => {
    const { files } = await FilexNative.listPins({ account: id });
    if (!panel.isConnected) return;
    list.replaceChildren();
    if (!files.length) list.textContent = s.emptyPins;
    for (const file of files) {
      const row = document.createElement('div');
      row.className = 'row';
      row.append(action(file.path, () => open(file.fileId)), action(s.unpin, async () => {
        await FilexNative.removePin({ account: id, fileId: file.fileId });
        await refresh();
      }));
      list.append(row);
    }
  };
  const toggle = action(s.offline, async () => {
    list.hidden = !list.hidden;
    if (!list.hidden) await refresh();
  });
  list.hidden = !!explorer;
  panel.append(toggle, selection, list);
  host.append(panel);
  if (!explorer) void refresh().catch(() => { list.textContent = s.fileFailed; });
  explorer?.addEventListener('selection-change', (event) => {
    selection.replaceChildren();
    const file = singleFile((event as CustomEvent).detail);
    if (!file) return;
    // Each action fetches the file natively with the account's key (a page
    // cannot hand a file to another app), then hands the copy on.
    const fetchFile = async (pin: boolean) => (await FilexNative.download({
      account: id, serverUrl: account.serverUrl, token, path: file.path, name: file.basename, pin,
    })).fileId;
    const then = (next: (fileId: string) => Promise<void>) => async () => {
      const fileId = await fetchFile(false);
      if (panel.isConnected) await next(fileId);
    };
    // Download is the explorer's own (src/save.ts gives it the save dialog).
    selection.append(
      action(s.openIn, then(open)),
      action(s.share, then(shareCopy)),
      action(s.pin, async () => {
        await fetchFile(true);
        if (!panel.isConnected) return;
        list.hidden = false;
        await refresh();
      }),
    );
  });
}
