/**
 * The signed-in account. The address and e-mail are not secret and live in the
 * WebView's storage; the token lives only in the platform keystore (Android
 * Keystore / iOS Keychain) through the native bridge.
 *
 * ⚠ As on the desktop (src/keychain.ts there): when the keystore is not
 * available the token is NOT written anywhere. It is kept in memory for this
 * run and the person signs in again next time; the shell says so.
 */
import { FilexNative, hasNative } from './native';

export interface Account {
  serverUrl: string;
  email: string;
}

const ACCOUNT_KEY = 'filex.mobile.account';
let memoryToken: string | null = null;

function keyOf(a: Account): string {
  return `${a.serverUrl}|${a.email}`;
}

export function loadAccount(): Account | null {
  try {
    const a = JSON.parse(localStorage.getItem(ACCOUNT_KEY) || 'null') as Account | null;
    return a && typeof a.serverUrl === 'string' && typeof a.email === 'string' ? a : null;
  } catch {
    return null;
  }
}

/** Where the token ended up: the keystore, or this run's memory only. */
export type TokenHome = 'keystore' | 'memory';

export async function saveAccount(a: Account, token: string): Promise<TokenHome> {
  localStorage.setItem(ACCOUNT_KEY, JSON.stringify(a));
  memoryToken = token;
  if (!hasNative()) return 'memory';
  try {
    await FilexNative.saveToken({ account: keyOf(a), token });
    return 'keystore';
  } catch {
    return 'memory';
  }
}

export async function readToken(a: Account): Promise<string | null> {
  if (memoryToken) return memoryToken;
  if (!hasNative()) return null;
  try {
    const { token } = await FilexNative.loadToken({ account: keyOf(a) });
    memoryToken = token;
    return token;
  } catch {
    return null;
  }
}

/** Signing out on this phone: forgets the account and its token here (the server keeps the token until revoked there). */
export async function forgetAccount(a: Account): Promise<void> {
  localStorage.removeItem(ACCOUNT_KEY);
  memoryToken = null;
  if (hasNative()) await FilexNative.deleteToken({ account: keyOf(a) }).catch(() => undefined);
}
