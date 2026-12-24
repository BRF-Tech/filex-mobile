/**
 * The folder the explorer's `navigate` names, as the server's API and the
 * phone's side take it ("Files://Photos"). With several storages the explorer
 * puts the storage first ("Files/Photos"), and '' is the list of them. With
 * one it leaves the storage out, so "Files" there is a folder of that name
 * (FileExplorer.vue, multiStorageRoot, which src/main.ts sets the same way).
 */
export function storagePath(path: string, storages: readonly string[]): string {
  if (path.includes('://')) return path;
  const clean = path.replace(/^\/+|\/+$/g, '');
  if (storages.length === 1) return `${storages[0]}://${clean}`;
  const [first = '', ...rest] = clean.split('/');
  return storages.includes(first) ? `${first}://${rest.join('/')}` : '';
}
