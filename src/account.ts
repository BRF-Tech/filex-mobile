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
  biometric?: boolean;
}

const ACCOUNT_KEY = 'filex.mobile.account';
const ACCOUNTS_KEY = 'filex.mobile.accounts';
const memoryTokens = new Map<string, string>();

function isAccount(value: unknown): value is Account {
  const a = value as Partial<Account> | null;
  return typeof a?.serverUrl === 'string' && typeof a.email === 'string';
}

/** Active first. Older installations have only ACCOUNT_KEY. */
export function listAccounts(): Account[] {
  const active = loadAccount();
  const result = active ? [active] : [];
  try {
    const saved: unknown = JSON.parse(localStorage.getItem(ACCOUNTS_KEY) || '[]');
    if (Array.isArray(saved)) {
      for (const a of saved) {
        if (isAccount(a) && !result.some((item) => keyOf(item) === keyOf(a))) result.push(a);
      }
    }
  } catch { /* Keep the active account when the list is unreadable. */ }
  return result;
}

export function selectAccount(a: Account): void {
  const match = listAccounts().find((item) => keyOf(item) === keyOf(a));
  if (!match) throw new Error('unknown account');
  localStorage.setItem(ACCOUNT_KEY, JSON.stringify(match));
}

export function keyOf(a: Account): string {
  return `${a.serverUrl}|${a.email}`;
}

export function loadAccount(): Account | null {
  try {
    const a = JSON.parse(localStorage.getItem(ACCOUNT_KEY) || 'null') as Account | null;
    return isAccount(a) ? a : null;
  } catch {
    return null;
  }
}

/** Where the token ended up: the keystore, or this run's memory only. */
export type TokenHome = 'keystore' | 'memory';

export async function saveAccount(a: Account, token: string): Promise<TokenHome> {
  const id = keyOf(a);
  memoryTokens.delete(id);
  try {
    if (!hasNative()) throw new Error('device authentication unavailable');
    await FilexNative.saveToken({ account: id, serverUrl: a.serverUrl, token, biometric: !!a.biometric });
  } catch (error) {
    if (a.biometric) throw error;
    memoryTokens.set(id, token);
  }
  const others = listAccounts().filter((item) => keyOf(item) !== keyOf(a));
  localStorage.setItem(ACCOUNTS_KEY, JSON.stringify([a, ...others]));
  localStorage.setItem(ACCOUNT_KEY, JSON.stringify(a));
  return memoryTokens.has(id) ? 'memory' : 'keystore';
}

export async function readToken(a: Account): Promise<string | null> {
  const cached = memoryTokens.get(keyOf(a));
  if (cached && !a.biometric) return cached;
  if (!hasNative()) return null;
  try {
    const { token } = await FilexNative.loadToken({ account: keyOf(a) });
    return token;
  } catch (error) {
    if (a.biometric) throw error;
    return null;
  }
}

/** Signing out on this phone: forgets the account and its token here (the server keeps the token until revoked there). */
export async function forgetAccount(a: Account): Promise<void> {
  const others = listAccounts().filter((item) => keyOf(item) !== keyOf(a));
  localStorage.setItem(ACCOUNTS_KEY, JSON.stringify(others));
  const active = loadAccount();
  if (active && keyOf(active) === keyOf(a)) localStorage.removeItem(ACCOUNT_KEY);
  memoryTokens.delete(keyOf(a));
  if (hasNative()) await FilexNative.deleteToken({ account: keyOf(a) }).catch(() => undefined);
}
