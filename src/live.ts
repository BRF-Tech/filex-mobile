import { normalizeServerUrl, serverUrl } from './server-url';

// A compatibility check, not a trust decision. Never mount or import the response.
export async function openLive(input: string, launch: (options: { serverUrl: string }) => Promise<{ shown: boolean }>): Promise<boolean> {
  const base = normalizeServerUrl(input);
  const url = serverUrl(base, '/drive/');
  if (url.protocol !== 'https:' || url.hostname === 'localhost' || !/^[a-z0-9.-]+$/i.test(url.hostname)) return false;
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
  if (!/<div\s+id=["']app["']/i.test(html) || !/<script\b[^>]*\bsrc=["'][^"']*\/admin\/assets\//i.test(html)) return false;
  // Resolves on dismissal. No timer, resume handler or version poll can replace a running transfer.
  return (await launch({ serverUrl: url.href })).shown;
}
