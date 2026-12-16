/**
 * Signing out revokes this phone's key on the server, where the server can.
 *
 * A server that can answers `token_self_revoke: true` in its public
 * capabilities and accepts `DELETE /api/auth/token` with the key itself as
 * the credential: 200 when it is revoked now, 401 when it was not valid anyway.
 * An older server cannot do it; the app then forgets the key only on this
 * phone and says where the server lists it (API keys). The desktop app's
 * "Sign out" does the same.
 */
import { serverUrl } from './server-url';

/** `revoked`: the server no longer accepts the key. `unsupported`: an older server. `failed`: no answer. */
export type RevokeResult = 'revoked' | 'unsupported' | 'failed';

export async function revokeToken(server: string, token: string, request: typeof fetch = fetch): Promise<RevokeResult> {
  let supported: boolean;
  try {
    const res = await request(serverUrl(server, '/api/files/capabilities').toString(), {
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      headers: { Accept: 'application/json' },
      signal: AbortSignal.timeout(8000),
    });
    if (!res.ok) {
      void res.body?.cancel().catch(() => undefined);
      return 'failed';
    }
    const body: unknown = await res.json();
    supported = !!body && typeof body === 'object' && (body as { token_self_revoke?: unknown }).token_self_revoke === true;
  } catch {
    return 'failed';
  }
  if (!supported) return 'unsupported';
  try {
    const res = await request(serverUrl(server, '/api/auth/token').toString(), {
      method: 'DELETE',
      credentials: 'omit',
      cache: 'no-store',
      referrerPolicy: 'no-referrer',
      headers: { Authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(8000),
    });
    void res.body?.cancel().catch(() => undefined);
    if (res.ok || res.status === 401) return 'revoked';
    // 400 and 403: a key this call cannot revoke (a browser session, a shared
    // app key); 404 and 405: a server without the call after all.
    return [400, 403, 404, 405].includes(res.status) ? 'unsupported' : 'failed';
  } catch {
    return 'failed';
  }
}
