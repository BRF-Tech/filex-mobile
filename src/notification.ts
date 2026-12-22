/**
 * Where a tapped notification leads. A push says which notification it is,
 * not which file (Web Push carries no path): the server's list has the row,
 * and its `target` the place. The rule is the explorer's own
 * (packages/core/src/lib/notificationTarget.ts, which its web component does
 * not hand out); `revealNotification` on the element does the rest.
 */
import { serverUrl } from './server-url';

interface Target {
  kind?: string;
  storage?: string;
  path?: string;
  id?: string;
  open?: { plugin?: string; action?: string; view?: string; section?: string };
}

export type Destination =
  | { kind: 'folder'; storage: string; folder: string; select?: string; open?: { plugin: string; action?: string; view?: string } }
  | { kind: 'trash'; select?: string }
  | { kind: 'share'; token: string }
  | { kind: 'app'; plugin: string; view: string; section?: string }
  | { kind: 'none' };

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

export function destination(target: Target | null | undefined): Destination {
  const plugin = text(target?.open?.plugin);
  const view = text(target?.open?.view);
  const action = text(target?.open?.action);
  const storage = text(target?.storage);
  const path = text(target?.path).replace(/^\/+|\/+$/g, '');
  const open = plugin && (action || view) ? { open: { plugin, ...(action ? { action } : { view }) } } : {};
  switch (target?.kind) {
    case 'share': return text(target.id) ? { kind: 'share', token: text(target.id) } : { kind: 'none' };
    case 'app': {
      const section = text(target.open?.section);
      return plugin && view ? { kind: 'app', plugin, view, ...(section ? { section } : {}) } : { kind: 'none' };
    }
    case 'trash': return storage && path ? { kind: 'trash', select: `${storage}://${path}` } : { kind: 'trash' };
    case 'dir': return storage ? { kind: 'folder', storage, folder: path, ...open } : { kind: 'none' };
    case 'file': {
      if (!storage) return { kind: 'none' };
      if (!path) return { kind: 'folder', storage, folder: '', ...open };
      const cut = path.lastIndexOf('/');
      return { kind: 'folder', storage, folder: cut < 0 ? '' : path.slice(0, cut), select: `${storage}://${path}`, ...open };
    }
    default: return { kind: 'none' };
  }
}

/** A path as the native side may give it (`Files://Docs/a.txt`): the file, in its folder. */
export function destinationOf(path: string): Destination {
  const at = path.indexOf('://');
  return at > 0 ? destination({ kind: 'file', storage: path.slice(0, at), path: path.slice(at + 3) }) : { kind: 'none' };
}

/** The place of the server's notification `id`, which is marked read; `none` when it is gone or leads nowhere. */
export async function findNotification(server: string, token: string, id: number): Promise<Destination> {
  const headers = { Authorization: `Bearer ${token}`, Accept: 'application/json' };
  const url = serverUrl(server, '/api/notifications');
  url.searchParams.set('limit', '100');
  const res = await fetch(url.toString(), { headers, signal: AbortSignal.timeout(15000) });
  if (!res.ok) return { kind: 'none' };
  const { items } = (await res.json()) as { items?: { id?: number; target?: Target }[] };
  const row = items?.find((item) => item.id === id);
  if (!row) return { kind: 'none' };
  void fetch(serverUrl(server, `/api/notifications/${id}/read`).toString(), { method: 'POST', headers }).catch(() => undefined);
  return destination(row.target);
}
