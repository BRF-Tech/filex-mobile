/**
 * The oldest filex server the app pairs with and opens in the backup
 * explorer (docs/PLAN.md → "Versions and the filex release process").
 *
 * The live site needs no floor: it is the server's own interface, always the
 * server's own version. Features are never guessed from the number: the
 * explorer follows what `/api/files/capabilities` says.
 *
 * The floor follows filex's compatibility window
 * (`backend/internal/compat/windows.json`: 6 minors or 12 months, whichever
 * is longer), counted back from the bundled explorer. Every filex that says
 * its release (`release` in capabilities, since 0.54.0, October 2026) is
 * inside that window today, so the floor is 0.54.0: an older server cannot
 * say what it is. It rises only when a release falls out of both halves of
 * the window. tests/server-version.test.mjs holds it to that.
 */
import { serverCandidates, serverUrl } from './server-url';

export const MINIMUM_SERVER = '0.54.0';

/** `version.Version`'s default in filex: a build from source without a release number. Never refused. */
const DEVELOPMENT_BUILD = '0.1.0-dev';

export interface Release {
  core: [number, number, number];
  pre: string[];
}

const SEMVER =
  /^v?(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/;

/** `0.66.0`, `v0.66.0`, `0.67.0-rc.1`, `0.66.0+build`; null for anything else. */
export function parseRelease(raw: string): Release | null {
  const m = SEMVER.exec(raw.trim());
  if (!m) return null;
  return { core: [Number(m[1]), Number(m[2]), Number(m[3])], pre: m[4] ? m[4].split('.') : [] };
}

/** Semantic Versioning 2.0.0 precedence: negative when `a` is older, 0 when equal, positive when newer. */
export function compareReleases(a: Release, b: Release): number {
  for (let i = 0; i < 3; i++) {
    if (a.core[i] !== b.core[i]) return a.core[i] < b.core[i] ? -1 : 1;
  }
  // A pre-release comes before its release.
  if (!a.pre.length && !b.pre.length) return 0;
  if (!a.pre.length) return 1;
  if (!b.pre.length) return -1;
  for (let i = 0; i < Math.max(a.pre.length, b.pre.length); i++) {
    const x = a.pre[i];
    const y = b.pre[i];
    if (x === undefined) return -1;
    if (y === undefined) return 1;
    const xNum = /^\d+$/.test(x);
    const yNum = /^\d+$/.test(y);
    if (xNum && yNum) {
      if (Number(x) !== Number(y)) return Number(x) < Number(y) ? -1 : 1;
    } else if (xNum !== yNum) {
      return xNum ? -1 : 1;
    } else if (x !== y) {
      return x < y ? -1 : 1;
    }
  }
  return 0;
}

export type ServerCheck =
  | { kind: 'ok'; release: string }
  /** Below MINIMUM_SERVER. */
  | { kind: 'old'; release: string }
  /** Answered, but not with a release: older than 0.54.0, or not a filex server. */
  | { kind: 'unknown' }
  /** No answer at all. */
  | { kind: 'unreachable' };

/** Reads the server's release from its public capabilities, without credentials. */
export async function checkServer(server: string, request: typeof fetch = fetch): Promise<ServerCheck> {
  let res: Response;
  try {
    res = await request(serverUrl(server, '/api/files/capabilities').toString(), {
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      headers: { Accept: 'application/json' },
      signal: AbortSignal.timeout(10000),
    });
  } catch {
    return { kind: 'unreachable' };
  }
  if (!res.ok) {
    void res.body?.cancel().catch(() => undefined);
    return { kind: 'unknown' };
  }
  let body: unknown;
  try {
    body = await res.json();
  } catch {
    return { kind: 'unknown' };
  }
  const raw = body && typeof body === 'object' ? (body as { release?: unknown }).release : undefined;
  const release = typeof raw === 'string' ? raw.trim() : '';
  const parsed = release ? parseRelease(release) : null;
  if (!parsed) return { kind: 'unknown' };
  if (release.replace(/^v/, '') === DEVELOPMENT_BUILD) return { kind: 'ok', release };
  const floor = parseRelease(MINIMUM_SERVER) as Release;
  return compareReleases(parsed, floor) < 0 ? { kind: 'old', release } : { kind: 'ok', release };
}

/**
 * The first address that answers for what a person typed (serverCandidates):
 * a bare local address is tried over https, then http. With no answer at all
 * the first address is kept and the check says unreachable.
 */
export async function reachServer(input: string, request: typeof fetch = fetch): Promise<{ server: string; check: ServerCheck }> {
  const candidates = serverCandidates(input);
  for (const server of candidates) {
    const check = await checkServer(server, request);
    if (check.kind !== 'unreachable') return { server, check };
  }
  return { server: candidates[0], check: { kind: 'unreachable' } };
}
