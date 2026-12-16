/**
 * The app's one native bridge (android/…/FilexNativePlugin.java,
 * ios/App/App/FilexNativePlugin.swift).
 *
 * Only what a WebView cannot do lives behind it:
 *  - files another app shared to filex (Android ACTION_SEND / SEND_MULTIPLE;
 *    iOS needs a Share Extension target, see docs/PLAN.md);
 *  - the account's token, kept in the Android Keystore / iOS Keychain and
 *    never in the WebView's storage;
 *  - files on the phone: the save dialog, open in another app, share, save offline.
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

export interface FilexNativePlugin {
  /** iOS: ASWebAuthenticationSession hands completion to App.appUrlOpen. */
  openAuth(options: { url: string }): Promise<void>;
  closeAuth(): Promise<void>;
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
