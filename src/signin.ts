/**
 * Signing in: the desktop app's browser flow, unchanged on the server.
 *
 *   app      → picks verifier + state, opens the SYSTEM browser (Custom Tab /
 *              SFSafariViewController) at
 *              <server>/admin/login?desktop_state=…&desktop_challenge=sha256(verifier)
 *   browser  → the person signs in however that server does it (password,
 *              OIDC, passkey, MFA)
 *   SPA      → POST /api/auth/desktop/complete, then navigates to
 *              filex://auth?state=…&code=…  (and shows the code on the page)
 *   app      → POST /api/auth/desktop/exchange {state, code, verifier} → token
 *
 * Server side: backend/internal/api/handlers/desktop_auth.go and
 * web/src/lib/desktopHandoff.ts in filex; docs/DESKTOP.md → Signing in.
 * The code is single-use and worthless without the verifier, which never
 * leaves this app (PKCE, RFC 7636). When the deep link does not come back,
 * the person types the code the browser shows (the manual path).
 *
 * ⚠ Like server-url.ts this mirrors desktop/src/browser-auth.ts and
 * signin-flow.ts; docs/PLAN.md moves the shared part into one package.
 */
import { Browser } from '@capacitor/browser';
import { normalizeServerUrl, serverUrl } from './server-url';

export interface PendingSignIn {
  state: string;
  verifier: string;
  serverUrl: string;
  authUrl: string;
  /** ms epoch; the server forgets a pending authorization after 10 minutes. */
  startedAt: number;
  biometric?: boolean;
}

export interface ExchangeResult {
  token: string;
  email: string;
}

const PENDING_KEY = 'filex.mobile.pendingSignIn';
const PENDING_TTL_MS = 10 * 60 * 1000;

function b64url(bytes: ArrayBuffer | Uint8Array): string {
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let s = '';
  for (const b of u8) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function randomB64url(n: number): string {
  const buf = new Uint8Array(n);
  crypto.getRandomValues(buf);
  return b64url(buf);
}

export async function s256(text: string): Promise<string> {
  return b64url(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text)));
}

/** A one-time secret and its S256 (RFC 7636): only this app can collect what the challenge was given for. */
export async function pkce(): Promise<{ verifier: string; challenge: string }> {
  const verifier = randomB64url(32);
  return { verifier, challenge: await s256(verifier) };
}

/**
 * The attempt survives the app being killed while the person is in the
 * browser (Android does that under memory pressure): it is kept until an
 * exchange succeeds or it ages out, as on the desktop.
 */
export function savePending(p: PendingSignIn | null): void {
  if (p) localStorage.setItem(PENDING_KEY, JSON.stringify(p));
  else localStorage.removeItem(PENDING_KEY);
}

export function loadPending(): PendingSignIn | null {
  try {
    const p = JSON.parse(localStorage.getItem(PENDING_KEY) || 'null') as PendingSignIn | null;
    if (!p || !Number.isFinite(p.startedAt) || Date.now() - p.startedAt > PENDING_TTL_MS ||
        !p.verifier || !p.state || !p.serverUrl) {
      savePending(null);
      return null;
    }
    return p;
  } catch {
    return null;
  }
}

/**
 * Opens the server's own sign-in page in the system browser. `client` names
 * this phone in the server's list of API keys ("filex Android - Google Pixel
 * 8"); a server that does not know the parameter ignores it and lists a
 * generic name.
 */
export async function beginSignIn(input: string, biometric = false, launch = openBrowser, client?: string): Promise<PendingSignIn> {
  const server = normalizeServerUrl(input);
  const state = randomB64url(24);
  const { verifier, challenge } = await pkce();
  const url = serverUrl(server, '/admin/login');
  url.searchParams.set('desktop_state', state);
  url.searchParams.set('desktop_challenge', challenge);
  const name = client?.replace(/\p{Cc}/gu, ' ').replace(/\s+/g, ' ').trim().slice(0, 200);
  if (name) url.searchParams.set('client', name);
  const pending: PendingSignIn = { biometric, state, verifier, serverUrl: server, authUrl: url.toString(), startedAt: Date.now() };
  savePending(pending);
  await launch(pending.authUrl);
  return pending;
}

export async function openBrowser(url: string): Promise<void> {
  // The SYSTEM browser, never the app's WebView: that is where the person's
  // SSO session and passkeys live and where the real address bar is.
  await Browser.open({ url, presentationStyle: 'popover' });
}

export async function closeBrowser(): Promise<void> {
  return Browser.close();
}

/** `filex://auth?state=…&code=…`; null for anything else, so a stray link cannot drive the flow. */
export function parseAuthLink(raw: string): { state: string; code: string } | null {
  try {
    const u = new URL(raw);
    if (u.protocol !== 'filex:') return null;
    // Chromium parses a custom scheme as an opaque URL: host '' and pathname '//auth'.
    const where = u.host || u.pathname.replace(/\//g, '');
    if (where !== 'auth') return null;
    const state = u.searchParams.get('state');
    const code = u.searchParams.get('code');
    return state && code ? { state, code } : null;
  } catch {
    return null;
  }
}

/** Trades the one-time code for the durable token. */
export async function exchangeCode(p: PendingSignIn, state: string, code: string): Promise<ExchangeResult> {
  if (state !== p.state) throw new Error('authorization does not match the pending request');
  const res = await fetch(serverUrl(p.serverUrl, '/api/auth/desktop/exchange').toString(), {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ state, code: code.trim(), verifier: p.verifier }),
  });
  if (!res.ok) {
    const body = (await res.text().catch(() => '')).trim();
    let reason = body;
    try {
      const j = JSON.parse(body) as { error?: unknown; message?: unknown };
      if (typeof j.message === 'string' && j.message.trim()) reason = j.message.trim();
      else if (typeof j.error === 'string' && j.error) reason = j.error;
    } catch {
      /* not JSON: keep the text */
    }
    throw new Error(`exchange failed (${res.status})${reason ? `: ${reason.slice(0, 200)}` : ''}`);
  }
  return (await res.json()) as ExchangeResult;
}
