/**
 * "Share to filex": files another app handed over (Android ACTION_SEND /
 * SEND_MULTIPLE, see FilexNativePlugin.java) go up through the EXPLORER's own
 * upload - chunked and resumable above the chunk size, conflict naming,
 * progress, quota answers - never a second upload written here.
 *
 * ⚠ PoC seam: the explorer has no public "upload these files" method yet, so
 * the shared files are handed to it as a drop on its root (the path a file
 * dragged in from the desktop takes, core lib/dropUpload.ts → takeDrop).
 * docs/PLAN.md proposes `uploadFiles(files, path?)` on the element's exposed
 * API instead (FileExplorer.vue defineExpose), which a planned "Send to
 * filex" in the desktop app needs as well.
 */
import { Capacitor } from '@capacitor/core';
import { FilexNative, hasNative, type SharedFile } from './native';
import { s } from './strings';

let pending: SharedFile[] = [];
let skipped = 0;
let uploading = false;

/** Says a failure where the app says file news (the status line), not in an English alert(). */
let say: (text: string, linger?: boolean) => void = () => undefined;

export async function initShare(explorer: () => HTMLElement | null, notify?: (text: string, linger?: boolean) => void): Promise<void> {
  if (!hasNative()) return;
  if (notify) say = notify;
  const collect = async () => {
    const got = await FilexNative.takeShared();
    offer(got.files, got.skipped, explorer);
  };
  await FilexNative.addListener('shared', () => void collect());
  await collect();
}

function bar(): HTMLElement {
  return document.getElementById('share-bar') as HTMLElement;
}

function offer(files: SharedFile[], nSkipped: number, explorer: () => HTMLElement | null): void {
  if (!files.length && !nSkipped) return;
  // Keep incoming files on the local side, even while a site is open.
  const fallback = document.getElementById('fallback') as HTMLDetailsElement | null;
  if (fallback) fallback.open = true;
  pending = pending.concat(files);
  skipped += nSkipped;
  render(explorer);
}

function render(explorer: () => HTMLElement | null): void {
  const el = bar();
  (el.querySelector('[data-share-title]') as HTMLElement).textContent = s.shareTitle(pending.length);
  (el.querySelector('[data-share-body]') as HTMLElement).textContent =
    s.shareBody + (skipped ? ` ${s.shareSkipped(skipped)}` : '');
  const up = el.querySelector('[data-share-upload]') as HTMLButtonElement;
  const no = el.querySelector('[data-share-dismiss]') as HTMLButtonElement;
  up.textContent = s.uploadHere;
  no.textContent = s.dismiss;
  up.disabled = uploading || pending.length === 0;
  no.disabled = uploading;
  up.onclick = () => void uploadHere(explorer);
  no.onclick = () => { if (!uploading) void clear(); };
  el.hidden = !pending.length && !skipped;
}

async function clear(): Promise<void> {
  const paths = pending.map((f) => f.path);
  pending = [];
  skipped = 0;
  bar().hidden = true;
  if (paths.length) await FilexNative.releaseShared({ paths }).catch(() => undefined);
}

async function asFile(f: SharedFile): Promise<File> {
  const res = await fetch(Capacitor.convertFileSrc(f.path));
  if (!res.ok) throw new Error(`cannot read ${f.name} (${res.status})`);
  const blob = await res.blob();
  return new File([blob], f.name, { type: f.mime || blob.type || 'application/octet-stream' });
}

async function uploadHere(explorer: () => HTMLElement | null): Promise<void> {
  const root = explorer()?.querySelector('.fe');
  if (uploading || !root || !pending.length) return;
  uploading = true;
  // offer() appends to a new array. Only the confirmed prefix may be consumed.
  const batch = pending;
  const unreadable = skipped;
  render(explorer);
  try {
    const files = await Promise.all(batch.map(asFile));
    // Do not deliver to a different account if the view changed during the read.
    if (explorer()?.querySelector('.fe') !== root) return;
    const dt = new DataTransfer();
    for (const file of files) dt.items.add(file);
    root.dispatchEvent(new DragEvent('drop', { dataTransfer: dt, bubbles: true, cancelable: true }));
    pending = pending.slice(batch.length);
    skipped -= unreadable;
    await FilexNative.releaseShared({ paths: batch.map((item) => item.path) }).catch(() => undefined);
  } catch {
    say(s.fileFailed, true);
  } finally {
    uploading = false;
    render(explorer);
  }
}
