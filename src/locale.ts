import { OWN_LANGUAGES } from './own-texts';
import { languageTag, packTexts } from './pack-texts';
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
 * (`mobile.*`, as far as src/pack-texts.ts lets them). The last language of
 * each account is kept on the phone, so the app also speaks it without a
 * connection, on the lock screen and in a notification; it goes with the account.
 */

const BUILT_IN = ['en', 'tr'];
const KEPT = 'filex.mobile.language|';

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
    .map((row) => ({ code: languageTag(row?.code), rtl: row?.rtl === true }))
    .filter((row) => row.code);
  const fallback = typeof capabilities?.default_locale === 'string' ? capabilities.default_locale : '';
  const chosen = [picked.now, accountLocaleOf(me), picked.before];
  const code = chooseLocale(chosen, phone, { packs, fallback });
  // The app's own questions do not wait for a pack: the same order, over the languages the app has them in.
  const own = chooseLocale(chosen, phone, { packs: OWN_LANGUAGES.map((one) => ({ code: one, rtl: false })), fallback });
  const pack = packs.find((one) => one.code === code);
  if (!pack) return { code, own, rtl: false, strings: {} };
  const answer = await read(server, `/api/public/ui-locales/${encodeURIComponent(code)}`, request);
  // Not a word of the pack: better the texts of the last time than English for one lost request.
  if (!answer) return null;
  return { code, own, rtl: pack.rtl, strings: packTexts(answer.strings) };
}

/** The language this account (src/account.ts keyOf) was last spoken to in; null when there is none. */
export function keptLanguage(account: string): Language | null {
  try {
    const kept = JSON.parse(localStorage.getItem(KEPT + account) ?? 'null') as Partial<Language> | null;
    const code = languageTag(kept?.code);
    const own = languageTag(kept?.own);
    return code ? { code, ...(own ? { own } : {}), rtl: kept?.rtl === true, strings: packTexts(kept?.strings) } : null;
  } catch {
    return null;
  }
}

/** null forgets it. */
export function keepLanguage(account: string, language: Language | null): void {
  try {
    if (language) return localStorage.setItem(KEPT + account, JSON.stringify(language));
  } catch { /* No room: spoken now, asked for again next time. */ }
  localStorage.removeItem(KEPT + account);
}

/**
 * What the native side answers, asked again when nothing comes: the first
 * answer after the page loaded again can be lost, and a screen that waits for
 * it stays empty. `none` when it does not answer at all, or refuses.
 */
export async function askedAgain<T>(ask: () => Promise<T>, none: T, tries = 4, wait = 400): Promise<T> {
  const answers: Promise<T>[] = [];
  for (let i = 0; i < tries; i++) {
    answers.push(ask().catch(() => none));
    const late = Symbol();
    const said = await Promise.race([...answers, new Promise<typeof late>((resolve) => setTimeout(resolve, wait, late))]);
    if (said !== late) return said as T;
  }
  return none;
}
