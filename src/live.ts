import { serverCandidates, serverUrl } from './server-url';

/** `stopped`: the site was open and its renderer crashed or was killed; the backup explorer is the way on. */
export type LiveResult = 'shown' | 'unavailable' | 'stopped';

/**
 * The live site is opened over https, or over http when the address says so
 * (typed, or a bare local address that only answered over http). The app's
 * own origin (`https://localhost`) is never a server.
 */
function liveAllowed(url: URL): boolean {
  if (!/^[a-z0-9.-]+$/i.test(url.hostname)) return false;
  if (url.protocol === 'https:') return url.hostname !== 'localhost';
  return url.protocol === 'http:';
}

// A compatibility check, not a trust decision. Never mount or import the response.
export async function openLive(
  input: string,
  launch: (options: { serverUrl: string }) => Promise<{ shown: boolean; stopped?: boolean }>,
): Promise<LiveResult> {
  // A bare local address is tried over https, then http (serverCandidates).
  for (const base of serverCandidates(input)) {
    const url = serverUrl(base, '/drive/');
    if (!liveAllowed(url) || !(await isServerShell(url).catch(() => false))) continue;
    // Resolves on dismissal. No timer, resume handler or version poll can replace a running transfer.
    const visit = await launch({ serverUrl: url.href });
    if (visit.stopped) return 'stopped';
    return visit.shown ? 'shown' : 'unavailable';
  }
  return 'unavailable';
}

/** Whether `url` serves filex's own page: one `#app` and the server's `/admin/assets/` script. */
async function isServerShell(url: URL): Promise<boolean> {
  const response = await fetch(url, {
    credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer',
    signal: AbortSignal.timeout(8000),
  });
  if (response.status !== 200 || !/^text\/html(?:;|$)/i.test(response.headers.get('content-type') ?? '')) {
    void response.body?.cancel().catch(() => undefined);
    return false;
  }
  const reader = response.body?.getReader();
  if (!reader) return false;
  const decoder = new TextDecoder();
  let html = '';
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      if (html.length + value.byteLength > 512 * 1024) return false;
      html += decoder.decode(value, { stream: true });
    }
    html += decoder.decode();
  } finally { void reader.cancel().catch(() => undefined); }
  return /<div\s+id=["']app["']/i.test(html) && /<script\b[^>]*\bsrc=["'][^"']*\/admin\/assets\//i.test(html);
}
