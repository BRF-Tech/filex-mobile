import { serverUrl } from './server-url';
import type { Language } from './strings';

/**
 * Which language the app speaks: the file view and the app's own screens and
 * notifications alike. The account's own (users.locale, which the web panel
 * and the desktop app read and write too), else the first of the phone's that
 * the server or the app has, else the server's default, else English. A phone's
 * language is never written to the account: it stays free to follow the phone.
 *
 * The server's language packs carry the app's texts beside the file view's
 * (`mobile.*`). The last language is kept on the phone, so the app also speaks
 * it without a connection, on the lock screen and in a notification.
 */

const BUILT_IN = ['en', 'tr'];
const KEPT = 'filex.mobile.language';

/** users.locale out of `GET /api/auth/me`; '' when the account holds none. */
export function accountLocaleOf(me: unknown): string {
  const user = (me as { user?: { locale?: unknown } } | null | undefined)?.user;
  return typeof user?.locale === 'string' ? user.locale.trim() : '';
}

/** What a server offers beside the built-in languages, and its own default. */
export interface ServerLanguages {
  packs: { code: string; rtl: boolean }[];
  fallback: string;
}

/**
 * The offered language that serves this tag, or '': "de-AT" is served by "de",
 * "pt" by "pt-br" when that is the only Portuguese there. The explorer reads a
 * tag the same way (normalizeLocaleCode).
 */
export function served(tag: string, offered: readonly string[]): string {
  const want = tag.trim().toLowerCase().replace(/_/g, '-');
  if (!want) return '';
  const primary = want.split('-')[0];
  if (offered.includes(want)) return want;
  if (offered.includes(primary)) return primary;
  return offered.find((code) => code.startsWith(`${primary}-`)) ?? '';
}

/** THE order (see above). */
export function chooseLocale(chosen: readonly (string | undefined)[], phone: readonly string[], server: ServerLanguages): string {
  const offered = [...BUILT_IN, ...server.packs.map((pack) => pack.code)];
  for (const tag of [...chosen, ...phone, server.fallback]) {
    const code = served(tag ?? '', offered);
    if (code) return code;
  }
  return 'en';
}

/** A JSON answer; null when the server did not give one. */
async function read(server: string, path: string, request: typeof fetch, token?: string): Promise<Record<string, unknown> | null> {
  try {
    const res = await request(serverUrl(server, path).toString(), {
      headers: { Accept: 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
      signal: AbortSignal.timeout(8000),
    });
    // Older than what is asked: it has none of it.
    if (res.status === 404) return {};
    return res.ok ? ((await res.json()) as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

/**
 * The language to speak with this account on this server, with the pack's
 * texts for the app. Null when the server did not say: the app then goes on
 * as it is. A language picked in the file view's own menu comes first at that
 * moment (`now`); one picked earlier only fills in for an account without one
 * (`before`).
 */
export async function readLanguage(
  server: string,
  token: string,
  phone: readonly string[],
  picked: { now?: string; before?: string } = {},
  request: typeof fetch = fetch,
): Promise<Language | null> {
  const [me, branding, capabilities] = await Promise.all([
    read(server, '/api/auth/me', request, token),
    read(server, '/api/public/branding', request),
    read(server, '/api/files/capabilities', request),
  ]);
  if (!me || !branding) return null;
  const packs = (Array.isArray(branding.ui_locales) ? branding.ui_locales as { code?: unknown; rtl?: unknown }[] : [])
    .filter((row) => typeof row?.code === 'string')
    .map((row) => ({ code: String(row.code).toLowerCase(), rtl: row.rtl === true }));
  const fallback = typeof capabilities?.default_locale === 'string' ? capabilities.default_locale : '';
  const code = chooseLocale([picked.now, accountLocaleOf(me), picked.before], phone, { packs, fallback });
  const pack = packs.find((one) => one.code === code);
  if (!pack) return { code, rtl: false, strings: {} };
  const answer = await read(server, `/api/public/ui-locales/${encodeURIComponent(code)}`, request);
  // Not a word of the pack: better the texts of the last time than English for one lost request.
  if (!answer) return null;
  return { code, rtl: pack.rtl, strings: ownTexts(answer.strings) };
}

/** The app's own texts in a pack; an empty one is not translated yet. */
function ownTexts(all: unknown): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [key, text] of Object.entries((all ?? {}) as Record<string, unknown>)) {
    if (/^mobile\.[\w.]+$/.test(key) && typeof text === 'string' && text.trim()) out[key] = text;
  }
  return out;
}

/** The language of the last time; null when there is none. */
export function keptLanguage(): Language | null {
  try {
    const kept = JSON.parse(localStorage.getItem(KEPT) ?? 'null') as Partial<Language> | null;
    if (!kept || typeof kept.code !== 'string' || !kept.code) return null;
    return { code: kept.code, rtl: kept.rtl === true, strings: ownTexts(kept.strings) };
  } catch {
    return null;
  }
}

export function keepLanguage(language: Language | null): void {
  if (language) localStorage.setItem(KEPT, JSON.stringify(language));
  else localStorage.removeItem(KEPT);
}
