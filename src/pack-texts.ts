import { OWN_WORDS } from './own-words';
import { en } from './strings';

/**
 * What the app takes from a server's language pack. The pack is the server's
 * word, not the app's: a text that leaves out a name the English one gives, or
 * is far longer, is not taken, and English stands there.
 */

const ENGLISH: Record<string, string> = en;
/** All of them together, in characters: several times what the app has to say. */
const MOST = 128 * 1024;
/** Nothing of the native sides is longer than this; they compare with their own English (Words). */
const LONGEST = 1200;
const FORM = /_(zero|one|two|few|many)$/;
const NUMBERS = ['n', 'of'];

const names = (text: string): string[] => [...text.matchAll(/\{(\w+)\}/g)].map((m) => m[1]);

/** Whether `text` may stand for this text of the page. */
function fits(key: string, text: string): boolean {
  const form = key.match(FORM)?.[1];
  const base = key.replace(FORM, '');
  const english = ENGLISH[base];
  if (english === undefined || (form && !(`${base}_one` in ENGLISH))) return false;
  if (text.length > english.length * 4 + 100) return false;
  // "One file", "two files": such a form may say its number in words.
  const said = names(text);
  return names(english).every((name) => said.includes(name)
    || (!!form && ['zero', 'one', 'two'].includes(form) && NUMBERS.includes(name)));
}

/** The app's texts in a pack (`mobile.*`); an empty one is not translated yet. */
export function packTexts(all: unknown): Record<string, string> {
  const out: Record<string, string> = {};
  let size = 0;
  for (const [name, text] of Object.entries((all ?? {}) as Record<string, unknown>)) {
    const key = name.match(/^mobile\.((?:(?:android|ios)\.)?\w+)$/)?.[1];
    if (!key || typeof text !== 'string' || !text.trim() || OWN_WORDS.has(key.replace(FORM, ''))) continue;
    if (key.includes('.') ? text.length > LONGEST : !fits(key, text)) continue;
    size += name.length + text.length;
    if (size > MOST) return {};
    out[name] = text;
  }
  return out;
}

/** The tag as the web writes it, in small letters; '' when it is none (a code the page would fail on). */
export function languageTag(code: unknown): string {
  if (typeof code !== 'string') return '';
  try {
    return Intl.getCanonicalLocales(code.trim().replace(/_/g, '-'))[0]?.toLowerCase() ?? '';
  } catch {
    return '';
  }
}
