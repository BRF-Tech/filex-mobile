/**
 * Addresses on a filex server.
 *
 * ⚠ A port of filex `desktop/src/server-url.ts` (filex 0.66.0), kept to the
 * same behaviour line for line. It is a COPY only for the PoC: the plan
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

/**
 * Normalizes what a person types: "fm.example.com", "https://fm.example.com/",
 * "…/admin/login". A bare host becomes https; plain http is refused except for
 * this device (localhost, 127.0.0.1), because the app keeps a durable token.
 */
export function normalizeServerUrl(input: string): string {
  let s = (input || '').trim();
  if (!s) throw new Error('server address required');
  if (!/^https?:\/\//i.test(s)) s = `https://${s}`;
  const u = new URL(s);
  if (u.protocol !== 'https:' && u.hostname !== 'localhost' && u.hostname !== '127.0.0.1') {
    throw new Error('server must be https (localhost excepted)');
  }
  return `${u.protocol}//${u.host}${serverBasePath(u.pathname)}`;
}
