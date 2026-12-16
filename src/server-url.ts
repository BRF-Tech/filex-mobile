/**
 * Addresses on a filex server.
 *
 * ⚠ A port of filex `desktop/src/server-url.ts` (filex 0.66.0), kept to the
 * same behaviour except one widening: plain http is also accepted for a
 * private-network address, and a bare local address is tried over https and
 * then http (serverCandidates). It is a COPY only for the PoC: the plan
 * (docs/PLAN.md → "Shared code to move into filex") moves this module and the
 * sign-in client into a package both apps import, so a fix lands once.
 *
 * filex can be served under a sub-path (`https://example.com/filex/`,
 * FILEX_BASE_PATH); every address built from an account's server URL keeps
 * that path. `new URL('/api/x', base)` would not: a root-relative path
 * replaces the base's whole path.
 */

/** A path on the server (`/api/auth/me`), joined with the server's own path kept. */
export function serverUrl(server: string, path: string): URL {
  const base = server.endsWith('/') ? server : `${server}/`;
  return new URL(path.replace(/^\/+/, ''), base);
}

/** filex's own first path segments: everything from the first of these on is a page, not the server's address. */
const APP_SEGMENTS = new Set(['admin', 'drive', 'files', 'api', 'dav', 's3', 's', 'd', 'u', 'z', 'p', 'embed', 'embed.js']);

/** The server's own path in a pasted address: `/filex` of `/filex/admin/login`. */
export function serverBasePath(pathname: string): string {
  const segs = pathname.split('/').filter(Boolean);
  const cut = segs.findIndex((s) => APP_SEGMENTS.has(s));
  const own = cut < 0 ? segs : segs.slice(0, cut);
  return own.length ? `/${own.join('/')}` : '';
}

/** This device: `localhost`, 127.0.0.0/8 and ::1. */
export function isLoopback(hostname: string): boolean {
  const h = hostname.toLowerCase().replace(/^\[|\]$/g, '');
  return h === 'localhost' || h === '::1' || /^127\.\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(h);
}

/**
 * An address that names this device or a private network: loopback, 10/8,
 * 172.16/12, 192.168/16, or an mDNS `.local` name. A server there often has
 * no certificate; a public name always has to.
 */
export function isLocalAddress(hostname: string): boolean {
  const h = hostname.toLowerCase().replace(/^\[|\]$/g, '').replace(/\.$/, '');
  if (isLoopback(h) || h.endsWith('.local')) return true;
  const ip = /^(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}$/.exec(h);
  if (!ip) return false;
  const [a, b] = [Number(ip[1]), Number(ip[2])];
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

/**
 * Normalizes what a person types: "fm.example.com", "https://fm.example.com/",
 * "…/admin/login". A bare host becomes https; plain http is refused except for
 * a local address (isLocalAddress), because the app keeps a durable token.
 */
export function normalizeServerUrl(input: string): string {
  let s = (input || '').trim();
  if (!s) throw new Error('server address required');
  if (!hasScheme(s)) s = `https://${s}`;
  const u = new URL(s);
  if (u.protocol !== 'https:' && !(u.protocol === 'http:' && isLocalAddress(u.hostname))) {
    throw new Error('server must be https (local addresses excepted)');
  }
  return `${u.protocol}//${u.host}${serverBasePath(u.pathname)}`;
}

/**
 * The addresses to try, in order, for what a person typed. A typed scheme is
 * kept as it is. Without one, https comes first; a local address then falls
 * back to http, since a server at home or on this device often has no
 * certificate. A public name never falls back: on the open internet a silent
 * switch to http would hand the sign-in to anyone on the path.
 */
export function serverCandidates(input: string): string[] {
  const first = normalizeServerUrl(input);
  if (hasScheme((input || '').trim())) return [first];
  const plain = `http://${first.slice('https://'.length)}`;
  return isLocalAddress(new URL(first).hostname) ? [first, plain] : [first];
}

function hasScheme(s: string): boolean {
  return /^https?:\/\//i.test(s);
}
