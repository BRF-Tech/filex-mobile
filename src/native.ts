/**
 * The app's one native bridge (android/…/FilexNativePlugin.java,
 * ios/App/App/FilexNativePlugin.swift).
 *
 * Only what a WebView cannot do lives behind it:
 *  - files another app shared to filex (Android ACTION_SEND / SEND_MULTIPLE;
 *    iOS needs a Share Extension target, see docs/PLAN.md);
 *  - the account's token, kept in the Android Keystore / iOS Keychain and
 *    never in the WebView's storage;
 *  - files on the phone: the save dialog, open in another app, share, save offline;
 *  - folders kept on the phone, synced in the background and shown in the Files app.
 *
 * Everything else - browsing, previews, upload, sharing links - is the shared
 * `<filex-explorer>`.
 */
import { Capacitor, registerPlugin, type PluginListenerHandle } from '@capacitor/core';

/** One file another app handed over, copied into the app's cache by the native side. */
export interface SharedFile {
  fileId?: string;
  /** Absolute path of the cached copy (read it through Capacitor.convertFileSrc). */
  path: string;
  name: string;
  mime: string;
  size: number;
}

/**
 * A server folder kept on this phone (android/…/sync/FolderSync.kt): synced
 * both ways in the background with a key of its own, shown in the Files app.
 */
export interface FolderPin {
  pinId: number;
  /** The server path, `Files://Docs`. */
  path: string;
  name: string;
  status: 'idle' | 'queued' | 'syncing' | 'error' | 'remote_missing' | 'local_missing' | 'holding' | 'auth_required';
  detail?: string;
  /** When a pass last finished (ms since the epoch). */
  lastSync?: number;
  /** Bytes of the copy on this phone. */
  bytes: number;
  /** Files only on this phone that wait before a first upload. */
  heldUploads: number;
  /** Files deleted on this phone that wait before they are deleted on the server. */
  heldDeletes: number;
  /** False when the folder has no key of its own here any more. */
  hasKey: boolean;
}

/**
 * The camera-roll backup of one account: its photos, old and new (and videos, when asked),
 * go to one folder on its server, in the background. Off until turned on.
 */
export interface BackupSettings {
  enabled: boolean;
  /** The server folder, `Files://Camera/Pixel 8`. */
  folder: string;
  wifiOnly: boolean;
  chargingOnly: boolean;
  includeVideos: boolean;
}

export interface BackupState extends BackupSettings {
  /** False where this build or phone cannot do it; the rest is then the defaults. */
  supported: boolean;
  /** When a pass last finished (ms since the epoch), null before the first. */
  lastRun: number | null;
  /** Photos found on the phone and not on the server yet. */
  pending: number;
  uploaded: number;
  failed: number;
  /** A key it no longer uses is still valid on the server, which was away; tried again whenever the state is asked for, and `backupState` says how that ended. */
  keyLeft?: boolean;
  /** Whose state it is (the event says it too). */
  accountId?: string;
  /** Android 14 and iOS let a person allow only some photos: `some` backs up just those. */
  access?: 'all' | 'some' | 'none';
  /** `waiting`: for Wi-Fi, for the charger or for the photo permission. */
  state: 'off' | 'idle' | 'running' | 'waiting' | 'error';
  /** Android 17: the last pass stopped, as the app may not use the local network the server is on. */
  localNetwork?: boolean;
}

/** Background transfers and folder sync of every account on this phone. */
export interface SyncOptions {
  wifiOnly: boolean;
}

/** The account's whole server in the phone's Files app, beside its kept folders. */
export interface FilesAppState {
  /** False while the account is behind the lock on iOS, which cannot take a place out of the Files app for a while. */
  supported: boolean;
  enabled: boolean;
  /** Turned off just now, and a key of it could not be ended on the server. */
  keysLeft?: boolean;
}

