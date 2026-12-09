/**
 * The app's one native bridge (android/…/FilexNativePlugin.java,
 * ios/App/App/FilexNativePlugin.swift).
 *
 * Only what a WebView cannot do lives behind it:
 *  - files another app shared to filex (Android ACTION_SEND / SEND_MULTIPLE;
 *    iOS needs a Share Extension target, see docs/PLAN.md);
 *  - the account's token, kept in the Android Keystore / iOS Keychain and
 *    never in the WebView's storage.
 *
 * Everything else - browsing, previews, upload, sharing links - is the shared
 * `<filex-explorer>`.
 */
import { Capacitor, registerPlugin, type PluginListenerHandle } from '@capacitor/core';

/** One file another app handed over, copied into the app's cache by the native side. */
export interface SharedFile {
  /** Absolute path of the cached copy (read it through Capacitor.convertFileSrc). */
  path: string;
  name: string;
  mime: string;
  size: number;
}

export interface FilexNativePlugin {
  /** The files shared since the last call (and how many items could not be read); each is handed out once. */
  takeShared(): Promise<{ files: SharedFile[]; skipped: number }>;
  /** Deletes the cached copies once they are uploaded or dismissed. */
  releaseShared(options: { paths: string[] }): Promise<void>;
  /** A share arrived (kept until a listener is there); collect it with takeShared(). */
  addListener(event: 'shared', fn: () => void): Promise<PluginListenerHandle>;

  /** Stores the token under the platform keystore. Rejects when the keystore is unavailable. */
  saveToken(options: { account: string; token: string }): Promise<void>;
  loadToken(options: { account: string }): Promise<{ token: string | null }>;
  deleteToken(options: { account: string }): Promise<void>;
}

export const FilexNative = registerPlugin<FilexNativePlugin>('FilexNative');

/** True when this build has the native half (a plain browser during development has not). */
export function hasNative(): boolean {
  return Capacitor.isPluginAvailable('FilexNative');
}
