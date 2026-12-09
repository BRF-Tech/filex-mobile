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

export async function initShare(explorer: () => HTMLElement | null): Promise<void> {
  if (!hasNative()) return;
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
  pending = pending.concat(files);
  skipped += nSkipped;
  const el = bar();
  (el.querySelector('[data-share-title]') as HTMLElement).textContent = s.shareTitle(pending.length);
  (el.querySelector('[data-share-body]') as HTMLElement).textContent =
    s.shareBody + (skipped ? ` ${s.shareSkipped(skipped)}` : '');
  const up = el.querySelector('[data-share-upload]') as HTMLButtonElement;
  const no = el.querySelector('[data-share-dismiss]') as HTMLButtonElement;
  up.textContent = s.uploadHere;
  no.textContent = s.dismiss;
  up.disabled = pending.length === 0;
  up.onclick = () => void uploadHere(explorer());
  no.onclick = () => void clear();
  el.hidden = false;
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

async function uploadHere(explorer: HTMLElement | null): Promise<void> {
  const root = explorer?.querySelector('.fe');
  if (!root || !pending.length) return;
  const files = await Promise.all(pending.map(asFile));
  const dt = new DataTransfer();
  for (const file of files) dt.items.add(file);
  // The explorer reads the DataTransfer synchronously inside its drop
  // handler (takeDrop), uploads into the folder it shows and reports
  // progress in its own toasts.
  root.dispatchEvent(new DragEvent('drop', { dataTransfer: dt, bubbles: true, cancelable: true }));
  await clear();
}
