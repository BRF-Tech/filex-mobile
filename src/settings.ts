/**
 * What the app does in the background, over the file view: the camera backup
 * and the notifications of the open account, and one choice for all of them
 * (only on Wi-Fi). A part the phone's build cannot do is not shown. Every
 * change goes to the native side at once, and the switches show what it
 * answered, never what was only asked for.
 */
import { Capacitor } from '@capacitor/core';
import { FilexNative, hasNative, type BackupState, type FilesAppState, type PushState, type SyncOptions } from './native';
import { pendingWords } from './offline';
import { s, spokenCode } from './strings';

interface Host {
  /** The open account's key (src/account.ts keyOf). */
  account: () => string | null;
  /** The folder on screen. */
  folder: () => string;
  ask: (text: string, yes: string, tone: 'danger') => Promise<boolean>;
}

/** What the backup is at, in one or two sentences. */
export function backupWords(state: BackupState, when: (ms: number) => string): string {
  const left = state.keyLeft ? s.backupKeyLeft : '';
  if (!state.enabled) return left;
  if (state.access === 'none') return [s.backupNoAccess, left].filter(Boolean).join(' ');
  const now = state.state === 'running' ? s.backupRunning(state.pending)
    : state.state === 'error' ? (state.localNetwork ? s.backupLocalNetwork : s.backupError)
      : state.pending > 0 ? s.backupWaiting(state.pending)
        : state.lastRun ? s.backupDone(when(state.lastRun)) : s.backupNever;
  return [now, state.failed > 0 ? s.backupFailed(state.failed) : '', state.access === 'some' ? s.backupSome : '', left].filter(Boolean).join(' ');
}

/** `asked`, unless the event said meanwhile how it went with the key that was left: that ends behind the answer. */
export const withHeard = (asked: BackupState | null, heard: BackupState | null): BackupState | null =>
  (asked && heard ? { ...asked, keyLeft: heard.keyLeft } : asked);

/** Why notifications are not coming, or the app that brings them. */
export function pushWords(state: PushState): string {
  switch (state.reason) {
    case 'server': return s.pushServer;
    case 'no-distributor': return s.pushNoDistributor;
    case 'permission': return s.pushPermission;
    case 'failed': return s.pushFailed;
    case 'left': return s.pushLeft;
    default: return state.enabled && state.distributor ? s.pushThrough(state.distributor) : '';
  }
}

/** The native side's refusals of a setting. */
export function refusalWords(code: unknown): string {
  switch (code) {
    case 'permission': return s.backupNoAccess;
    case 'encrypted': return s.backupEncrypted;
    case 'forbidden': return s.uploadForbidden;
    case 'refused': return s.signedOut;
    case 'unreachable': return s.folderUnreachable;
    default: return s.setFailed;
  }
}

