/**
 * Connecting from a QR code the person's own filex shows in the browser
 * (Settings, Devices, "Connect a phone"): nothing is typed on the phone.
 *
 *   browser → shows filex://connect?server=<address>&ticket=<one-time ticket>
 *   app     → scans it, POST /api/auth/device/claim {ticket, challenge, name}
 *             → the account, a two-digit number, the name it gives itself
 *   person  → says yes here, to THIS server and account, and picks this
 *             phone's number out of three in the browser
 *   app     → POST /api/auth/device/exchange {claim, verifier} → token
 *   app     → POST /api/auth/device/confirm  {claim, verifier}: it arrived, and
 *             only now is it a key. One lost on the way is asked for again.
 *
 * ⚠⚠ The other side may be anybody's: a code is a picture on a poster too. What
 * it says about itself is cleaned and cut here and never stands where the
 * address does; the address is the code's own.
 *
 * The code holds no key: the ticket is for one phone and two minutes, and the
 * key goes only to the holder of the verifier, which never leaves this app
 * (PKCE, RFC 7636). Server side: backend/internal/api/handlers/device_pair.go
 * in filex. A filex without these routes answers 404, or refuses the app's
 * origin before it looks for the route; one with them never does the latter.
 */
import { pkce } from './signin';
import { normalizeServerUrl, serverUrl } from './server-url';

export interface ConnectLink {
  server: string;
  ticket: string;
}

/** What a phone may ask about after the scan. */
export interface Claimed {
  server: string;
  claim: string;
  verifier: string;
  email: string;
  /** The name the server gives itself, not one anybody checked; '' when it has none. */
  instance: string;
  /** The number to pick in the browser. */
  check: string;
  /** ms epoch: both answers are due by then. */
  until: number;
}

export type ConnectFailure = 'old' | 'used' | 'expired' | 'refused' | 'busy' | 'moved' | 'slow' | 'unreachable' | 'unsure' | 'failed';

export class ConnectError extends Error {
  /** `status`: the HTTP answer's, 0 without one. */
  constructor(readonly kind: ConnectFailure, message = kind as string, readonly status = 0) {
    super(message);
  }
}

