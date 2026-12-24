/**
 * Connecting from a QR code the person's own filex shows in the browser
 * (Settings, Devices, "Connect a phone"): nothing is typed on the phone.
 *
 *   browser → shows filex://connect?server=<address>&ticket=<one-time ticket>
 *   app     → scans it, POST /api/auth/device/claim {ticket, challenge, name}
 *             → the server's name, the account, a two-digit number
 *   person  → says yes here, to THIS server and account, and presses Allow in
 *             the browser, where the phone and the same number are shown
 *   app     → POST /api/auth/device/exchange {claim, verifier} → token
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
  /** The installation's own name; '' when it has none. */
  instance: string;
  /** The number the browser shows too. */
  check: string;
  /** ms epoch: both answers are due by then. */
  until: number;
}

export type ConnectFailure = 'old' | 'used' | 'expired' | 'refused' | 'busy' | 'unreachable' | 'failed';

export class ConnectError extends Error {
  constructor(readonly kind: ConnectFailure, message = kind as string) {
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
  // The guard against other sites, which lets these three routes through where they exist.
  cross_origin_refused: 'old',
};

async function post(server: string, what: string, body: unknown, request: typeof fetch): Promise<Record<string, unknown> & { status: number }> {
  let res: Response;
  try {
    res = await request(serverUrl(server, `/api/auth/device/${what}`).toString(), {
      method: 'POST',
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(15000),
    });
  } catch {
    throw new ConnectError('unreachable');
  }
  const answer = (await res.json().catch(() => null)) as Record<string, unknown> | null;
  // A filex without the route: 404, or 405 where something else has the path.
  if (res.status === 404 || res.status === 405) throw new ConnectError('old');
  if (!res.ok) {
    const code = typeof answer?.error === 'string' ? answer.error : '';
    const said = typeof answer?.message === 'string' ? answer.message : code || String(res.status);
    throw new ConnectError(REASONS[code] ?? 'failed', said);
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
  const seconds = typeof a.expires_in === 'number' ? a.expires_in : 300;
  return {
    server: link.server,
    claim: a.claim,
    verifier,
    email: a.email,
    instance: typeof a.instance === 'string' ? a.instance.trim() : '',
    check: a.check,
    until: Date.now() + seconds * 1000,
  };
}

const POLL_MS = 2000;

/**
 * The key, once the browser allowed it. A dropped request is asked again until
 * the time is up; `signal` ends the wait when the person turns back.
 */
export async function collect(c: Claimed, signal: AbortSignal, request: typeof fetch = fetch, pause = POLL_MS): Promise<{ token: string; email: string }> {
  for (;;) {
    if (signal.aborted) throw new ConnectError('refused');
    if (Date.now() > c.until) throw new ConnectError('expired');
    try {
      const a = await post(c.server, 'exchange', { claim: c.claim, verifier: c.verifier }, request);
      if (typeof a.token === 'string' && a.token) return { token: a.token, email: typeof a.email === 'string' && a.email ? a.email : c.email };
      if (a.status !== 202) throw new ConnectError('failed');
    } catch (err) {
      if (!(err instanceof ConnectError) || err.kind !== 'unreachable') throw err;
    }
    await new Promise<void>((done) => {
      const timer = setTimeout(done, pause);
      signal.addEventListener('abort', () => { clearTimeout(timer); done(); }, { once: true });
    });
  }
}

/** The person said no here: the browser stops asking. Nothing depends on it arriving. */
export async function leave(c: Claimed, request: typeof fetch = fetch): Promise<void> {
  await post(c.server, 'leave', { claim: c.claim, verifier: c.verifier }, request).catch(() => undefined);
}
