/**
 * Downloads from the file view. The explorer saves a file through the File
 * System Access API's `showSaveFilePicker` when the page has it, and through a
 * link to a blob otherwise; an Android WebView has neither a save dialog nor a
 * download manager, so the link would do nothing. This puts the system's own
 * save dialog (Storage Access Framework, native side) behind
 * `showSaveFilePicker`: the person picks where the file goes (Downloads
 * first), then the explorer writes it there in pieces as it arrives, without
 * holding the whole file in the page.
 *
 * Only the parts of the API the explorer calls: the picker's
 * `suggestedName`, the handle's `createWritable` and `remove`, the stream's
 * `write`, `close` and `abort`.
 */
import { Capacitor } from '@capacitor/core';
import { FilexNative, hasNative } from './native';

/** Each write crosses the bridge as base64 in pieces of at most this many bytes. */
export const PIECE = 512 * 1024;

export function toBase64(bytes: Uint8Array): string {
  let text = '';
  for (let i = 0; i < bytes.length; i += 0x8000) text += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(text);
}

/** What a FileSystemWritableFileStream's write takes, appending writes only. */
async function bytesOf(data: unknown): Promise<Uint8Array> {
  if (typeof data === 'string') return new TextEncoder().encode(data);
  if (data instanceof Blob) return new Uint8Array(await data.arrayBuffer());
  if (data instanceof ArrayBuffer) return new Uint8Array(data);
  if (ArrayBuffer.isView(data)) return new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
  if (data && typeof data === 'object') {
    const params = data as { type?: unknown; data?: unknown };
    if (params.type !== undefined && params.type !== 'write') throw new DOMException('only appending writes', 'NotSupportedError');
    if (params.data === undefined || params.data === null) throw new TypeError('nothing to write');
    return bytesOf(params.data);
  }
  throw new TypeError('cannot write this');
}

/** The name the dialog suggests: no folders, no control characters. */
export function suggestedName(name: unknown): string {
  const clean = typeof name === 'string'
    ? name.replace(/\p{Cc}/gu, '').split(/[\\/]/).pop()!.trim()
    : '';
  return clean && clean !== '.' && clean !== '..' ? clean : 'download';
}

export interface SaveBridge {
  pickSaveTarget(options: { name: string }): Promise<{ targetId?: string }>;
  targetWrite(options: { targetId: string; data: string }): Promise<void>;
  targetClose(options: { targetId: string }): Promise<void>;
  targetAbort(options: { targetId: string }): Promise<void>;
}

export function savePicker(bridge: SaveBridge) {
  return async (options?: { suggestedName?: string }) => {
    const name = suggestedName(options?.suggestedName);
    const { targetId } = await bridge.pickSaveTarget({ name });
    if (!targetId) throw new DOMException('The user aborted a request.', 'AbortError');
    let done = false;
    const abort = async () => {
      if (done) return;
      done = true;
      await bridge.targetAbort({ targetId });
    };
    return {
      kind: 'file' as const,
      name,
      async createWritable() {
        return {
          async write(data: unknown) {
            if (done) throw new DOMException('closed', 'InvalidStateError');
            const bytes = await bytesOf(data);
            for (let at = 0; at < bytes.length; at += PIECE) {
              await bridge.targetWrite({ targetId, data: toBase64(bytes.subarray(at, at + PIECE)) });
            }
          },
          async close() {
            if (done) return;
            done = true;
            await bridge.targetClose({ targetId });
          },
          abort,
        };
      },
      remove: abort,
    };
  };
}

/**
 * The server path a link downloads, when it is this server's own download
 * link (`<server>/api/files/manager?action=download&path=…`), else null.
 */
export function downloadPathOf(url: unknown, server: string | null): string | null {
  if (!server || (typeof url !== 'string' && !(url instanceof URL))) return null;
  let link: URL;
  let base: URL;
  try {
    base = new URL(server.endsWith('/') ? server : `${server}/`);
    link = new URL(String(url), base);
  } catch {
    return null;
  }
  if (link.origin !== base.origin || !link.pathname.startsWith(base.pathname)) return null;
  if (link.pathname.slice(base.pathname.length) !== 'api/files/manager') return null;
  if (link.searchParams.get('action') !== 'download') return null;
  return link.searchParams.get('path') || null;
}

/** The file name at the end of a server path (`Files://Docs/a.pdf` → `a.pdf`). */
export function baseName(path: string): string {
  return suggestedName(path.replace(/^[^/]*:\/\//, '').split('/').filter(Boolean).pop());
}

/**
 * The explorer's Download of a single file opens the server's download link
 * in a new window. In a browser the session cookie signs that request; this
 * app signs in with a key in a header, which a new window does not carry,
 * and Android would hand the link to the browser. A link to this server's
 * download goes to `download` instead; every other window opens as before.
 */
export function interceptDownloads(server: () => string | null, download: (path: string) => void): void {
  const open = window.open.bind(window);
  window.open = ((url?: string | URL, target?: string, features?: string) => {
    const path = downloadPathOf(url, server());
    if (path === null) return open(url, target, features);
    download(path);
    return null;
  }) as typeof window.open;
}

/** Android only, with the native bridge; a browser keeps its own. */
export function installSavePicker(): void {
  if (!hasNative() || Capacitor.getPlatform() !== 'android') return;
  Object.defineProperty(window, 'showSaveFilePicker', {
    configurable: true,
    writable: true,
    value: savePicker(FilexNative),
  });
}
