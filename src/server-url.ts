/**
 * Addresses on a filex server.
 *
 * ⚠ A port of filex `desktop/src/server-url.ts` (filex 0.66.0), with one
 * widening: a typed `http://` is kept for any server (the account then says
 * its connection is not encrypted), and a bare local address is tried over
 * https and then http (serverCandidates). It is a COPY only for the PoC: the plan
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
 * no certificate, so a bare address there falls back to http; a bare public
 * name never does.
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
 * "…/admin/login". A bare host becomes https; a typed `http://` stays http,
 * the person's own choice (isPlainHttp marks the account). Any other scheme
 * is refused.
 */
export function normalizeServerUrl(input: string): string {
  let s = (input || '').trim();
  if (!s) throw new Error('server address required');
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(s) && !hasScheme(s)) throw new Error('server must be http or https');
  if (!hasScheme(s)) s = `https://${s}`;
  const u = new URL(s);
  return `${u.protocol}//${u.host}${serverBasePath(u.pathname)}`;
}

/** The connection to this server is not encrypted: an `http://` address. */
export function isPlainHttp(server: string): boolean {
  return /^\s*http:\/\//i.test(server || '');
}

/**
 * How a server address is shown in an account's line: https is the default
 * and goes unsaid; an http address keeps its scheme and is marked insecure,
 * so the line can say "Connection not encrypted".
 */
export function serverLabel(server: string): { text: string; insecure: boolean } {
  return { text: server.replace(/^https:\/\//i, '').replace(/\/$/, ''), insecure: isPlainHttp(server) };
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
