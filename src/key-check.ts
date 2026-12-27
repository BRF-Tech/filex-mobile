/**
 * Whether the server ended this phone's key while the file view was open: a
 * password changed with "sign out my devices", Disconnect in the browser, an
 * account closed. The file view itself only shows that something failed.
 */
import { serverUrl } from './server-url';
import { checkServer } from './server-version';

/**
 * True only when the filex server itself refuses the key. No network, a 403,
 * a server in trouble, a sign-in page that a proxy puts in front and a proxy's
 * own 401 say nothing about the key: false.
 */
export async function keyEnded(server: string, token: string, request: typeof fetch = fetch): Promise<boolean> {
  let res: Response;
  try {
    res = await request(serverUrl(server, '/api/auth/me').toString(), {
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      // Followed to another address, it would arrive without the key and be refused for that.
      redirect: 'manual',
      headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' },
      signal: AbortSignal.timeout(10000),
    });
  } catch {
    return false;
  }
  if (res.status !== 401) {
    void res.body?.cancel().catch(() => undefined);
    return false;
  }
  const said: unknown = await res.json().catch(() => null);
  if (typeof (said as { error?: unknown } | null)?.error !== 'string') return false;
  // A proxy that wants a sign-in of its own refuses this public one too.
  return (await checkServer(server, request)).kind === 'ok';
}

/**
 * Tells of each 401 from `server()`, whoever in the page asked. The file view
 * does not announce every request of its own that fails: a text that could
 * not be saved is said in its editor only.
 */
export function watchRefusals(page: { fetch: typeof fetch }, server: () => string | null, refused: () => void): void {
  const plain = page.fetch;
  page.fetch = async (...asked) => {
    const res = await plain.apply(page, asked);
    const at = server();
    if (res.status === 401 && at && res.url.startsWith(at)) refused();
    return res;
  };
}

/** Failures come in bursts, a folder's thumbnails say: within this time of an answer they ask nothing. */
export const REST_MS = 3000;

/** One question at a time, and none right after another; `now` (the app is back in front) does not wait for the rest. */
export function oneAtATime(question: () => Promise<void>, now: () => number = Date.now): (atOnce?: boolean) => Promise<void> {
  let asking: Promise<void> | null = null;
  let last = -Infinity;
  return (atOnce = false) => {
    if (asking) return asking;
    if (!atOnce && now() - last < REST_MS) return Promise.resolve();
    return asking = question().catch(() => undefined).finally(() => {
      asking = null;
      last = now();
    });
  };
}
