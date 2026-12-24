/**
 * "Share to filex": files another app handed over (Android ACTION_SEND /
 * SEND_MULTIPLE, see FilexNativePlugin.java) go to the folder on screen.
 *
 * In the background where the phone can (`uploadInBackground`: it goes on
 * with the app closed). Where it cannot - an encrypted folder, whose key only
 * the page holds, no folder on screen, a platform without it - through the
 * EXPLORER's own upload (`uploadFiles` on the element, filex 0.70), which
 * also says why when nothing can go there.
 */
import { Capacitor } from '@capacitor/core';
import { FilexNative, hasNative, type SharedFile } from './native';
import { s } from './strings';

let find: FindExplorer | null = null;
let pending: SharedFile[] = [];
let skipped = 0;
let uploading = false;

/** The mounted explorer, as far as this file needs it. */
type Explorer = { uploadFiles?: (files: File[], path?: string) => Promise<boolean> };
type FindExplorer = () => Explorer | null;

/** Hands the cached copies to the phone's background upload; false: it did not take them. */
type Background = (paths: string[]) => Promise<boolean>;
let background: Background = async () => false;

/** Says a failure where the app says file news (the status line), not in an English alert(). */
let say: (text: string, linger?: boolean) => void = () => undefined;

export async function initShare(explorer: FindExplorer, notify?: (text: string, linger?: boolean) => void, inBackground?: Background): Promise<void> {
  if (!hasNative()) return;
  find = explorer;
  if (inBackground) background = inBackground;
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

function offer(files: SharedFile[], nSkipped: number, explorer: FindExplorer): void {
  if (!files.length && !nSkipped) return;
  // Keep incoming files on the local side, even while a site is open.
  const fallback = document.getElementById('fallback') as HTMLDetailsElement | null;
  if (fallback) fallback.open = true;
  pending = pending.concat(files);
  skipped += nSkipped;
  render(explorer);
}

/** The bar again, after the app's language changed. */
export function sayShareAgain(): void {
  if (find && !bar().hidden) render(find);
}

function render(explorer: FindExplorer): void {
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

async function uploadHere(explorer: FindExplorer): Promise<void> {
  const target = explorer();
  if (uploading || !target?.uploadFiles || !pending.length) return;
  uploading = true;
  // offer() appends to a new array. Only the confirmed prefix may be consumed.
  const batch = pending;
  const unreadable = skipped;
  render(explorer);
  try {
    if (await background(batch.map((item) => item.path))) {
      // The copies are the phone's now: nothing to release here.
      pending = pending.slice(batch.length);
      skipped -= unreadable;
      return;
    }
    const files = await Promise.all(batch.map(asFile));
    // Do not deliver to a different account if the view changed during the read.
    if (explorer() !== target) return;
    // False: nothing was sent, and the explorer has said why (a read-only
    // folder, no quota). The files stay, for another folder.
    if (!(await target.uploadFiles(files))) return;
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