/** `filex://connect?server=…&ticket=…`; null for any other text a camera reads. */
export function parseConnectLink(raw: string): ConnectLink | null {
  try {
    const u = new URL(raw.trim());
    if (u.protocol !== 'filex:') return null;
    // Chromium parses a custom scheme as an opaque URL: host '' and pathname '//connect'.
    if ((u.host || u.pathname.replace(/\//g, '')) !== 'connect') return null;
    const ticket = u.searchParams.get('ticket') ?? '';
    const server = u.searchParams.get('server') ?? '';
    if (!/^[A-Za-z0-9_-]{43}$/.test(ticket) || !/^https?:\/\//i.test(server)) return null;
    return { server: normalizeServerUrl(server), ticket };
  } catch {
    return null;
  }
}

const REASONS: Record<string, ConnectFailure> = {
  device_code_used: 'used',
  device_code_expired: 'expired',
  device_refused: 'refused',
  connect_rate_limited: 'busy',
  // The guard against other sites, which lets these routes through where they exist.
  cross_origin_refused: 'old',
};

/**
 * Text the other side chose, for the screen: one line, without control, format
 * (the ones that turn the direction of the text around among them) and other
 * characters that show nothing, at most two marks on a letter, and not longer
 * than `max`.
 */
export function plainText(value: unknown, max: number): string {
  if (typeof value !== 'string') return '';
  const text = value
    .slice(0, 4096)
    .replace(/[\p{Z}\s]+/gu, ' ')
    .replace(/[\p{C}\p{Default_Ignorable_Code_Point}]/gu, '')
    .replace(/(\p{M}{2})\p{M}+/gu, '$1')
    .replace(/ {2,}/g, ' ')
    .trim();
  const letters = [...text];
  return letters.length > max ? `${letters.slice(0, max - 1).join('').trimEnd()}…` : text;
}

const NAME_MAX = 60;
const EMAIL_MAX = 254;
const EMAIL_SHOWN_MAX = 80;

/** An account for the screen: '' for what is not an e-mail address, which could be a sentence of the server's. */
export function shownEmail(email: string): string {
  return /^[^\s@]+@[^\s@]+$/.test(email) ? plainText(email, EMAIL_SHOWN_MAX) : '';
}

/** An answer that may be another the next time: none at all, or one from a proxy whose filex is away. */
const passing = (err: unknown): boolean => err instanceof ConnectError && (err.kind === 'unreachable' || err.status >= 500);

/**
 * After a request that got nowhere: whether something is at the address all the
 * same, which sends the phone on to another one or is no filex. A browser gives
 * a refused redirect and a dead line one error. Asked without a word about the
 * code; the second way only learns that there was an answer, since most
 * redirects say nothing to a page of another origin.
 */
async function answersOtherwise(server: string, request: typeof fetch): Promise<boolean> {
  const ask = (how: RequestInit) => request(serverUrl(server, '/api/files/capabilities').toString(), {
    credentials: 'omit', cache: 'no-store', referrerPolicy: 'no-referrer', signal: AbortSignal.timeout(8000), ...how,
  });
  try {
    return (await ask({ redirect: 'manual' })).type === 'opaqueredirect';
  } catch {
    return ask({ mode: 'no-cors' }).then(() => true, () => false);
  }
}

async function post(server: string, what: string, body: unknown, request: typeof fetch): Promise<Record<string, unknown> & { status: number }> {
  let res: Response;
  try {
    res = await request(serverUrl(server, `/api/auth/device/${what}`).toString(), {
      method: 'POST',
      // The ticket and the proof go to the address the person said yes to, or nowhere.
      redirect: 'error',
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(15000),
    });
  } catch (err) {
    // Silence is not an answer of another kind, and asking again would only wait again.
    if (what === 'claim' && (err as Error)?.name === 'TimeoutError') throw new ConnectError('slow');
    throw new ConnectError(what === 'claim' && (await answersOtherwise(server, request)) ? 'moved' : 'unreachable');
  }
  const answer = (await res.json().catch(() => null)) as Record<string, unknown> | null;
  // A filex without the route: 404, or 405 where something else has the path.
  if (res.status === 404 || res.status === 405) throw new ConnectError('old');
  if (!res.ok) {
    const code = typeof answer?.error === 'string' ? answer.error : '';
    const said = typeof answer?.message === 'string' ? answer.message : code || String(res.status);
    throw new ConnectError(REASONS[code] ?? 'failed', said, res.status);
  }
  // The web interface's page for an address it does not know: not a filex with the route.
  if (!answer || typeof answer !== 'object') throw new ConnectError('old');
  return { ...answer, status: res.status };
}

/** Asks with the scanned ticket. Spends it: a second phone is refused. */
export async function claim(link: ConnectLink, name: string, request: typeof fetch = fetch): Promise<Claimed> {
  const { verifier, challenge } = await pkce();
  const a = await post(link.server, 'claim', { ticket: link.ticket, challenge, name }, request);
  if (typeof a.claim !== 'string' || typeof a.email !== 'string' || typeof a.check !== 'string') throw new ConnectError('old');
  const email = plainText(a.email, EMAIL_MAX);
  if (!email || !/^\d{2}$/.test(a.check)) throw new ConnectError('failed', 'unexpected answer');
  const seconds = typeof a.expires_in === 'number' ? a.expires_in : 300;
  return {
    server: link.server,
    claim: a.claim,
    verifier,
    email,
    instance: plainText(a.instance, NAME_MAX),
    check: a.check,
    until: Date.now() + seconds * 1000,
  };
}

const POLL_MS = 2000;

const wait = (ms: number, signal?: AbortSignal): Promise<void> => new Promise((done) => {
  const timer = setTimeout(done, ms);
  signal?.addEventListener('abort', () => { clearTimeout(timer); done(); }, { once: true });
});

/**
 * The key, once the browser allowed it. It opens nothing before confirm(). A dropped request is asked again until
 * the time is up; `signal` ends the wait when the person turns back.
 */
export async function collect(c: Claimed, signal: AbortSignal, request: typeof fetch = fetch, pause = POLL_MS): Promise<{ token: string; email: string }> {
  for (;;) {
    if (signal.aborted) throw new ConnectError('refused');
    if (Date.now() > c.until) throw new ConnectError('expired');
    try {
      const a = await post(c.server, 'exchange', { claim: c.claim, verifier: c.verifier }, request);
      if (typeof a.token === 'string' && a.token) return { token: a.token, email: plainText(a.email, EMAIL_MAX) || c.email };
      if (a.status !== 202) throw new ConnectError('failed');
    } catch (err) {
      if (!passing(err)) throw err;
    }
    await wait(pause, signal);
  }
}

const CONFIRM_MS = 60_000;

/**
 * Tells the server the key arrived, which makes it one. Asked again over a
 * dropped connection; 'unsure' when no answer came at all: the server may have
 * made it.
 */
export async function confirm(c: Claimed, request: typeof fetch = fetch, pause = POLL_MS, within = CONFIRM_MS): Promise<void> {
  const until = Date.now() + within;
  for (;;) {
    try {
      const a = await post(c.server, 'confirm', { claim: c.claim, verifier: c.verifier }, request);
      if (a.ok === true) return;
      if (a.status !== 202) throw new ConnectError('failed');
    } catch (err) {
      // 'old' cannot be true of a server that took the claim: a page of something in between.
      if (!passing(err) && (err as ConnectError).kind !== 'old') throw err;
    }
    if (Date.now() > until) throw new ConnectError('unsure');
    await wait(pause);
  }
}

/**
 * confirm(), and what follows when it fails: whatever the answer was, the
 * server may have made the key before it, so it is ended there. Not known to be
 * ended is 'unsure', and the person is told where to look.
 */
export async function confirmOrEnd(
  c: Claimed, end: () => Promise<string>, request: typeof fetch = fetch, pause = POLL_MS, within = CONFIRM_MS,
): Promise<void> {
  try {
    await confirm(c, request, pause, within);
  } catch (err) {
    await leave(c, request);
    const ended = (await end().catch(() => 'failed')) === 'revoked';
    const kind = err instanceof ConnectError ? err.kind : 'failed';
    if (ended) throw kind === 'unsure' ? new ConnectError('unreachable') : err;
    // The server's own no: it made none.
    throw kind === 'refused' ? err : new ConnectError('unsure');
  }
}

/** The person said no here: the browser stops asking. Nothing depends on it arriving. */
export async function leave(c: Claimed, request: typeof fetch = fetch): Promise<void> {
  await post(c.server, 'leave', { claim: c.claim, verifier: c.verifier }, request).catch(() => undefined);
}