export function mountSettings(host: Host): { open: () => Promise<void>; close: () => void; name: () => Promise<void> } {
  const $ = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;
  const box = (id: string) => $<HTMLInputElement>(id);
  const when = (ms: number) => new Date(ms).toLocaleString(spokenCode(), { dateStyle: 'medium', timeStyle: 'short' });
  let backup: BackupState | null = null;
  let push: PushState | null = null;
  let sync: SyncOptions | null = null;
  let files: FilesAppState | null = null;
  /** The last event of the open account since `look` or `open` asked. */
  let heard: BackupState | null = null;
  let busy = false;
  let wired = false;

  /** Nothing on the screen or its menu entry speaks of a backup this build does not have. */
  function title(): void {
    const without = !!backup && !backup.supported;
    const words = without ? s.settingsNoBackup : s.settings;
    // On iOS the system decides when such a save goes.
    $('set-wifi-hint').textContent = [without ? s.setWifiHintNoBackup : s.setWifiHint, Capacitor.getPlatform() === 'ios' ? '' : s.setWifiSaves].join(' ').trim();
    // Android copies the camera folder, iOS the whole photo library (BackupPhotos.swift).
    $('set-backup-hint').textContent = Capacitor.getPlatform() === 'ios' ? s.setBackupHintIos : s.setBackupHint;
    $('settings-title').textContent = words;
    $('menu-settings').querySelector('[data-s]')!.textContent = words;
  }

  async function name(): Promise<void> {
    const accountId = host.account();
    if (!accountId) return;
    backup = await FilexNative.getBackup({ accountId }).catch(() => null);
    title();
  }

  function paint(): void {
    title();
    $('set-backup').hidden = !backup?.supported;
    $('set-push').hidden = !push?.supported;
    $('set-sync').hidden = !sync;
    $('set-files').hidden = !files;
    if (backup) {
      box('set-backup-on').checked = backup.enabled;
      $('set-folder').textContent = backup.folder;
      // The choice for everything covers the backup's own.
      box('set-backup-wifi').checked = backup.wifiOnly || !!sync?.wifiOnly;
      box('set-backup-charging').checked = backup.chargingOnly;
      box('set-backup-videos').checked = backup.includeVideos;
      const words = backupWords(backup, when);
      $('set-backup-state').textContent = words;
      $('set-backup-line').hidden = !words;
      $('set-backup-now').hidden = !backup.enabled;
    }
    if (push) {
      box('set-push-on').checked = push.enabled;
      const words = pushWords(push);
      $('set-push-why').hidden = !words;
      $('set-push-why').querySelector('span')!.textContent = words;
    }
    if (sync) box('set-wifi').checked = sync.wifiOnly;
    for (const control of $('settings-body').querySelectorAll<HTMLInputElement | HTMLButtonElement>('input, button')) control.disabled = busy;
    if (sync?.wifiOnly) box('set-backup-wifi').disabled = true;
    if (files) {
      box('set-files-on').checked = files.enabled;
      box('set-files-on').disabled = busy || !files.supported;
      $('set-files-hint').textContent = files.supported ? s.setFilesHint : s.setFilesLocked;
    }
  }

  /** One change at a time; a refusal is said and the switches go back to what holds. */
  async function change(step: (accountId: string) => Promise<void>): Promise<void> {
    const accountId = host.account();
    if (busy || !accountId) return paint();
    busy = true;
    $('settings-error').textContent = '';
    paint();
    try {
      await step(accountId);
    } catch (err) {
      $('settings-error').textContent = refusalWords((err as { code?: unknown } | null)?.code);
      $('settings-error').scrollIntoView({ block: 'nearest' });
    } finally {
      busy = false;
      paint();
    }
  }

  const setBackup = (over: Partial<BackupState>) => change(async (accountId) => {
    if (!backup) return;
    const { enabled, folder, wifiOnly, chargingOnly, includeVideos } = { ...backup, ...over };
    backup = await FilexNative.setBackup({ accountId, enabled, folder, wifiOnly, chargingOnly, includeVideos });
  });

  async function look(accountId: string): Promise<BackupState | null> {
    heard = null;
    const asked = await FilexNative.getBackup({ accountId });
    return withHeard(asked, heard);
  }

  function wire(): void {
    wired = true;
    const on = (id: string, fn: (checked: boolean) => void) => box(id).addEventListener('change', () => fn(box(id).checked));
    on('set-backup-on', (enabled) => void setBackup({ enabled }));
    on('set-backup-wifi', (wifiOnly) => void setBackup({ wifiOnly }));
    on('set-backup-charging', (chargingOnly) => void setBackup({ chargingOnly }));
    on('set-backup-videos', (includeVideos) => void setBackup({ includeVideos }));
    $('set-folder-here').addEventListener('click', () => {
      const folder = host.folder();
      if (!/^[^:/]+:\/\/(?!\.)/.test(folder)) {
        $('settings-error').textContent = s.setFolderNone;
        return;
      }
      void setBackup({ folder });
    });
    $('set-backup-now').addEventListener('click', () => void change(async (accountId) => {
      await FilexNative.backupNow({ accountId });
      backup = await look(accountId);
    }));
    on('set-push-on', (enabled) => void change(async (accountId) => {
      push = await FilexNative.setPush({ accountId, enabled });
    }).then(() => {
      // Why it did not turn on stands under the switch, below the screen's edge on a small phone.
      if (!$('set-push-why').hidden) $('set-push-why').scrollIntoView({ block: 'nearest' });
    }));
    on('set-files-on', (enabled) => void change(async (account) => {
      let now = await FilexNative.setFilesApp({ account, enabled });
      if (!enabled && now.enabled && (now.uploads || now.unknown) && (await host.ask(pendingWords(now), s.removeAnyway, 'danger'))) {
        now = await FilexNative.setFilesApp({ account, enabled, discard: true });
      }
      files = now;
      if (now.keysLeft) $('settings-error').textContent = s.keysLeft;
    }));
    on('set-wifi', (wifiOnly) => void change(async (accountId) => {
      sync = await FilexNative.setSyncOptions({ wifiOnly });
      backup = await look(accountId).catch(() => backup);
    }));
    void FilexNative.addListener('backupState', (state) => {
      if (state.accountId && state.accountId !== host.account()) return;
      heard = state;
      if (!backup || $('settings-sheet').hidden) return;
      backup = { ...backup, ...state };
      // A change under way paints when it is through.
      if (!busy) paint();
    });
  }

  const close = () => { $('settings-sheet').hidden = true; };

  async function open(): Promise<void> {
    const accountId = host.account();
    if (!accountId || !hasNative()) return;
    if (!wired) wire();
    $('settings-error').textContent = '';
    heard = null;
    // A build without one of them refuses the call: that part stays hidden.
    [backup, push, sync, files] = await Promise.all([
      FilexNative.getBackup({ accountId }).catch(() => null),
      FilexNative.getPush({ accountId }).catch(() => null),
      FilexNative.getSyncOptions().catch(() => null),
      FilexNative.getFilesApp({ account: accountId }).catch(() => null),
    ]);
    if (host.account() !== accountId) return;
    backup = withHeard(backup, heard);
    paint();
    $('settings-sheet').hidden = false;
    $('settings-body').scrollTop = 0;
    $('settings-close').focus();
  }

  return { open, close, name };
}
