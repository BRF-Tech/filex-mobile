/**
 * The explorer's `navigate` names a folder the way its address does, storage
 * first and without "://" ("Files/Photos"); the server's API and the phone's
 * side take "Files://Photos". '' stays the list of storages.
 */
export function storagePath(path: string, storages: readonly string[]): string {
  if (path.includes('://')) return path;
  const [first = '', ...rest] = path.replace(/^\/+|\/+$/g, '').split('/');
  if (storages.includes(first)) return `${first}://${rest.join('/')}`;
  if (storages.length !== 1) return '';
  return `${storages[0]}://${[first, ...rest].join('/')}`;
}
