import { serverUrl } from './server-url';

/**
 * The file view's language: the account's own (users.locale, which the web
 * panel and the desktop app read and write too), else the phone's. Without
 * this the explorer stays English inside a Turkish shell on an account that
 * never chose a language.
 */

/** users.locale out of `GET /api/auth/me`; '' when the account holds none. */
export function accountLocaleOf(me: unknown): string {
  const user = (me as { user?: { locale?: unknown } } | null | undefined)?.user;
  return typeof user?.locale === 'string' ? user.locale.trim() : '';
}

/** The account's language when it has one, else the phone's (en or tr). */
export function explorerLocale(account: string, device: string): string {
  if (account) return account;
  return (device || 'en').toLowerCase().startsWith('tr') ? 'tr' : 'en';
}

/** Reads the account's language; '' when it holds none or the server does not answer. */
export async function readAccountLocale(
  server: string,
  token: string,
  request: typeof fetch = fetch,
): Promise<string> {
  try {
    const res = await request(serverUrl(server, '/api/auth/me').toString(), {
      headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
      signal: AbortSignal.timeout(8000),
    });
    if (!res.ok) return '';
    return accountLocaleOf(await res.json());
  } catch {
    return '';
  }
}