/** Changes made on this phone that the server does not have. ⚠ `unknown`: it could not be told, which is not none. */
export interface Unsent {
  uploads?: number;
  deletes?: number;
  /** Uploads the person started that are not through: signing out cancels them. */
  queued?: number;
  unknown?: boolean;
}

/** A file another app saved through the Files app that the server does not have yet. Android; iOS keeps such files itself and names none. */
export interface WaitingSave {
  id: string;
  name: string;
  path: string;
  /** The app stopped before it was through: it goes beside the file. */
  unfinished: boolean;
  /** The server said no: it waits for the person. */
  refused: boolean;
  made: number;
}

/** The uploads going on in the background, of every account together. */
export interface UploadState {
  active: boolean;
  /** Of `total` files, in this run. */
  done: number;
  total: number;
  failed: number;
  /** Still on the phone: the server no longer accepts their key. They go on once the account is open again. */
  refused?: number;
}

/** Notifications of one account while the app is closed. */
export interface PushState {
  supported: boolean;
  enabled: boolean;
  /**
   * Why it is not on, when it is not: `server` (its filex does not offer it),
   * `no-distributor` (Android: no UnifiedPush app installed), `permission`
   * (notifications are off for the app), `failed` (the registration did not
   * go through). `left`: just turned off, and the server could not be told.
   * Null when nothing is wrong.
   */
  reason: 'server' | 'no-distributor' | 'permission' | 'failed' | 'left' | null;
  /** Android: the UnifiedPush app that carries them. Null on iOS (APNs). */
  distributor: string | null;
}

/**
 * `id`: the server's notification, where the push did not say the path (Web
 * Push carries none): GET /api/notifications has it (src/notification.ts).
 */
export interface OpenedNotification {
  accountId: string;
  path: string;
  id?: number;
}

export interface FilexNativePlugin {
  /**
   * The sign-in page in the system browser. iOS: ASWebAuthenticationSession
   * hands completion to App.appUrlOpen. Android: a Custom Tab; the filex://auth
   * link brings the app back.
   */
  openAuth(options: { url: string }): Promise<void>;
  closeAuth(): Promise<void>;
  /**
   * Android 17 and later: whether the app may connect to this server. False
   * only for one on the local network without the permission; `ask` puts
   * Android's question (src/local-network.ts says why first). Always
   * allowed on iOS, which asks by itself.
   */
  localNetwork(options: { serverUrl: string; ask: boolean }): Promise<{ allowed: boolean }>;
  /** The app's page in the phone's settings. */
  openAppSettings(): Promise<void>;
  authenticate(options: { reason: string }): Promise<{ verified: boolean }>;
  /** Only an app-owned opaque identifier; never a path or URL. */
  openFile(options: { fileId: string }): Promise<{ shown: boolean }>;
  /**
   * Isolated, bridge-free surface. Never pass the account's persistent token.
   * `stopped`: its renderer crashed or was killed for memory (Android).
   */
  openExplorer(options: { serverUrl: string }): Promise<{ shown: boolean; stopped?: boolean }>;
  /**
   * Android, read once after a restart: the live site's renderer stopped and
   * took the page with it, so the app started over at Connect.
   */
  takeLiveNotice(): Promise<{ stopped: boolean }>;
  /** The files shared since the last call (and how many items could not be read); each is handed out once. */
  takeShared(): Promise<{ files: SharedFile[]; skipped: number }>;
  /** Deletes the cached copies once they are uploaded or dismissed. */
  releaseShared(options: { paths: string[] }): Promise<void>;
  /** A share arrived (kept until a listener is there); collect it with takeShared(). */
  addListener(event: 'shared', fn: () => void): Promise<PluginListenerHandle>;

  /** Stores the token under the platform keystore. Rejects when the keystore is unavailable. */
  saveToken(options: { account: string; serverUrl: string; token: string; biometric?: boolean }): Promise<void>;
  download(options: { account: string; serverUrl: string; token: string; path: string; name: string; pin?: boolean }): Promise<{ fileId: string }>;
  listPins(options: { account: string }): Promise<{ files: { fileId: string; path: string; name: string; size: number }[] }>;
  removePin(options: { account: string; fileId: string }): Promise<void>;
  /**
   * Rejects with code `invalidated` when the phone's biometrics or screen lock
   * changed: Android voided the key, the stored tokens sealed with it are gone.
   */
  loadToken(options: { account: string }): Promise<{ token: string | null }>;
  deleteToken(options: { account: string }): Promise<void>;
  /** Whether the lock can work here: `none-enrolled` = no screen lock; `unknown` on Android 9 and 10 (the prompt will say). */
  biometricStatus(): Promise<{ status: 'available' | 'none-enrolled' | 'unavailable' | 'unknown' }>;
  /**
   * The system bars over the page: light icons over a dark page, and `color`
   * (#rrggbb) behind them where the page does not reach under them (older
   * Android WebViews keep the page between the bars).
   */
  setBarStyle(options: { dark: boolean; color?: string }): Promise<void>;
  /** The name the server lists this phone's key under ("filex Android - Google Pixel 8"). */
  deviceLabel(): Promise<{ label: string }>;
  /** The system share sheet for a downloaded file. */
  shareFile(options: { fileId: string }): Promise<{ shown: boolean }>;
  /** The explorer's Download of a server file: the save dialog, then the file fetched with the key into it. */
  saveFromServer(options: { account: string; serverUrl: string; token: string; path: string; name: string }): Promise<{ saved: boolean; bytes?: number }>;
  /**
   * Keeps a server folder on this phone. The account must be the one open
   * now; `token` is its key, used once to ask the server for the folder's
   * own key. Rejects with code `forbidden` (the server would not give one),
   * `refused` (it no longer accepts the account's key) or `unreachable`.
   */
  keepFolder(options: { account: string; serverUrl: string; token: string; path: string }): Promise<{ outcome: 'kept' | 'already' | 'covered'; pinId?: number; parent?: string }>;
  folderPins(options: { account: string }): Promise<{ folders: FolderPin[] }>;
  /** A pass now, for one folder or all of the account's. */
  syncFolders(options: { account: string; pinId?: number }): Promise<void>;
  /**
   * Stops keeping a folder: its copy here is deleted and its key revoked
   * where the server can. Without `discard`, changes not on the server yet
   * stop it (`removed: false` with their counts).
   */
  releaseFolder(options: { account: string; serverUrl: string; token: string; pinId: number; discard?: boolean }): Promise<{ removed: boolean; revoked?: 'revoked' | 'unsupported' | 'failed' } & Unsent>;
  /** A new key for a folder whose key the server no longer accepts. */
  resumeFolder(options: { account: string; serverUrl: string; token: string; pinId: number }): Promise<void>;
  /** The answer to a held pass: upload the files only here, delete on the server what was deleted here, or bring it back. */
  settleFolder(options: { account: string; pinId: number; action: 'upload' | 'delete' | 'restore' }): Promise<void>;
  /**
   * Signing out: every key made for this phone revoked where the server can (`left` could not be), the copies deleted.
   * `keep`: not what only this phone has. That waits for the same account to sign in, or for this again without `keep`.
   */
  forgetFolders(options: { account: string; token?: string; keep?: boolean }): Promise<{ revoked: number; left: number }>;
  /** The accounts that may have something waiting here though they are signed out; those that are not can be among them. */
  leftBehind(): Promise<{ accounts: string[] }>;
  /** The page locked the account: its kept folders leave the Files app until it is unlocked. */
  lockAccount(options: { account: string }): Promise<void>;
  /** Android 13 and later ask the person once; `granted` says whether notifications will show. */
  notificationPermission(): Promise<{ granted: boolean }>;
  /**
   * Shared files (their cached paths) to the folder on screen, going on with
   * the app closed; the native side owns the copies from then on. `path` as
   * the explorer says it. Rejects with nothing taken: `encrypted` (only the
   * page can write there), `place` (no folder to upload to), `forbidden`,
   * `refused`, `unreachable`, `locked`.
   */
  uploadInBackground(options: { accountId: string; path: string; files: string[] }): Promise<{ started: number }>;
  /**
   * The system's file picker (on iOS its photos and its camera too), then the
   * same (0: nothing was picked). `skipped`: picked, and could not be read.
   */
  pickUploads(options: { accountId: string; path: string }): Promise<{ started: number; skipped?: number }>;
  cancelUploads(): Promise<void>;
  addListener(event: 'uploadState', fn: (state: UploadState) => void): Promise<PluginListenerHandle>;
  getBackup(options: { accountId: string }): Promise<BackupState>;
  /**
   * Asks for the photo permission when it turns the backup on. Rejects with
   * code `permission` (not allowed; nothing changed), `locked`, `encrypted`
   * (the folder is end-to-end encrypted), `forbidden`, `refused` or `unreachable`.
   */
  setBackup(options: { accountId: string } & BackupSettings): Promise<BackupState>;
  /** A pass now, over any network and without the charger: the person asked. */
  backupNow(options: { accountId: string }): Promise<{ started: boolean }>;
  addListener(event: 'backupState', fn: (state: BackupState) => void): Promise<PluginListenerHandle>;
  getSyncOptions(): Promise<SyncOptions>;
  setSyncOptions(options: SyncOptions): Promise<SyncOptions>;
  getFilesApp(options: { account: string }): Promise<FilesAppState>;
  /**
   * On iOS it mints a key per storage and says how to turn the place on; turned off without `discard`, changes
   * not on the server yet stop it (still `enabled`, with their number). Android keeps and sends them.
   * Rejects with code `locked`, `refused`, `forbidden` or `unreachable`.
   */
  setFilesApp(options: { account: string; enabled: boolean; discard?: boolean }): Promise<FilesAppState & Unsent>;
  /** What is not on the server yet: changes in the account's kept folders (on iOS in its server's place too), and the uploads that wait. */
  unsentChanges(options: { account: string }): Promise<Unsent>;
  waitingSaves(options: { account: string }): Promise<{ saves: WaitingSave[] }>;
  /** Sends what waits now, the refused ones too. */
  retrySaves(): Promise<void>;
  dropSave(options: { account: string; serverUrl: string; id: string }): Promise<void>;
  /** A copy to where the person says, through the system's save dialog; `saved: false` when they turned back. */
  exportSave(options: { account: string; serverUrl: string; id: string; name: string }): Promise<{ saved: boolean }>;
  getPush(options: { accountId: string }): Promise<PushState>;
  /** Registers this phone with the account's server, or takes it off there. */
  setPush(options: { accountId: string; enabled: boolean }): Promise<PushState>;
  /** A notification was tapped (kept until a listener is there). `path` is empty when it names no file. */
  /** The phone's languages, most wanted first, as its settings list them. */
  phoneLanguages(): Promise<{ languages: string[] }>;
  /** The language of the native side's own words (notifications, their channels, prompts): '' is the phone's. The texts are the pack's for this platform. */
  setLanguage(options: { code: string; strings: Record<string, string> }): Promise<void>;
  addListener(event: 'notificationOpened', fn: (opened: OpenedNotification) => void): Promise<PluginListenerHandle>;
  /** The system save dialog (src/save.ts); no `targetId` when the person cancelled. */
  pickSaveTarget(options: { name: string }): Promise<{ targetId?: string }>;
  targetWrite(options: { targetId: string; data: string }): Promise<void>;
  targetClose(options: { targetId: string }): Promise<void>;
  /** Stops a save and deletes the half-written file. */
  targetAbort(options: { targetId: string }): Promise<void>;
}

export const FilexNative = registerPlugin<FilexNativePlugin>('FilexNative');

/** True when this build has the native half (a plain browser during development has not). */
export function hasNative(): boolean {
  return Capacitor.isPluginAvailable('FilexNative');
}
